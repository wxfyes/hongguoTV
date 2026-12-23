// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.sun.jna.NativeLibrary
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import javax.swing.Timer
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.base.State
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.CallbackVideoSurface
import uk.co.caprica.vlcj.player.embedded.videosurface.VideoSurfaceAdapters
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallbackAdapter
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat

/**
 * 跨平台内置 VLCJ 播放器控制器。
 * 优先加载随包内置的 libvlc（策略 A：开箱即用），找不到时回退探测系统已安装的 VLC。
 * 通过 CallbackVideoSurface (RV32/BGRA) 直接输出 Compose ImageBitmap，
 * 彻底避免 Swing/AWT 重型组件遮挡弹幕与悬浮控制栏的问题。
 */
class VlcPlayerController(
    private val onFinished: () -> Unit,
    private val onError: (String) -> Unit,
    private val onPlaying: () -> Unit = {},
) : Closeable {

    var frame by mutableStateOf<ImageBitmap?>(null)
        private set
    var videoWidth by mutableIntStateOf(0)
        private set
    var videoHeight by mutableIntStateOf(0)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var isBuffering by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var volume by mutableIntStateOf(100)
        private set
    var isMuted by mutableStateOf(false)
        private set
    var playbackRate by mutableFloatStateOf(1.0f)
        private set
    var runtimeSource by mutableStateOf("未初始化")
        private set
    var runtimeError by mutableStateOf<String?>(null)
        private set

    private var factory: MediaPlayerFactory? = null
    private var mediaPlayer: EmbeddedMediaPlayer? = null
    private val vlcExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "hongguo-vlc-control").apply { isDaemon = true }
        }
    @Volatile private var pendingSeekMs: Long = 0L
    @Volatile private var pendingRate: Float = 1.0f
    @Volatile private var desiredPaused: Boolean = false
    @Volatile private var disposed = false
    private val bufferingDelayTimer: Timer =
        Timer(450) {
            if (!disposed) isBuffering = true
        }.apply { isRepeats = false }

    private fun scheduleBufferingIndicator(active: Boolean) {
        SwingUtilities.invokeLater {
            if (disposed) return@invokeLater
            if (active) {
                if (!isBuffering && !bufferingDelayTimer.isRunning) {
                    bufferingDelayTimer.restart()
                }
            } else {
                bufferingDelayTimer.stop()
                isBuffering = false
            }
        }
    }

    val isAvailable: Boolean
        get() = mediaPlayer != null

    init {
        initVlc()
    }

    private fun runVlc(action: (EmbeddedMediaPlayer) -> Unit) {
        if (disposed) return
        runCatching {
            vlcExecutor.execute {
                if (disposed) return@execute
                val player = mediaPlayer ?: return@execute
                runCatching { action(player) }
            }
        }
    }

    private fun initVlc() {
        try {
            val bundledDir = findBundledVlcDir()
            val args = mutableListOf(
                "--no-video-title-show",
                "--no-snapshot-preview",
                "--quiet",
                // CallbackVideoSurface 需将帧回读到内存渲染，使用软解可避免 Windows D3D11VA 暂停/恢复管线卡死
                "--avcodec-hw=none",
                "--network-caching=1500",
            )
            if (bundledDir != null) {
                registerNativeSearchPath(bundledDir)
                val pluginDir = File(bundledDir, "plugins")
                if (pluginDir.isDirectory) {
                    args += "--plugin-path=${pluginDir.absolutePath}"
                }
                runtimeSource = "内置 libvlc (${bundledDir.name})"
            } else {
                val found = NativeDiscovery().discover()
                if (!found) {
                    runtimeSource = "未检测到 VLC"
                    runtimeError =
                        "未找到内置或系统 VLC 运行时库（libvlc）。\n请使用完整安装包，或在系统中安装 VLC 播放器后重启。"
                    return
                }
                runtimeSource = "系统 VLC"
            }

            val f = MediaPlayerFactory(args)
            val player = f.mediaPlayers().newEmbeddedMediaPlayer()

            var pixelBuf = ByteArray(0)
            var currentInfo: ImageInfo? = null

            val bufferFormatCallback =
                object : BufferFormatCallbackAdapter() {
                    override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
                        val w = sourceWidth.coerceAtLeast(2)
                        val h = sourceHeight.coerceAtLeast(2)
                        pixelBuf = ByteArray(w * h * 4)
                        currentInfo = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                        SwingUtilities.invokeLater {
                            videoWidth = w
                            videoHeight = h
                        }
                        return RV32BufferFormat(w, h)
                    }
                }

            val renderCallback =
                RenderCallback { _, nativeBuffers, bufferFormat ->
                    if (disposed) return@RenderCallback
                    val info = currentInfo ?: return@RenderCallback
                    val buffer: ByteBuffer = nativeBuffers.firstOrNull() ?: return@RenderCallback
                    val expected = bufferFormat.width * bufferFormat.height * 4
                    if (pixelBuf.size < expected) return@RenderCallback
                    buffer.rewind()
                    buffer.get(pixelBuf, 0, expected)
                    val snapshot = pixelBuf.copyOf(expected)
                    val image =
                        try {
                            Image.makeRaster(info, snapshot, bufferFormat.width * 4)
                                .toComposeImageBitmap()
                        } catch (_: Throwable) {
                            null
                        }
                    if (image != null) {
                        SwingUtilities.invokeLater {
                            if (!disposed) frame = image
                        }
                    }
                }

            val surface =
                CallbackVideoSurface(
                    bufferFormatCallback,
                    renderCallback,
                    true,
                    VideoSurfaceAdapters.getVideoSurfaceAdapter(),
                )
            player.videoSurface().set(surface)

            player.events().addMediaPlayerEventListener(
                object : MediaPlayerEventAdapter() {
                    override fun playing(mediaPlayer: MediaPlayer) {
                        desiredPaused = false
                        scheduleBufferingIndicator(false)
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                isPlaying = true
                                onPlaying()
                            }
                        }
                        // 绝不在 libvlc 原生事件回调线程里同步调用 libvlc API（否则暂停/恢复必触发重入死锁）
                        val seek = pendingSeekMs
                        if (seek > 1000L) pendingSeekMs = 0L
                        val rate = pendingRate
                        val targetVolume = volume
                        val targetMute = isMuted
                        runVlc { mp ->
                            if (seek > 1000L) mp.controls().setTime(seek)
                            if (rate != 1.0f) mp.controls().setRate(rate)
                            mp.audio().setVolume(targetVolume)
                            mp.audio().setMute(targetMute)
                        }
                    }

                    override fun paused(mediaPlayer: MediaPlayer) {
                        desiredPaused = true
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                isPlaying = false
                                isBuffering = false
                            }
                        }
                    }

                    override fun stopped(mediaPlayer: MediaPlayer) {
                        desiredPaused = false
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                isPlaying = false
                                isBuffering = false
                            }
                        }
                    }

                    override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) {
                        scheduleBufferingIndicator(newCache < 99.5f)
                    }

                    override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) {
                        if (newLength > 0) {
                            SwingUtilities.invokeLater {
                                if (!disposed) durationMs = newLength
                            }
                        }
                    }

                    override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
                        SwingUtilities.invokeLater {
                            if (!disposed) positionMs = newTime.coerceAtLeast(0L)
                        }
                    }

                    override fun finished(mediaPlayer: MediaPlayer) {
                        desiredPaused = false
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                isPlaying = false
                                isBuffering = false
                                onFinished()
                            }
                        }
                    }

                    override fun error(mediaPlayer: MediaPlayer) {
                        desiredPaused = false
                        SwingUtilities.invokeLater {
                            if (!disposed) {
                                isPlaying = false
                                isBuffering = false
                                onError("播放器解码或读取流失败")
                            }
                        }
                    }
                }
            )

            factory = f
            mediaPlayer = player
            runtimeError = null
        } catch (t: Throwable) {
            runtimeSource = "初始化失败"
            runtimeError = "VLC 引擎初始化失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun play(
        url: String,
        startPositionMs: Long = 0L,
        rate: Float = playbackRate,
        seamless: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ) {
        if (mediaPlayer == null || disposed) return
        pendingSeekMs = startPositionMs.coerceAtLeast(0L)
        pendingRate = rate
        desiredPaused = false
        playbackRate = rate
        positionMs = startPositionMs.coerceAtLeast(0L)
        durationMs = 0L
        isPlaying = false
        if (!seamless) isBuffering = true
        val options = mutableListOf<String>()
        headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.takeIf { it.isNotBlank() }?.let {
            options += ":http-referrer=$it"
        }
        headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.takeIf { it.isNotBlank() }?.let {
            options += ":http-user-agent=$it"
        }
        runVlc { player ->
            if (options.isEmpty()) player.media().play(url)
            else player.media().play(url, *options.toTypedArray())
        }
    }

    fun togglePlayPause() {
        if (mediaPlayer == null || disposed) return
        val pauseNext = !desiredPaused && isPlaying
        desiredPaused = pauseNext
        isPlaying = !pauseNext
        runVlc { player ->
            if (pauseNext) {
                player.controls().setPause(true)
            } else {
                // 若处于暂停态则解除暂停；若已停止/播放完则重新起播
                if (player.status().state() == State.PAUSED) {
                    player.controls().setPause(false)
                } else {
                    player.controls().play()
                }
            }
        }
    }

    fun pause() {
        if (mediaPlayer == null || disposed) return
        desiredPaused = true
        isPlaying = false
        runVlc { player -> player.controls().setPause(true) }
    }

    fun seekTo(ms: Long) {
        if (mediaPlayer == null || disposed) return
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(ms).coerceAtLeast(0L))
        positionMs = target
        runVlc { player -> player.controls().setTime(target) }
    }

    fun seekRelative(deltaMs: Long) {
        seekTo((positionMs + deltaMs).coerceAtLeast(0L))
    }

    fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 150)
        volume = clamped
        val unmute = clamped > 0 && isMuted
        if (unmute) isMuted = false
        runVlc { player ->
            if (unmute) player.audio().setMute(false)
            player.audio().setVolume(clamped)
        }
    }

    fun toggleMute() {
        val next = !isMuted
        isMuted = next
        runVlc { player -> player.audio().setMute(next) }
    }

    fun setRate(rate: Float) {
        playbackRate = rate
        pendingRate = rate
        runVlc { player -> player.controls().setRate(rate) }
    }

    fun stop() {
        pendingSeekMs = 0L
        desiredPaused = false
        isPlaying = false
        isBuffering = false
        frame = null
        positionMs = 0L
        durationMs = 0L
        runVlc { player -> player.controls().stop() }
    }

    override fun close() {
        if (disposed) return
        disposed = true
        val mp = mediaPlayer
        val f = factory
        mediaPlayer = null
        factory = null
        // 绝不在 AWT EDT 主线程同步等待 libvlc 释放，避免关窗卡死
        val cleanupThread =
            Thread(
                {
                    runCatching { mp?.controls()?.stop() }
                    runCatching { mp?.release() }
                    runCatching { f?.release() }
                    runCatching { vlcExecutor.shutdownNow() }
                },
                "hongguo-vlc-shutdown",
            ).apply { isDaemon = true }
        cleanupThread.start()
        runCatching { cleanupThread.join(1200) }
        runCatching { vlcExecutor.shutdown() }
        runCatching { vlcExecutor.awaitTermination(300, TimeUnit.MILLISECONDS) }
    }

    companion object {
        private fun findBundledVlcDir(): File? {
            val candidates = buildList {
                System.getProperty("compose.application.resources.dir")?.let { dir ->
                    add(File(dir, "vlc"))
                }
                add(File(System.getProperty("user.dir"), "vlc"))
                add(File(System.getProperty("user.dir"), "resources/vlc"))
            }
            return candidates.firstOrNull { dir ->
                dir.isDirectory && hasLibVlcBinary(dir)
            }
        }

        private fun hasLibVlcBinary(dir: File): Boolean {
            val names = dir.list()?.toSet().orEmpty()
            val libSub = File(dir, "lib").list()?.toSet().orEmpty()
            val all = names + libSub
            return all.any { name ->
                name.equals("libvlc.dll", ignoreCase = true) ||
                    name.startsWith("libvlc.dylib") ||
                    name.startsWith("libvlc.so")
            }
        }

        private fun registerNativeSearchPath(dir: File) {
            val libDir = File(dir, "lib").takeIf { it.isDirectory } ?: dir
            val paths = listOf(libDir.absolutePath, dir.absolutePath).distinct()
            val joined = paths.joinToString(File.pathSeparator)
            val existing = System.getProperty("jna.library.path")
            System.setProperty(
                "jna.library.path",
                if (existing.isNullOrBlank()) joined else "$joined${File.pathSeparator}$existing",
            )
            paths.forEach { p ->
                NativeLibrary.addSearchPath("vlc", p)
                NativeLibrary.addSearchPath("libvlc", p)
                NativeLibrary.addSearchPath("vlccore", p)
                NativeLibrary.addSearchPath("libvlccore", p)
            }
        }
    }
}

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
import javax.swing.SwingUtilities
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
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
    @Volatile private var pendingSeekMs: Long = 0L
    @Volatile private var pendingRate: Float = 1.0f
    @Volatile private var disposed = false

    val isAvailable: Boolean
        get() = mediaPlayer != null

    init {
        initVlc()
    }

    private fun initVlc() {
        try {
            val bundledDir = findBundledVlcDir()
            val args = mutableListOf(
                "--no-video-title-show",
                "--no-snapshot-preview",
                "--quiet",
                "--avcodec-hw=any",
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
                        SwingUtilities.invokeLater {
                            isPlaying = true
                            isBuffering = false
                        }
                        val seek = pendingSeekMs
                        if (seek > 1000L) {
                            pendingSeekMs = 0L
                            runCatching { mediaPlayer.controls().setTime(seek) }
                        }
                        val rate = pendingRate
                        if (rate != 1.0f) {
                            runCatching { mediaPlayer.controls().setRate(rate) }
                        }
                        runCatching {
                            mediaPlayer.audio().setVolume(volume)
                            mediaPlayer.audio().setMute(isMuted)
                        }
                    }

                    override fun paused(mediaPlayer: MediaPlayer) {
                        SwingUtilities.invokeLater { isPlaying = false }
                    }

                    override fun stopped(mediaPlayer: MediaPlayer) {
                        SwingUtilities.invokeLater {
                            isPlaying = false
                            isBuffering = false
                        }
                    }

                    override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) {
                        SwingUtilities.invokeLater { isBuffering = newCache < 99.5f }
                    }

                    override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) {
                        if (newLength > 0) {
                            SwingUtilities.invokeLater { durationMs = newLength }
                        }
                    }

                    override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
                        SwingUtilities.invokeLater { positionMs = newTime.coerceAtLeast(0L) }
                    }

                    override fun finished(mediaPlayer: MediaPlayer) {
                        SwingUtilities.invokeLater {
                            isPlaying = false
                            isBuffering = false
                            onFinished()
                        }
                    }

                    override fun error(mediaPlayer: MediaPlayer) {
                        SwingUtilities.invokeLater {
                            isPlaying = false
                            isBuffering = false
                            onError("播放器解码或读取流失败")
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

    fun play(url: String, startPositionMs: Long = 0L, rate: Float = playbackRate) {
        val player = mediaPlayer ?: return
        pendingSeekMs = startPositionMs.coerceAtLeast(0L)
        pendingRate = rate
        playbackRate = rate
        positionMs = startPositionMs.coerceAtLeast(0L)
        durationMs = 0L
        isBuffering = true
        player.media().play(url)
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (isPlaying) player.controls().pause() else player.controls().play()
    }

    fun pause() {
        mediaPlayer?.controls()?.pause()
    }

    fun seekTo(ms: Long) {
        val player = mediaPlayer ?: return
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(ms).coerceAtLeast(0L))
        positionMs = target
        player.controls().setTime(target)
    }

    fun seekRelative(deltaMs: Long) {
        seekTo((positionMs + deltaMs).coerceAtLeast(0L))
    }

    fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 150)
        volume = clamped
        if (clamped > 0 && isMuted) {
            isMuted = false
            mediaPlayer?.audio()?.setMute(false)
        }
        mediaPlayer?.audio()?.setVolume(clamped)
    }

    fun toggleMute() {
        isMuted = !isMuted
        mediaPlayer?.audio()?.setMute(isMuted)
    }

    fun setRate(rate: Float) {
        playbackRate = rate
        pendingRate = rate
        mediaPlayer?.controls()?.setRate(rate)
    }

    fun stop() {
        pendingSeekMs = 0L
        runCatching { mediaPlayer?.controls()?.stop() }
        isPlaying = false
        isBuffering = false
        frame = null
        positionMs = 0L
        durationMs = 0L
    }

    override fun close() {
        disposed = true
        runCatching { mediaPlayer?.controls()?.stop() }
        runCatching { mediaPlayer?.release() }
        runCatching { factory?.release() }
        mediaPlayer = null
        factory = null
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

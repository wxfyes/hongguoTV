// SPDX-License-Identifier: GPL-3.0-only
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

val desktopVersion =
    providers.gradleProperty("desktopVersion").orNull
        ?: System.getenv("HONGGUOTV_DESKTOP_VERSION")
        ?: "1.2.4"

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
    implementation("net.java.dev.jna:jna:5.14.0")
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("uk.co.caprica:vlcj:4.8.3")

    testImplementation("junit:junit:4.13.2")
}

val generateBuildConfig by tasks.registering {
    val outDir = layout.buildDirectory.dir("generated/source/buildConfig")
    inputs.property("desktopVersion", desktopVersion)
    outputs.dir(outDir)
    doLast {
        val pkgDir = outDir.get().asFile.resolve("com/hongguotv/desktop")
        pkgDir.mkdirs()
        pkgDir.resolve("DesktopBuildConfig.kt").writeText(
            """
            package com.hongguotv.desktop

            object DesktopBuildConfig {
                const val VERSION = "$desktopVersion"
                const val REPOSITORY = "wxfyes/hongguoTV"
                const val APP_NAME = "红果 TV 桌面版"
            }
            """.trimIndent() + "\n"
        )
    }
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generateBuildConfig)
}

compose.desktop {
    application {
        mainClass = "com.hongguotv.desktop.MainKt"
        jvmArgs(
            "-Dfile.encoding=UTF-8",
            "-Dsun.java2d.uiScale.enabled=true",
        )

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "HongguoTVDesktop"
            packageVersion = desktopVersion
            description = "HongguoTV Desktop Native Client"
            vendor = "wxfyes"
            copyright = "GPL-3.0-only"

            val bundledResources = project.file("resources")
            if (bundledResources.isDirectory) {
                appResourcesRootDir.set(bundledResources)
            }

            modules(
                "java.instrument",
                "java.logging",
                "java.naming",
                "java.net.http",
                "java.sql",
                "jdk.crypto.ec",
                "jdk.httpserver",
                "jdk.unsupported",
            )

            windows {
                menuGroup = "HongguoTV Desktop"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "9d4b7c21-6e84-4f1a-b2d5-10a8c3e7f901"
                val ico = project.file("icons/icon.ico")
                if (ico.exists()) iconFile.set(ico)
            }

            macOS {
                bundleID = "com.family.hongguotv.desktop"
                dockName = "红果 TV 桌面版"
                val icns = project.file("icons/icon.icns")
                if (icns.exists()) iconFile.set(icns)
            }

            linux {
                packageName = "hongguotv-desktop"
                menuGroup = "AudioVideo"
                appCategory = "AudioVideo"
                val png = project.file("icons/icon.png")
                if (png.exists()) iconFile.set(png)
            }
        }
    }
}

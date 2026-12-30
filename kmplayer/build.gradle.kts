@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.tasks.bundling.Jar
import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.util.Locale

plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish")
}

val androidSdkPlatformParts =
    providers.gradleProperty("androidSdkPlatformVersion").get().split('.').map(String::toInt)
val androidCompileSdk = androidSdkPlatformParts[0]
val androidCompileSdkMinor = androidSdkPlatformParts[1]
val androidMinSdk = providers.gradleProperty("androidMinSdk").get().toInt()
val coroutinesVersion = providers.gradleProperty("coroutinesVersion").get()
val kotlinxBrowserVersion = providers.gradleProperty("kotlinxBrowserVersion").get()
val media3Version = providers.gradleProperty("media3Version").get()
val hlsJsVersion = providers.gradleProperty("hlsJsVersion").get()
val applePublication = providers.gradleProperty("kmplayer.applePublication").orNull == "true"

val gstBridgeSources = files(
    "src/nativeInterop/cinterop/kmplayer_gst_bridge.c",
    "src/nativeInterop/cinterop/include/kmplayer_gst_bridge.h",
)

private fun String.environmentStem(): String =
    replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").uppercase(Locale.US)

private fun String.commandParts(): List<String> =
    trim().split(Regex("\\s+")).filter(String::isNotBlank)

private fun nativeLibraryDirs(targetName: String): List<String> {
    val stem = targetName.environmentStem()
    val targetSpecific = providers.environmentVariable("KMPLAYER_${stem}_LIBRARY_DIRS").orNull
        ?.split(File.pathSeparatorChar)
        ?.filter(String::isNotBlank)
        .orEmpty()
    if (targetSpecific.isNotEmpty()) return targetSpecific

    if (targetName.startsWith("linux")) {
        val generic = providers.environmentVariable("LINUX_NATIVE_LIBRARY_DIRS").orNull
            ?.split(File.pathSeparatorChar)
            ?.filter(String::isNotBlank)
            .orEmpty()
        if (generic.isNotEmpty()) return generic

        val hostOs = System.getProperty("os.name").lowercase()
        val hostArch = System.getProperty("os.arch").lowercase()
        val hostMatchesTarget = hostOs.contains("linux") && when (targetName) {
            "linuxX64" -> hostArch == "x86_64" || hostArch == "amd64"
            "linuxArm64" -> hostArch == "aarch64" || hostArch == "arm64"
            else -> false
        }
        if (hostMatchesTarget) {
            val pkgConfigDir = runCatching {
                providers.exec {
                    commandLine("pkg-config", "--variable=libdir", "gstreamer-1.0")
                    isIgnoreExitValue = true
                }.standardOutput.asText.get().trim()
            }.getOrNull()
            if (!pkgConfigDir.isNullOrBlank()) return listOf(pkgConfigDir)
        }

        return when (targetName) {
            "linuxArm64" -> listOf("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib")
            else -> listOf("/usr/lib/x86_64-linux-gnu", "/usr/lib64", "/usr/lib")
        }
    }
    return emptyList()
}

private fun KotlinNativeTarget.configureNativeLibraryDirs() {
    val stem = name.environmentStem()
    val linkerOptions = buildList {
        addAll(nativeLibraryDirs(name).map { "-L$it" })
        addAll(
            providers.environmentVariable("KMPLAYER_${stem}_LINKER_OPTS").orNull
                ?.commandParts()
                .orEmpty(),
        )
    }.toTypedArray()
    if (linkerOptions.isNotEmpty()) binaries.all { linkerOpts(*linkerOptions) }
}

private fun konanDependency(name: String): File? =
    File(System.getProperty("user.home"), ".konan/dependencies/$name")
        .takeIf(File::isDirectory)

private fun konanLinuxClang(): File? =
    File(System.getProperty("user.home"), ".konan/dependencies")
        .listFiles()
        ?.asSequence()
        ?.filter { it.isDirectory && it.name.matches(Regex("llvm-\\d+-x86_64-linux-essentials-.*")) }
        ?.map { it.resolve("bin/clang") }
        ?.filter(File::isFile)
        ?.maxByOrNull { it.parentFile.parentFile.name }

private fun konanLinuxLlvmAr(): File? =
    konanLinuxClang()?.parentFile?.resolve("llvm-ar")?.takeIf(File::isFile)

private fun mingwCrossCompiler(): List<String>? {
    val sysroot = konanDependency("msys2-mingw-w64-x86_64-2") ?: return null
    val clang = konanLinuxClang() ?: return null
    return listOf(
        clang.absolutePath,
        "--target=x86_64-w64-windows-gnu",
        "--sysroot=${sysroot.absolutePath}",
    )
}

private fun mingwCrossArchiver(): List<String>? =
    konanLinuxLlvmAr()?.let { listOf(it.absolutePath) }

private fun KotlinNativeTarget.configureMediaFoundationInterop() {
    val targetName = name
    val stem = targetName.environmentStem()
    val outputDir = project.layout.buildDirectory.dir("native/mediafoundation/$targetName")
    val objectFile = outputDir.map { it.file("kmplayer_mf_bridge.o") }
    val archiveFile = outputDir.map { it.file("libkmplayer_mf_bridge.a") }
    val suffix = targetName.replaceFirstChar(Char::uppercaseChar)
    val configuredCompiler = project.providers.environmentVariable("KMPLAYER_${stem}_CXX")
    val configuredArchiver = project.providers.environmentVariable("KMPLAYER_${stem}_AR")
    val hostOs = System.getProperty("os.name").lowercase()
    val defaultCompiler = when {
        hostOs.contains("linux") -> mingwCrossCompiler()
        hostOs.contains("windows") -> listOf("clang++")
        else -> null
    }
    val defaultArchiver = when {
        hostOs.contains("linux") -> mingwCrossArchiver()
        hostOs.contains("windows") -> listOf("llvm-ar")
        else -> null
    }
    val compilerAvailable = configuredCompiler.isPresent || defaultCompiler != null
    val archiverAvailable = configuredArchiver.isPresent || defaultArchiver != null
    val bridgeSources = files(
        "src/nativeInterop/cinterop/kmplayer_mf_bridge.cpp",
        "src/nativeInterop/cinterop/include/kmplayer_mf_bridge.h",
        "src/nativeInterop/cinterop/include/kmplayer_mfmediaengine_abi.h",
        "src/nativeInterop/cinterop/include/kmplayer_mf_audio_tap_impl.h",
        "src/nativeInterop/cinterop/include/kmplayer_mf_flac_stream_impl.h",
        "src/nativeInterop/cinterop/include/kmplayer_mf_hls_proxy_impl.h",
    )

    val compileBridge = project.tasks.register<Exec>("compileKMPlayerMediaFoundationBridge$suffix") {
        description = "Compiles the Media Foundation native bridge object for $targetName."
        inputs.files(bridgeSources)
        outputs.file(objectFile)
        onlyIf("a compatible Windows C++ compiler is configured for $targetName") { compilerAvailable }
        doFirst {
            outputDir.get().asFile.mkdirs()
            val compiler = configuredCompiler.orNull?.commandParts()?.takeIf(List<String>::isNotEmpty)
                ?: defaultCompiler
                ?: throw GradleException("Set KMPLAYER_${stem}_CXX for $targetName")
            val extraFlags = project.providers.environmentVariable("KMPLAYER_${stem}_CXXFLAGS").orNull
                ?.commandParts()
                .orEmpty()
            commandLine(
                compiler + listOf(
                    "-x", "c++",
                    "-std=c++17",
                    "-O2",
                    "-D_WIN32_WINNT=0x0A00",
                    "-DWINVER=0x0A00",
                    "-DWIN32_LEAN_AND_MEAN",
                    "-DNOMINMAX",
                    "-Isrc/nativeInterop/cinterop/include",
                ) + extraFlags + listOf(
                    "-c",
                    "src/nativeInterop/cinterop/kmplayer_mf_bridge.cpp",
                    "-o",
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    val archiveBridge = project.tasks.register<Exec>("archiveKMPlayerMediaFoundationBridge$suffix") {
        description = "Archives the Media Foundation native bridge static library for $targetName."
        dependsOn(compileBridge)
        inputs.file(objectFile)
        outputs.file(archiveFile)
        onlyIf("a compatible Windows C++ compiler and archiver are configured for $targetName") {
            compilerAvailable && archiverAvailable
        }
        doFirst {
            val archiver = configuredArchiver.orNull?.commandParts()?.takeIf(List<String>::isNotEmpty)
                ?: defaultArchiver
                ?: throw GradleException("Set KMPLAYER_${stem}_AR for $targetName")
            commandLine(
                archiver + listOf(
                    "rcs",
                    archiveFile.get().asFile.absolutePath,
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    compilations.getByName("main") {
        cinterops.create("KMPlayerMediaFoundation") {
            defFile(project.file("src/nativeInterop/cinterop/kmplayer-mediafoundation-mingwX64.def"))
        }
    }

    project.tasks.matching { it.name == "cinteropKMPlayerMediaFoundation$suffix" }.configureEach {
        dependsOn(archiveBridge)
        inputs.file(archiveFile)
        onlyIf("a compatible Windows native bridge toolchain is configured") {
            compilerAvailable && archiverAvailable
        }
    }
}

private fun KotlinNativeTarget.configureAvAudioTapInterop(
    sdk: String,
    arch: String,
    minVersionFlag: String,
) {
    val targetName = name
    val stem = targetName.environmentStem()
    val outputDir = project.layout.buildDirectory.dir("native/avaudiotap/$targetName")
    val objectFile = outputDir.map { it.file("kmplayer_av_audio_tap.o") }
    val archiveFile = outputDir.map { it.file("libkmplayer_av_audio_tap.a") }
    val suffix = targetName.replaceFirstChar(Char::uppercaseChar)
    val hostOs = System.getProperty("os.name").lowercase()
    val isMacHost = hostOs.contains("mac")
    val configuredCompiler = project.providers.environmentVariable("KMPLAYER_${stem}_CC")
    val configuredArchiver = project.providers.environmentVariable("KMPLAYER_${stem}_AR")
    val compilerAvailable = configuredCompiler.isPresent || isMacHost
    val archiverAvailable = configuredArchiver.isPresent || isMacHost
    val bridgeSources = files(
        "src/nativeInterop/cinterop/kmplayer_av_audio_tap.m",
        "src/nativeInterop/cinterop/include/kmplayer_av_audio_tap.h",
        "src/nativeInterop/cinterop/include/kmplayer_av_audio_tap_core.h",
        "src/nativeInterop/cinterop/include/kmplayer_av_audio_tap_impl.h",
    )

    val compileBridge = project.tasks.register<Exec>("compileKMPlayerAvAudioTap$suffix") {
        description = "Compiles the AVFoundation audio tap bridge object for $targetName."
        inputs.files(bridgeSources)
        outputs.file(objectFile)
        onlyIf("an Apple Xcode toolchain is available for $targetName") { compilerAvailable }
        doFirst {
            outputDir.get().asFile.mkdirs()
            val compiler = configuredCompiler.orNull?.commandParts()?.takeIf(List<String>::isNotEmpty)
                ?: listOf("xcrun", "--sdk", sdk, "clang")
            val extraFlags = project.providers.environmentVariable("KMPLAYER_${stem}_CFLAGS").orNull
                ?.commandParts()
                .orEmpty()
            commandLine(
                compiler + listOf(
                    "-x", "objective-c",
                    "-fobjc-arc",
                    "-fblocks",
                    "-O2",
                    "-arch", arch,
                    minVersionFlag,
                    "-Isrc/nativeInterop/cinterop/include",
                ) + extraFlags + listOf(
                    "-c",
                    "src/nativeInterop/cinterop/kmplayer_av_audio_tap.m",
                    "-o",
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    val archiveBridge = project.tasks.register<Exec>("archiveKMPlayerAvAudioTap$suffix") {
        description = "Archives the AVFoundation audio tap static library for $targetName."
        dependsOn(compileBridge)
        inputs.file(objectFile)
        outputs.file(archiveFile)
        onlyIf("an Apple Xcode toolchain is available for $targetName") {
            compilerAvailable && archiverAvailable
        }
        doFirst {
            val out = archiveFile.get().asFile
            out.parentFile.mkdirs()
            out.delete()
            val archiver = configuredArchiver.orNull?.commandParts()?.takeIf(List<String>::isNotEmpty)
                ?: listOf("libtool")
            commandLine(
                archiver + listOf(
                    "-static",
                    "-o",
                    out.absolutePath,
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    compilations.getByName("main") {
        cinterops.create("KMPlayerAvAudioTap") {
            defFile(project.file("src/nativeInterop/cinterop/kmplayer-av-audio-tap-$targetName.def"))
        }
    }

    project.tasks.matching { it.name == "cinteropKMPlayerAvAudioTap$suffix" }.configureEach {
        dependsOn(archiveBridge)
        inputs.file(archiveFile)
        onlyIf("an Apple native toolchain is available") {
            compilerAvailable && archiverAvailable
        }
    }
}

private fun KotlinNativeTarget.configureGStreamerInterop() {
    val targetName = name
    val stem = targetName.environmentStem()
    val configuredLibraryDirs = project.providers.environmentVariable("KMPLAYER_${stem}_LIBRARY_DIRS").orNull
        ?.split(File.pathSeparatorChar)
        ?.filter(String::isNotBlank)
        .orEmpty()
    val libraryDirs = configuredLibraryDirs.ifEmpty {
        if (targetName == "linuxX64") listOf("/usr/lib") else emptyList()
    }
    if (libraryDirs.isNotEmpty()) {
        binaries.all {
            linkerOpts(*libraryDirs.map { "-L$it" }.toTypedArray())
        }
    }
    val outputDir = project.layout.buildDirectory.dir("native/gstreamer/$targetName")
    val objectFile = outputDir.map { it.file("kmplayer_gst_bridge.o") }
    val archiveFile = outputDir.map { it.file("libkmplayer_gst_bridge.a") }
    val suffix = targetName.replaceFirstChar(Char::uppercaseChar)

    val hostOs = System.getProperty("os.name").lowercase()
    val hostArch = System.getProperty("os.arch").lowercase()
    val hostIsArm64 = hostArch == "aarch64" || hostArch == "arm64"
    val defaultCompiler = when (targetName) {
        "linuxX64" -> if (hostOs.contains("linux") && !hostIsArm64) listOf("cc") else null
        "linuxArm64" -> when {
            !hostOs.contains("linux") -> null
            hostIsArm64 -> listOf("cc")
            else -> {
                val toolchain = konanDependency("aarch64-unknown-linux-gnu-gcc-8.3.0-glibc-2.25-kernel-4.9-2")
                val compiler = toolchain?.resolve("bin/aarch64-unknown-linux-gnu-gcc")
                compiler?.takeIf(File::isFile)?.let { listOf(it.absolutePath) }
            }
        }
        else -> null
    }

    val configuredCompiler = project.providers.environmentVariable("KMPLAYER_${stem}_CC")
    val prebuiltArchive = project.providers.environmentVariable("KMPLAYER_${stem}_PREBUILT_ARCHIVE")
    val usesPrebuiltArchive = prebuiltArchive.isPresent

    val compileBridge = project.tasks.register<Exec>("compileKMPlayerGStreamerBridge$suffix") {
        description = "Compiles the GStreamer native bridge object for $targetName."
        inputs.files(gstBridgeSources)
        inputs.property("compiler", configuredCompiler.orElse(defaultCompiler?.joinToString(" ") ?: "unavailable"))
        inputs.property("cflags", project.providers.environmentVariable("KMPLAYER_${stem}_CFLAGS").orElse(""))
        outputs.file(objectFile)
        onlyIf("no prebuilt GStreamer archive is configured for $targetName") { !usesPrebuiltArchive }
        doFirst {
            outputDir.get().asFile.mkdirs()
            val compiler = configuredCompiler.orNull?.commandParts()?.takeIf(List<String>::isNotEmpty)
                ?: defaultCompiler
                ?: throw GradleException("Set KMPLAYER_${stem}_CC for $targetName")
            val configuredFlags = project.providers.environmentVariable("KMPLAYER_${stem}_CFLAGS").orNull
                ?.commandParts()
                .orEmpty()
            val pkgFlags = if (configuredFlags.isEmpty()) {
                project.providers.exec {
                    commandLine(
                        "pkg-config",
                        "--cflags",
                        "gstreamer-1.0",
                        "gstreamer-video-1.0",
                        "gstreamer-app-1.0",
                    )
                }.standardOutput.asText.get().trim().commandParts()
            } else {
                emptyList()
            }
            commandLine(
                compiler + listOf(
                    "-std=c11",
                    "-O2",
                    "-fPIC",
                    "-Isrc/nativeInterop/cinterop/include",
                ) + configuredFlags + pkgFlags + listOf(
                    "-c",
                    "src/nativeInterop/cinterop/kmplayer_gst_bridge.c",
                    "-o",
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    val archiveBridge = project.tasks.register<Exec>("archiveKMPlayerGStreamerBridge$suffix") {
        description = "Archives the GStreamer native bridge static library for $targetName."
        dependsOn(compileBridge)
        inputs.file(objectFile)
        outputs.file(archiveFile)
        onlyIf("no prebuilt GStreamer archive is configured for $targetName") { !usesPrebuiltArchive }
        doFirst {
            val archiver = project.providers.environmentVariable("KMPLAYER_${stem}_AR").orNull
                ?.commandParts()
                ?.takeIf(List<String>::isNotEmpty)
                ?: listOf("ar")
            commandLine(
                archiver + listOf(
                    "rcs",
                    archiveFile.get().asFile.absolutePath,
                    objectFile.get().asFile.absolutePath,
                ),
            )
        }
    }

    val stagePrebuiltBridge = project.tasks.register<Copy>("stagePrebuiltKMPlayerGStreamerBridge$suffix") {
        description = "Stages the prebuilt GStreamer native bridge static library for $targetName."
        onlyIf("a prebuilt GStreamer bridge is configured for $targetName") { usesPrebuiltArchive }
        from(prebuiltArchive)
        into(outputDir)
        rename { "libkmplayer_gst_bridge.a" }
    }

    compilations.getByName("main") {
        cinterops.create("KMPlayerGStreamer") {
            defFile(project.file("src/nativeInterop/cinterop/kmplayer-gstreamer-$targetName.def"))
        }
    }

    project.tasks.matching { it.name == "cinteropKMPlayerGStreamer$suffix" }.configureEach {
        if (usesPrebuiltArchive) {
            dependsOn(stagePrebuiltBridge)
        } else {
            dependsOn(archiveBridge)
        }
        inputs.file(archiveFile)
    }
}

kotlin {
    explicitApi()

    if (!applePublication) {
        linuxX64 {
            configureGStreamerInterop()
            configureNativeLibraryDirs()
        }
        linuxArm64 {
            configureGStreamerInterop()
            configureNativeLibraryDirs()
        }
        mingwX64 { configureMediaFoundationInterop() }
    }
    jvm { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    macosX64 { configureAvAudioTapInterop("macosx", "x86_64", "-mmacosx-version-min=11.0") }
    macosArm64 { configureAvAudioTapInterop("macosx", "arm64", "-mmacosx-version-min=11.0") }
    iosArm64 { configureAvAudioTapInterop("iphoneos", "arm64", "-mios-version-min=12.0") }
    iosSimulatorArm64 { configureAvAudioTapInterop("iphonesimulator", "arm64", "-mios-simulator-version-min=12.0") }
    iosX64 { configureAvAudioTapInterop("iphonesimulator", "x86_64", "-mios-simulator-version-min=12.0") }

    js {
        browser()
    }
    wasmJs {
        browser()
    }

    android {
        namespace = "dev.brahmkshatriya.kmplayer"
        compileSdk {
            version = release(androidCompileSdk) { minorApiLevel = androidCompileSdkMinor }
        }
        minSdk = androidMinSdk
        withHostTest {}
    }

    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
            implementation("com.squareup.okio:okio:3.18.2")
            implementation("io.ktor:ktor-client-core:3.6.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
        }

        val webMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api("org.jetbrains.kotlinx:kotlinx-browser:$kotlinxBrowserVersion")
            }
        }

        androidMain.dependencies {
            api("androidx.media3:media3-exoplayer:$media3Version")
            api("androidx.media3:media3-exoplayer-hls:$media3Version")
            api("androidx.media3:media3-exoplayer-dash:$media3Version")
            implementation("io.ktor:ktor-client-okhttp:3.6.0")
        }

        jsMain {
            dependsOn(webMain)
            dependencies {
                implementation(npm("hls.js", hlsJsVersion))
            }
        }
        wasmJsMain {
            dependsOn(webMain)
            dependencies {
                implementation(npm("hls.js", hlsJsVersion))
            }
        }

        if (!applePublication) {
            linuxX64Main { kotlin.srcDir("src/linuxMain/kotlin"); dependencies { implementation("io.ktor:ktor-client-curl:3.6.0") } }
            linuxArm64Main { kotlin.srcDir("src/linuxMain/kotlin"); dependencies { implementation("io.ktor:ktor-client-curl:3.6.0") } }
            mingwX64Main.dependencies { implementation("io.ktor:ktor-client-winhttp:3.6.0") }
        }
        val appleMain = create("appleMain") {
            dependsOn(commonMain.get())
            dependencies { implementation("io.ktor:ktor-client-darwin:3.6.0") }
        }
        val macosMain = create("macosMain") { dependsOn(appleMain) }
        macosX64Main { dependsOn(macosMain) }
        macosArm64Main { dependsOn(macosMain) }
        val iosMain = create("iosMain") { dependsOn(appleMain) }
        iosArm64Main { dependsOn(iosMain) }
        iosSimulatorArm64Main { dependsOn(iosMain) }
        iosX64Main { dependsOn(iosMain) }
        jvmMain.dependencies {
            api("org.freedesktop.gstreamer:gst1-java-core:1.4.0")
            implementation("net.java.dev.jna:jna:5.19.1")
            implementation("io.ktor:ktor-client-java:3.6.0")
        }

    }
}

// Package the system media bridges; Linux JVM uses the installed GStreamer runtime.
val jvmBridgeHost = System.getProperty("os.name").lowercase()
val jvmBridgeRoot = layout.buildDirectory.dir("generated/jvmNative/native")
val jvmPrebuiltRoot = providers.environmentVariable("KMPLAYER_JVM_NATIVE_DIR")
val jvmNativeIncludes = file("src/nativeInterop/cinterop/include")
val jvmNativeSource = file("src/nativeInterop/cinterop")
val jvmNativeKonan = File(System.getProperty("user.home"), ".konan/dependencies")
val jvmNativeLlvm = jvmNativeKonan.listFiles()?.filter { it.name.matches(Regex("llvm-\\d+-x86_64-linux-essentials-.*")) }
    ?.maxByOrNull { it.name }?.resolve("bin/clang")
val jvmNativeMingw = jvmNativeKonan.resolve("msys2-mingw-w64-x86_64-2")

val buildJvmWindows = tasks.register<Exec>("buildJvmNativeBridgeWindowsX64") {
    description = "Compiles the Windows x64 Media Foundation shared library packaged into JVM resources."
    val output = jvmBridgeRoot.map { it.file("windows-x86_64/kmplayer_mf.dll") }
    inputs.files(jvmNativeSource.resolve("kmplayer_mf_bridge.cpp"))
    inputs.dir(jvmNativeIncludes)
    outputs.file(output)
    doFirst {
        output.get().asFile.parentFile.mkdirs()
        val common = listOf(
            "-shared", "-std=c++17", "-O2", "-DKMPLAYER_MF_SHARED", "-D_WIN32_WINNT=0x0A00",
            "-DWINVER=0x0A00", "-DWIN32_LEAN_AND_MEAN", "-DNOMINMAX", "-I${jvmNativeIncludes.absolutePath}",
            jvmNativeSource.resolve("kmplayer_mf_bridge.cpp").absolutePath,
        )
        val libraries = listOf(
            "-lmfplat", "-lmfuuid", "-lole32", "-loleaut32", "-ld3d11", "-ldxgi", "-luuid", "-lwinhttp", "-lws2_32",
        )
        val override = providers.environmentVariable("KMPLAYER_JVM_WINDOWS_X64_CXX").orNull?.trim()?.split(Regex("\\s+"))
        val compiler = override ?: if (jvmBridgeHost.contains("windows")) {
            listOf("g++")
        } else {
            check(jvmNativeLlvm?.isFile == true && jvmNativeMingw.isDirectory) {
                "Set KMPLAYER_JVM_WINDOWS_X64_CXX to a MinGW C++ compiler, or supply KMPLAYER_JVM_NATIVE_DIR"
            }
            listOf(
                jvmNativeLlvm!!.absolutePath,
                "--driver-mode=g++",
                "--target=x86_64-w64-windows-gnu",
                "--sysroot=${jvmNativeMingw.absolutePath}",
            )
        }
        commandLine(
            compiler + common + listOf("-static", "-static-libgcc", "-static-libstdc++") + libraries +
                listOf(
                    "-Wl,--start-group", "-lstdc++", "-lgcc_eh", "-lgcc", "-lwinpthread", "-Wl,--end-group",
                    "-o", output.get().asFile.absolutePath,
                ),
        )
    }
}

val buildJvmMac = listOf("X64" to "x86_64", "Arm64" to "aarch64").map { pair ->
    val suffix = pair.first
    val arch = pair.second
    tasks.register<Exec>("buildJvmNativeBridgeMacos$suffix") {
        description = "Compiles the macOS $arch AVFoundation dynamic library packaged into JVM resources."
        val output = jvmBridgeRoot.map { it.file("macos-$arch/libkmplayer_av.dylib") }
        inputs.files(jvmNativeSource.resolve("kmplayer_av_bridge.m"))
        inputs.dir(jvmNativeIncludes)
        outputs.file(output)
        doFirst {
            output.get().asFile.parentFile.mkdirs()
            val compiler = providers.environmentVariable("KMPLAYER_JVM_MACOS_${suffix.uppercase()}_CC").orNull
                ?.trim()?.split(Regex("\\s+")) ?: listOf("xcrun", "--sdk", "macosx", "clang")
            commandLine(
                compiler + listOf(
                    "-dynamiclib", "-O2", "-fobjc-arc", "-fblocks", "-arch", if (arch == "aarch64") "arm64" else arch,
                    "-mmacosx-version-min=11.0", "-I${jvmNativeIncludes.absolutePath}",
                    jvmNativeSource.resolve("kmplayer_av_bridge.m").absolutePath,
                    "-framework", "Foundation", "-framework", "AVFoundation", "-framework", "CoreMedia",
                    "-framework", "CoreVideo", "-framework", "CoreImage", "-framework", "CoreGraphics",
                    "-framework", "MediaToolbox", "-framework", "AudioToolbox",
                    "-Wl,-install_name,@rpath/libkmplayer_av.dylib", "-o", output.get().asFile.absolutePath,
                ),
            )
        }
    }
}

val jvmBridgeFiles = listOf(
    "windows-x86_64/kmplayer_mf.dll",
    "macos-x86_64/libkmplayer_av.dylib",
    "macos-aarch64/libkmplayer_av.dylib",
)
val jvmRequiredBridges = providers.gradleProperty("kmplayer.requireAllJvmNatives").map(String::toBoolean).orElse(false)

val verifyJvmNativeBridges = tasks.register("verifyJvmNativeBridges") {
    description = "Verifies that all required JVM native media bridges are present before packaging."
    mustRunAfter(buildJvmWindows)
    mustRunAfter(buildJvmMac)
    doLast {
        val missing = jvmBridgeFiles.filter { relative ->
            jvmPrebuiltRoot.orNull?.let { File(it, relative).isFile } != true &&
                !jvmBridgeRoot.get().file(relative).asFile.isFile
        }
        check(missing.isEmpty()) {
            "Missing JVM native bridges: $missing. Build on Windows/macOS or set KMPLAYER_JVM_NATIVE_DIR."
        }
    }
}

tasks.named<ProcessResources>("jvmProcessResources") {
    // Prebuilt release files take precedence over locally generated files.
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    jvmPrebuiltRoot.orNull?.let { from(it) { into("native") } }
    from(jvmBridgeRoot) { into("native") }
    if (jvmPrebuiltRoot.orNull?.let { File(it, jvmBridgeFiles[0]).isFile } != true &&
        (jvmBridgeHost.contains("windows") || jvmBridgeHost.contains("linux") && jvmNativeLlvm?.isFile == true && jvmNativeMingw.isDirectory)
    ) {
        dependsOn(buildJvmWindows)
    }
    if (jvmBridgeHost.contains("mac")) dependsOn(buildJvmMac)
    if (jvmRequiredBridges.get()) dependsOn(verifyJvmNativeBridges)
}

tasks.named<Jar>("jvmJar") {
    if (jvmRequiredBridges.get()) dependsOn(verifyJvmNativeBridges)
}

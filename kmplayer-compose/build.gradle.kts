@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.publish.maven.MavenPublication

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
    id("dev.brahmkshatriya.compose")
    id("com.android.kotlin.multiplatform.library")
    id("com.vanniktech.maven.publish")
}

val composeNativeVersion = providers.gradleProperty("composeNativeVersion").get()
val officialComposeVersion = providers.gradleProperty("composeUiVersion").get()
// Compose 1.11+ removed Intel iOS artifacts. Keep that simulator on the last
// supported Compose and Skiko releases.
val intelIosComposeVersion = "1.10.3"
val intelIosSkikoVersion = "0.9.37.4"
val (androidCompileSdk, androidCompileSdkMinor) =
    providers.gradleProperty("androidSdkPlatformVersion").get().split('.').map(String::toInt)
val androidMinSdk = providers.gradleProperty("androidMinSdk").get().toInt()
val media3Version = providers.gradleProperty("media3Version").get()
val applePublication = providers.gradleProperty("kmplayer.applePublication").orNull == "true"

kotlin {
    explicitApi()

    if (!applePublication) {
        linuxX64()
        linuxArm64()
        mingwX64()
    }
    macosX64()
    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    iosX64()
    jvm { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

    js { browser() }
    wasmJs { browser() }

    android {
        namespace = "dev.brahmkshatriya.kmplayer.compose"
        compileSdk {
            version = release(androidCompileSdk) { minorApiLevel = androidCompileSdkMinor }
        }
        minSdk = androidMinSdk
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":kmplayer"))
            compileOnly("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
            compileOnly("org.jetbrains.compose.ui:ui:$officialComposeVersion")
        }

        desktopNativeMain.dependencies {
            api("dev.brahmkshatriya.compose.runtime:runtime:$composeNativeVersion")
            api("dev.brahmkshatriya.compose.ui:ui:$composeNativeVersion")
            implementation("dev.brahmkshatriya.compose.foundation:foundation:$composeNativeVersion")
            implementation("dev.brahmkshatriya.compose.desktop:desktop-native:$composeNativeVersion")
        }

        androidMain.dependencies {
            api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
            api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
            implementation("androidx.media3:media3-ui:$media3Version")
        }

        val iosMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api("org.jetbrains.compose.runtime:runtime:$intelIosComposeVersion")
                api("org.jetbrains.compose.ui:ui:$intelIosComposeVersion")
            }
        }
        iosArm64Main {
            dependsOn(iosMain)
            dependencies {
                api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
                api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
            }
        }
        iosSimulatorArm64Main {
            dependsOn(iosMain)
            dependencies {
                api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
                api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
            }
        }
        iosX64Main { dependsOn(iosMain) }
        jvmMain.dependencies {
            api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
            api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
        }

        jsMain.dependencies {
            api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
            api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
        }
        wasmJsMain.dependencies {
            api("org.jetbrains.compose.runtime:runtime:$officialComposeVersion")
            api("org.jetbrains.compose.ui:ui:$officialComposeVersion")
        }

        jsMain { kotlin.srcDir("src/webMain/kotlin") }
        wasmJsMain { kotlin.srcDir("src/webMain/kotlin") }
        // The video surfaces use interop APIs from the target KLIBs.
        if (!applePublication) {
            linuxX64Main { kotlin.srcDir("src/linuxInterop/kotlin") }
            linuxArm64Main { kotlin.srcDir("src/linuxInterop/kotlin") }
        }
        macosX64Main { kotlin.srcDir("src/macosInterop/kotlin") }
        macosArm64Main { kotlin.srcDir("src/macosInterop/kotlin") }
    }
}

afterEvaluate {
    configurations.matching { it.name.startsWith("iosX64", ignoreCase = true) }.configureEach {
        resolutionStrategy.dependencySubstitution {
            all {
                val module = requested as? org.gradle.api.artifacts.component.ModuleComponentSelector ?: return@all
                when {
                    module.group in setOf("androidx.compose.runtime", "org.jetbrains.compose.runtime") ->
                        useTarget("androidx.compose.runtime:${module.module}:1.10.5")
                    // The Intel Compose UI binary includes its Skiko interop.
                    module.group == "org.jetbrains.compose.ui" && module.module == "ui-skiko" ->
                        useTarget("org.jetbrains.compose.ui:ui:$intelIosComposeVersion")
                    module.group.startsWith("org.jetbrains.compose.") ->
                        useTarget("${module.group}:${module.module}:$intelIosComposeVersion")
                    module.group == "org.jetbrains.skiko" ->
                        useTarget("${module.group}:${module.module}:$intelIosSkikoVersion")
                    module.group.startsWith("androidx.") || module.group.startsWith("org.jetbrains.androidx.") ->
                        useTarget("${module.group}:${module.module}:${module.version}")
                }
            }
        }
    }
}

publishing.publications.withType<MavenPublication>().matching { it.name == "iosX64" }.configureEach {
    // Publish the dependencies that actually support the Intel simulator.
    versionMapping {
        allVariants { fromResolutionOf("iosX64CompileKlibraries") }
    }
}

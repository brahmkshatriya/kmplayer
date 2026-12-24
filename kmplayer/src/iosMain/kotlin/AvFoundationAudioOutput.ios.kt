@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVPlayer

internal actual fun supportsPlatformAudioOutputDevice(): Boolean = false

internal actual fun applyPlatformAudioOutputDevice(player: AVPlayer, deviceId: String?) = Unit

@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVPlayer

internal expect fun supportsPlatformAudioOutputDevice(): Boolean

internal expect fun applyPlatformAudioOutputDevice(player: AVPlayer, deviceId: String?)

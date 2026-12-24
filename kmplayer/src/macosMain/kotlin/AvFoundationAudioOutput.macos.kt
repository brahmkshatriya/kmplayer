@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.audioOutputDeviceUniqueID

internal actual fun supportsPlatformAudioOutputDevice(): Boolean = true

internal actual fun applyPlatformAudioOutputDevice(player: AVPlayer, deviceId: String?) {
    player.audioOutputDeviceUniqueID = deviceId
}

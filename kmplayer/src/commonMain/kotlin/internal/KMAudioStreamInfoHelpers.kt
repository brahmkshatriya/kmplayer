package dev.brahmkshatriya.kmplayer.internal

internal data class KMResolvedBitrate(
    val bitrateBps: Int?,
    val estimated: Boolean,
)

internal fun normalizeAudioCodecName(
    mimeType: String?,
    codecTag: String?,
    uri: String? = null,
): String? {
    val tag = codecTag?.trim()?.lowercase().orEmpty()
    if (tag.isNotEmpty()) {
        codecFromToken(tag)?.let { return it }
    }
    val mime = mimeType?.trim()?.lowercase().orEmpty()
    if (mime.isNotEmpty()) {
        val codecsParam = mime.substringAfter("codecs=", "").substringBefore(';').trim('"', '\'', ' ')
        if (codecsParam.isNotEmpty()) {
            codecFromToken(codecsParam)?.let { return it }
        }
        val baseMime = mime.substringBefore(';').trim()
        codecFromMime(baseMime)?.let { return it }
    }
    if (!uri.isNullOrBlank()) {
        val ext = uri.substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .substringAfterLast('.', "")
            .lowercase()
        codecFromExtension(ext)?.let { return it }
    }
    return null
}

internal fun isLosslessAudioCodec(codec: String?, mimeType: String?): Boolean {
    val normalized = codec?.trim()?.uppercase()
        ?: normalizeAudioCodecName(mimeType, null)?.uppercase()
        ?: return false
    return normalized == "FLAC" ||
        normalized == "ALAC" ||
        normalized == "WAV" ||
        normalized == "PCM" ||
        normalized == "AIFF" ||
        normalized == "APE" ||
        normalized == "WAVPACK" ||
        normalized == "TRUEHD" ||
        normalized == "MLP" ||
        normalized == "DSD"
}

internal fun isManifestMimeType(mimeType: String?): Boolean {
    val base = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return false
    return base == "application/x-mpegurl" ||
        base == "application/vnd.apple.mpegurl" ||
        base == "audio/mpegurl" ||
        base == "audio/x-mpegurl" ||
        base == "application/dash+xml"
}

internal fun estimateBitrateFromSizeBps(byteCount: Long?, durationMs: Long?): Int? {
    val bytes = byteCount?.takeIf { it > 0L } ?: return null
    val duration = durationMs?.takeIf { it >= 1_000L } ?: return null
    val bps = (bytes * 8_000L) / duration
    return bps.takeIf { it in 8_000L..100_000_000L }?.toInt()
}

private fun codecFromToken(token: String): String? = when {
    token.contains("flac") -> "FLAC"
    token.contains("alac") -> "ALAC"
    token.contains("opus") -> "Opus"
    token.contains("vorbis") -> "Vorbis"
    token.contains("mp4a.6b") || token.contains("mp4a.69") ||
        token.contains("mp3") || token.contains("mpeg-1 layer 3") || token.contains("layer 3") -> "MP3"
    token.contains("mp4a.40") || token.contains("aac") -> "AAC"
    token.contains("ac-4") || token.contains("ac4") -> "AC-4"
    token.contains("ec-3") || token.contains("eac3") || token.contains("e-ac-3") -> "E-AC-3"
    token.contains("ac-3") || token.contains("ac3") -> "AC-3"
    token.contains("truehd") || token.contains("mlpa") -> "TrueHD"
    token.contains("wavpack") -> "WavPack"
    token.contains("monkey") || token == "ape" -> "APE"
    token.contains("aiff") -> "AIFF"
    token.contains("pcm") || token.contains("wav") || token.contains("lpcm") || token.contains("raw") -> "WAV"
    token.contains("wma") -> "WMA"
    else -> null
}

private fun codecFromMime(baseMime: String): String? = when (baseMime) {
    "audio/flac", "audio/x-flac" -> "FLAC"
    "audio/alac" -> "ALAC"
    "audio/opus" -> "Opus"
    "audio/vorbis" -> "Vorbis"
    "audio/mpeg", "audio/mp3", "audio/mpeg-l3" -> "MP3"
    "audio/mp4a-latm", "audio/aac", "audio/x-aac" -> "AAC"
    "audio/ogg" -> "OGG"
    "audio/raw", "audio/wav", "audio/x-wav", "audio/wave", "audio/l16", "audio/l24" -> "WAV"
    "audio/aiff", "audio/x-aiff" -> "AIFF"
    "audio/ac3" -> "AC-3"
    "audio/eac3", "audio/eac3-joc" -> "E-AC-3"
    "audio/ac4" -> "AC-4"
    "audio/true-hd" -> "TrueHD"
    "audio/x-ape" -> "APE"
    "audio/x-wavpack" -> "WavPack"
    "audio/x-ms-wma" -> "WMA"
    else -> null
}

private fun codecFromExtension(ext: String): String? = when (ext) {
    "flac" -> "FLAC"
    "alac" -> "ALAC"
    "opus" -> "Opus"
    "ogg", "oga" -> "Vorbis"
    "mp3" -> "MP3"
    "aac" -> "AAC"
    "wav" -> "WAV"
    "aif", "aiff" -> "AIFF"
    "ape" -> "APE"
    "wv" -> "WavPack"
    "wma" -> "WMA"
    else -> null
}

package com.purevideo.offline

/**
 * One concrete video stream returned by yt-dlp.
 * The selector is the exact format_id, not a guessed quality ceiling.
 */
data class VideoFormatOption(
    val formatId: String,
    val extension: String,
    val width: Int,
    val height: Int,
    val fps: Double,
    val videoCodec: String,
    val audioCodec: String
) {
    val label: String
        get() {
            val resolution = when {
                width > 0 && height > 0 -> "${width}×${height}"
                height > 0 -> "${height}p"
                else -> "دقة غير محددة"
            }
            val frameRate = if (fps > 0) " · ${fps.toInt()}fps" else ""
            val codec = videoCodec.substringBefore('.')
                .takeIf { it.isNotBlank() && it != "unknown" }
                ?.uppercase()
                ?.let { " · $it" }.orEmpty()
            val audio = if (audioCodec.isNotBlank() && audioCodec != "none") " · صوت مدمج" else " · فيديو فقط"
            return "${extension.uppercase()} · $resolution$frameRate$codec$audio"
        }
}

object VideoFormatSelector {
    /** Keep every distinct video format, including different containers/codecs at the same resolution. */
    fun fromFormats(available: Collection<VideoFormatOption>): List<VideoFormatOption> {
        return available
            .filter { it.formatId.isNotBlank() && it.videoCodec.isNotBlank() && it.videoCodec != "none" }
            .distinctBy { it.formatId }
            .sortedWith(
                compareByDescending<VideoFormatOption> { it.height }
                    .thenByDescending { it.width }
                    .thenByDescending { it.fps }
                    .thenBy { it.extension }
                    .thenBy { it.formatId }
            )
    }
}

package com.purevideo.offline

/**
 * Builds yt-dlp format selectors from video heights discovered during inspection.
 * The selector prefers separate video/audio streams and falls back to a
 * progressive format when the site provides one.
 */
data class VideoQualityOption(
    val label: String,
    val selector: String
)

object VideoFormatSelector {
    fun fromHeights(availableHeights: Collection<Int>): List<VideoQualityOption> {
        val heights = availableHeights
            .filter { it > 0 }
            .distinct()
            .sortedDescending()

        if (heights.isEmpty()) {
            return listOf(
                VideoQualityOption(
                    label = "أفضل جودة متاحة",
                    selector = "bestvideo+bestaudio/best"
                )
            )
        }

        return heights.map { height ->
            VideoQualityOption(
                label = "${height}p",
                selector = "bestvideo[height<=${height}]+bestaudio/best[height<=${height}]/best"
            )
        }
    }
}

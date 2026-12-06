package com.purevideo.offline

/**
 * Converts discovered video heights into stable quality choices.
 * yt-dlp selects video and audio streams separately at download time.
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
            return listOf(VideoQualityOption("أفضل جودة متاحة", "best"))
        }

        return heights.map { height ->
            VideoQualityOption(
                label = "${height}p",
                selector = height.toString()
            )
        }
    }
}

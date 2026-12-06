package com.purevideo.offline

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoFormatSelectorTest {
    @Test
    fun sortsAndDeduplicatesAvailableHeights() {
        val options = VideoFormatSelector.fromHeights(listOf(720, 1080, 480, 720, 0, -1))

        assertEquals(listOf("1080p", "720p", "480p"), options.map { it.label })
        assertEquals(
            "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best",
            options.first().selector
        )
    }

    @Test
    fun usesBestAvailableFallbackWhenNoHeightIsReported() {
        val options = VideoFormatSelector.fromHeights(emptyList())

        assertEquals(1, options.size)
        assertEquals("أفضل جودة متاحة", options.single().label)
        assertEquals("bestvideo+bestaudio/best", options.single().selector)
    }
}

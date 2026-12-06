package com.purevideo.offline

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoFormatSelectorTest {
    @Test
    fun keepsAllVideoFormatsIncludingSameResolutionAndDifferentExtensions() {
        val formats = listOf(
            VideoFormatOption("137", "mp4", 1920, 1080, 30.0, "avc1.640028", "none"),
            VideoFormatOption("248", "webm", 1920, 1080, 60.0, "vp9", "none"),
            VideoFormatOption("22", "mp4", 1280, 720, 30.0, "avc1", "mp4a"),
            VideoFormatOption("137", "mp4", 1920, 1080, 30.0, "avc1.640028", "none"),
            VideoFormatOption("audio", "m4a", 0, 0, 0.0, "none", "mp4a")
        )

        val options = VideoFormatSelector.fromFormats(formats)

        assertEquals(listOf("248", "137", "22"), options.map { it.formatId })
        assertEquals(
            listOf(
                "WEBM · 1920×1080 · 60fps · VP9 · فيديو فقط",
                "MP4 · 1920×1080 · 30fps · AVC1 · فيديو فقط",
                "MP4 · 1280×720 · 30fps · AVC1 · صوت مدمج"
            ),
            options.map { it.label }
        )
    }

    @Test
    fun returnsNoVideoChoicesWhenExtractorHasNoVideoStreams() {
        val options = VideoFormatSelector.fromFormats(
            listOf(VideoFormatOption("audio", "m4a", 0, 0, 0.0, "none", "mp4a"))
        )
        assertEquals(0, options.size)
    }
}

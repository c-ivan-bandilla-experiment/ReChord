package com.music.bitchord.data.aifilter

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMusicFilterTest {

    @Test
    fun parseAiBlocklist_extractsHandlesCompactHandlesAndChannelIds() {
        val raw = """
            ! AiSList header comment
            # Another comment
            @SlopChannel
            @Mixed_Case-AI
            UC1234567890abcdefghijkl
            not-a-valid-entry
            @
        """.trimIndent()

        val parsed = AiMusicFilter.parseAiBlocklist(raw)
        assertEquals(setOf("slopchannel", "mixed_case-ai"), parsed.handles)
        assertEquals(setOf("slopchannel", "mixedcaseai"), parsed.compactHandles)
        assertEquals(setOf("UC1234567890abcdefghijkl"), parsed.channelIds)
        assertEquals(3, parsed.totalCount)
    }

    @Test
    fun extractUploaderIdentity_handlesPercentEncodedAndChannelUrls() {
        val handle = AiMusicFilter.extractUploaderIdentity("https://www.youtube.com/@Caf%C3%A9AI/videos")
        assertEquals("caféai", handle.handle)
        assertEquals("", handle.channelId)

        val channel = AiMusicFilter.extractUploaderIdentity("https://www.youtube.com/channel/UC1234567890abcdefghijkl")
        assertEquals("", channel.handle)
        assertEquals("UC1234567890abcdefghijkl", channel.channelId)

        assertTrue(AiMusicFilter.extractUploaderIdentity(null).isEmpty)
    }

    @Test
    fun isLikelyYouTubeVideoId_rejectsLocalAndThirdPartyIds() {
        assertTrue(AiMusicFilter.isLikelyYouTubeVideoId("dQw4w9WgXcQ"))
        assertFalse(AiMusicFilter.isLikelyYouTubeVideoId("local:12345"))
        assertFalse(AiMusicFilter.isLikelyYouTubeVideoId("qobuz:987654"))
        assertFalse(AiMusicFilter.isLikelyYouTubeVideoId("file:///music/a.flac"))
        assertFalse(AiMusicFilter.isLikelyYouTubeVideoId("short"))
    }

    @Test
    fun dualKeyMatching_andAllowlistOverride() {
        val blocklist = AiBlocklistIndex(
            handles = setOf("aiband"),
            compactHandles = setOf("aiband"),
            channelIds = setOf("UC1234567890abcdefghijkl"),
        )
        assertTrue(
            AiMusicFilter.isItemBlocked(
                videoId = "dQw4w9WgXcQ",
                channelIds = listOf("UC1234567890abcdefghijkl"),
                blocklist = blocklist,
                allowlist = emptySet(),
                flagged = emptySet(),
            ),
        )
        assertFalse(
            AiMusicFilter.isItemBlocked(
                videoId = "dQw4w9WgXcQ",
                channelIds = listOf("UC1234567890abcdefghijkl"),
                blocklist = blocklist,
                allowlist = setOf("UC1234567890abcdefghijkl"),
                flagged = setOf("dQw4w9WgXcQ"),
            ),
        )
    }

    @Test
    fun compactArtistNameMatching_catchesArtistCardsBulletSubtitlesAndRespectsShortNamesAndAllowlist() {
        val blocklist = AiMusicFilter.parseAiBlocklist(
            """
            @skateavenueph
            @Any_AI-Band
            @sia
            """.trimIndent(),
        )
        // Artist card with no videoId matches via compact artist name
        assertTrue(
            AiMusicFilter.isItemBlocked(
                videoId = null,
                channelIds = emptyList(),
                artistKeys = AiMusicFilter.extractCompactArtistKeys(listOf("Skate Avenue PH")),
                blocklist = blocklist,
                allowlist = emptySet(),
                flagged = emptySet(),
            ),
        )
        // Hyphenated/underscored handle matches spaced artist name in bullet-separated subtitle
        assertTrue(
            AiMusicFilter.isItemBlocked(
                videoId = null,
                channelIds = emptyList(),
                artistKeys = AiMusicFilter.extractCompactArtistKeys(listOf("Any AI Band • 50K plays")),
                blocklist = blocklist,
                allowlist = emptySet(),
                flagged = emptySet(),
            ),
        )
        // Short names (< 5 chars) never match by artist name
        assertFalse(
            AiMusicFilter.isItemBlocked(
                videoId = null,
                channelIds = emptyList(),
                artistKeys = AiMusicFilter.extractCompactArtistKeys(listOf("Sia")),
                blocklist = blocklist,
                allowlist = emptySet(),
                flagged = emptySet(),
            ),
        )
        // Personal allowlist overrides artist-name match
        assertFalse(
            AiMusicFilter.isItemBlocked(
                videoId = null,
                channelIds = emptyList(),
                artistKeys = AiMusicFilter.extractCompactArtistKeys(listOf("Skate Avenue PH")),
                blocklist = blocklist,
                allowlist = setOf("@skateavenueph"),
                flagged = emptySet(),
            ),
        )
    }

    @Test
    fun filterList_whenDisabled_isHealthyPathNoOp() = runBlocking {
        val prev = AiMusicFilter.enabled.value
        try {
            AiMusicFilter.enabled.value = false
            val items = listOf("dQw4w9WgXcQ", "local:42")
            val kept = AiMusicFilter.filterList(items, waitMs = 0L, videoIdOf = { it })
            assertEquals(items, kept)
        } finally {
            AiMusicFilter.enabled.value = prev
        }
    }
}

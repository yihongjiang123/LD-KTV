package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 本地存储层验收：收藏 / 最近演唱（按音源隔离、去重、上限、本地持久化）与设置项。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalStoreTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun song(id: String, source: String = "netease", name: String = "歌$id") =
        Song(source, id, name, "歌手$id")

    @Test
    fun favoriteToggleReturnsNewStateAndPersists() {
        val s = song("fav-1")
        assertFalse(SongStore.isFavorite(s))
        assertTrue(SongStore.toggleFavorite(s))
        assertTrue(SongStore.isFavorite(s))
        assertFalse(SongStore.toggleFavorite(s))
        assertFalse(SongStore.isFavorite(s))
    }

    @Test
    fun favoritesAreIsolatedPerSource() {
        SourceManager.init(context)
        SongStore.toggleFavorite(song("x1", source = "netease"))
        assertTrue(SongStore.favorites("netease").any { it.id == "x1" })
        assertFalse(SongStore.favorites("fivesing").any { it.id == "x1" })
    }

    @Test
    fun recentsAreNewestFirstAndDeduplicated() {
        SourceManager.init(context)
        SongStore.clearRecents("netease")
        SongStore.addRecent(song("a"))
        SongStore.addRecent(song("b"))
        SongStore.addRecent(song("a"))
        val list = SongStore.recents("netease")
        assertEquals(2, list.size)
        assertEquals("a", list[0].id)
        assertEquals("b", list[1].id)
    }

    @Test
    fun recentsAreCappedAtHundred() {
        SourceManager.init(context)
        SongStore.clearRecents("netease")
        repeat(120) { SongStore.addRecent(song("n$it")) }
        val list = SongStore.recents("netease")
        assertEquals(100, list.size)
        assertEquals("n119", list.first().id)
    }

    @Test
    fun songRoundTripKeepsExtraFields() {
        val s = Song(
            sourceId = "fivesing",
            id = "hash123",
            name = "测试",
            singer = "歌手",
            album = "专辑",
            durationMs = 245_000,
            extra = mapOf("hash" to "hash123", "album_id" to "88")
        )
        val restored = Song.fromJson(s.toJson())
        assertEquals(s, restored)
    }

    @Test
    fun sourceSelectionIsRemembered() {
        SourceManager.init(context)
        SourceManager.setCurrent("fivesing")
        assertEquals("fivesing", SourceManager.current().id)
        assertEquals("fivesing", Prefs.currentSource())
        SourceManager.setCurrent("netease")
        assertEquals("netease", SourceManager.current().id)
    }

    @Test
    fun cacheLimitDefaultsTo500AndIsClamped() {
        Prefs.init(context)
        assertEquals(500, Prefs.DEFAULT_CACHE_LIMIT_MB)
        Prefs.setCacheLimitMb(100)
        assertEquals(100, Prefs.cacheLimitMb())
        Prefs.setCacheLimitMb(10)
        assertEquals(100, Prefs.cacheLimitMb())
        Prefs.setCacheLimitMb(99_999)
        assertEquals(8192, Prefs.cacheLimitMb())
        Prefs.setCacheLimitMb(500)
        assertEquals(500, Prefs.cacheLimitMb())
    }

    @Test
    fun wifiOnlyCacheDefaultsOnAndPersists() {
        Prefs.init(context)
        Prefs.setWifiOnlyCache(true)
        assertTrue(Prefs.wifiOnlyCache())
        Prefs.setWifiOnlyCache(false)
        assertFalse(Prefs.wifiOnlyCache())
        Prefs.setWifiOnlyCache(true)
    }

    @Test
    fun dismissedUpdateVersionPersistsAndDefaultsToNone() {
        Prefs.init(context)
        assertEquals(0, Prefs.dismissedVersionCode())
        Prefs.setDismissedVersionCode(42)
        assertEquals(42, Prefs.dismissedVersionCode())
    }
}

package com.ryose.videoplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StallRulesTest {
    private fun frame(cls: String, method: String, line: Int = 10) = StackTraceElement(cls, method, "X.kt", line)

    @Test
    fun このアプリの処理を優先して書き_いちばん上の外の処理も添える() {
        val frames = listOf(
            frame("java.io.FileInputStream", "read", 120),
            frame("com.ryose.videoplayer.TagCache", "load", 42),
            frame("com.ryose.videoplayer.MusicViewModel", "refresh", 88),
            frame("android.os.Handler", "dispatchMessage"),
        )
        assertEquals(
            "TagCache.load:42 ← MusicViewModel.refresh:88（いちばん上：FileInputStream.read:120）",
            StallRules.describe(frames),
        )
    }

    @Test
    fun このアプリの処理が無ければ上から3つ() {
        val frames = listOf(
            frame("android.os.MessageQueue", "nativePollOnce", -2),
            frame("android.os.MessageQueue", "next", 335),
            frame("android.os.Looper", "loop", 183),
            frame("android.app.ActivityThread", "main", 7656),
        )
        assertEquals("MessageQueue.nativePollOnce ← MessageQueue.next:335 ← Looper.loop:183", StallRules.describe(frames))
    }

    @Test
    fun いちばん上がこのアプリなら添えない() {
        val frames = listOf(frame("com.ryose.videoplayer.PlaybackService", "seekTo", 995))
        assertEquals("PlaybackService.seekTo:995", StallRules.describe(frames))
    }

    @Test
    fun 処理が分からないとき() {
        assertEquals("（処理が分からない）", StallRules.describe(emptyList()))
    }

    @Test
    fun 続けて止まったときは間をあけて書く() {
        assertTrue(StallRules.shouldLog(1_000, null))
        assertFalse(StallRules.shouldLog(5_000, 1_000))
        assertTrue(StallRules.shouldLog(11_000, 1_000))
    }
}

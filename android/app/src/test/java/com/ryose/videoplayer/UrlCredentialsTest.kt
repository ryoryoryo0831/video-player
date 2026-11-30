package com.ryose.videoplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UrlCredentialsTest {
    @Test
    fun ユーザーとパスワードを取り出してURLから外す() {
        val s = UrlCredentials.split("smb://taro:secret@192.168.0.2/share/movie.mkv")
        assertEquals("smb://192.168.0.2/share/movie.mkv", s.url)
        assertEquals("taro", s.user)
        assertEquals("secret", s.password)
    }

    @Test
    fun パスワードの中の記号も戻す() {
        val s = UrlCredentials.split("http://u%40home:p%3Aa+ss%2F@example.com:8080/a.mp4?x=1")
        assertEquals("http://example.com:8080/a.mp4?x=1", s.url)
        assertEquals("u@home", s.user)
        assertEquals("p:a+ss/", s.password)
    }

    @Test
    fun ユーザーだけのURL() {
        val s = UrlCredentials.split("ftp://guest@nas/video.avi")
        assertEquals("ftp://nas/video.avi", s.url)
        assertEquals("guest", s.user)
        assertNull(s.password)
    }

    @Test
    fun ログイン情報が無いURLはそのまま() {
        for (url in listOf(
            "https://example.com/a.mp4",
            "https://example.com/path/@user/a.mp4", // パスの中の @ はログイン情報ではない
            "https://example.com/a.mp4?mail=a@b.c",
            "udp://@239.0.0.1:1234",
            "not a url",
        )) {
            val s = UrlCredentials.split(url)
            assertEquals(url, s.url)
            assertNull(s.user)
        }
    }
}

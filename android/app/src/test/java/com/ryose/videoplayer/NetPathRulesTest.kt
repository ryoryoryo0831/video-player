package com.ryose.videoplayer

import com.ryose.videoplayer.NetPathRules.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetPathRulesTest {
    private val fav = "smb://LS210D452/share/0_%E5%85%B1%E9%80%9A/%E3%82%A2%E3%83%8B%E3%83%A1"

    @Test
    fun 一つ上のフォルダ() {
        assertEquals(fav, NetPathRules.parentOf("$fav/a%20b.mkv"))
        assertEquals("smb://LS210D452/share", NetPathRules.parentOf("smb://LS210D452/share/a.mkv"))
        assertEquals("smb://LS210D452/", NetPathRules.parentOf("smb://LS210D452/share"))
        assertEquals("smb://LS210D452/", NetPathRules.parentOf("smb://LS210D452/share/"))
        assertEquals("ftp://user@pc:2121/sub", NetPathRules.parentOf("ftp://user@pc:2121/sub/x.srt"))
    }

    @Test
    fun 一つ上が無い_分からないときはnull() {
        assertNull(NetPathRules.parentOf("smb://LS210D452/"))
        assertNull(NetPathRules.parentOf("smb://LS210D452"))
        assertNull(NetPathRules.parentOf("upnp://192.168.0.2/abc/def"))
        assertNull(NetPathRules.parentOf("https://example.com/a.mp4"))
        assertNull(NetPathRules.parentOf("smb:///share/a.mkv"))
        assertNull(NetPathRules.parentOf("/sdcard/a.mkv"))
    }

    @Test
    fun サーバーが分からなければホスト名から始める() {
        assertEquals(
            listOf(
                Step("smb://LS210D452/", "LS210D452"),
                Step("smb://LS210D452/share", "share"),
                Step("smb://LS210D452/share/0_%E5%85%B1%E9%80%9A", "0_共通"),
                Step(fav, "アニメ"),
            ),
            NetPathRules.chain(fav, "アニメ", null),
        )
    }

    @Test
    fun 登録したサーバーの下なら_その名前から始める() {
        val base = Step("smb://LS210D452/share/", "家の NAS")
        assertEquals(
            listOf(
                base,
                Step("smb://LS210D452/share/0_%E5%85%B1%E9%80%9A", "0_共通"),
                Step(fav, "アニメ"),
            ),
            NetPathRules.chain(fav, "アニメ", base),
        )
    }

    @Test
    fun 下に無いサーバーは使わない() {
        val base = Step("smb://LS210D452/other", "別の共有")
        assertEquals("LS210D452", NetPathRules.chain(fav, "アニメ", base)!!.first().title)
    }

    @Test
    fun お気に入りがサーバーそのものなら1段だけ() {
        assertEquals(listOf(Step("smb://nas/", "nas")), NetPathRules.chain("smb://nas/", "nas", null))
    }

    @Test
    fun 階層の分からないURLはnull() {
        assertNull(NetPathRules.chain("upnp://http://192.168.0.2:8200/rootDesc.xml", "x", null))
        assertNull(NetPathRules.chain("http://example.com/a/b", "b", null))
        assertNull(NetPathRules.chain("smb://nas/a?x=1", "a", null))
    }

    @Test
    fun ホスト名からユーザーとポートを外す() {
        assertEquals("nas", NetPathRules.hostOf("user@nas:445"))
        assertEquals("fe80::1", NetPathRules.hostOf("[fe80::1]:21"))
    }

    @Test
    fun 文字に戻す_プラスはそのまま_壊れた書き方は残す() {
        assertEquals("a+b c", NetPathRules.decode("a+b%20c"))
        assertEquals("100%", NetPathRules.decode("100%"))
        assertEquals("%zz", NetPathRules.decode("%zz"))
    }
}

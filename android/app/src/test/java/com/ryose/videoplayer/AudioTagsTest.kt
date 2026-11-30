package com.ryose.videoplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/** 自前のタグ読み取り（ID3・FLAC・Ogg）。作ったバイト列のファイルで確かめる */
class AudioTagsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    /** Vorbis コメント（ベンダー名、件数、"KEY=値"） */
    private fun vorbisComment(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray()
        out.write(le32(vendor.size)); out.write(vendor)
        out.write(le32(entries.size))
        for (e in entries) {
            val b = e.toByteArray(Charsets.UTF_8)
            out.write(le32(b.size)); out.write(b)
        }
        return out.toByteArray()
    }

    private fun file(name: String, bytes: ByteArray): String =
        File(tmp.root, name).apply { writeBytes(bytes) }.path

    @Test
    fun FLACのUTF8のタグ() {
        // 2026-11-30 にタブレットで確かめた実物と同じ曲名（ファイルのタグは正しい UTF-8）
        val comment = vorbisComment("TITLE=ətˈæk 0N tάɪtn", "ARTIST=小林未郁 & 澤野弘之", "ALBUM=TVアニメ「進撃の巨人」")
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray())
        // STREAMINFO（種類 0、34 バイト）→ VORBIS_COMMENT（種類 4、最後の印 0x80）
        out.write(byteArrayOf(0, 0, 0, 34)); out.write(ByteArray(34))
        out.write(byteArrayOf((0x80 or 4).toByte(), (comment.size shr 16).toByte(), (comment.size shr 8).toByte(), comment.size.toByte()))
        out.write(comment)
        val tags = AudioTags.read(file("a.flac", out.toByteArray()))!!
        assertEquals("ətˈæk 0N tάɪtn", tags.title)
        assertEquals("小林未郁 & 澤野弘之", tags.artist)
        assertEquals("TVアニメ「進撃の巨人」", tags.album)
    }

    @Test
    fun OggVorbisのタグ() {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray()); out.write(ByteArray(23))
        out.write(byteArrayOf(3)); out.write("vorbis".toByteArray())
        out.write(vorbisComment("TITLE=Vogel im Käfig", "ARTIST=Cyua"))
        val tags = AudioTags.read(file("a.ogg", out.toByteArray()))!!
        assertEquals("Vogel im Käfig", tags.title)
        assertEquals("Cyua", tags.artist)
        assertNull(tags.album)
    }

    @Test
    fun ID3v2の文字コードの種類ごと() {
        fun frame(id: String, enc: Int, text: ByteArray): ByteArray {
            val body = byteArrayOf(enc.toByte()) + text
            return id.toByteArray() + byteArrayOf(0, 0, 0, body.size.toByte(), 0, 0) + body
        }
        val frames = frame("TIT2", 0, "夜に駆ける".toByteArray(charset("windows-31j"))) + // 古い曲に多い Shift_JIS（種類 0）
            frame("TPE1", 3, "YOASOBI".toByteArray(Charsets.UTF_8)) +
            frame("TALB", 1, "THE BOOK".toByteArray(Charsets.UTF_16))
        val head = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, frames.size.toByte())
        val tags = Id3Tags.read(file("a.mp3", head + frames + ByteArray(16)))!!
        assertEquals("夜に駆ける", tags.title)
        assertEquals("YOASOBI", tags.artist)
        assertEquals("THE BOOK", tags.album)
    }

    @Test
    fun ID3v1は末尾の128バイト() {
        val v1 = ByteArray(128)
        "TAG".toByteArray().copyInto(v1, 0)
        "Hello".toByteArray().copyInto(v1, 3)
        "Artist".toByteArray().copyInto(v1, 33)
        val tags = Id3Tags.read(file("b.mp3", ByteArray(1000) + v1))!!
        assertEquals("Hello", tags.title)
        assertEquals("Artist", tags.artist)
        assertNull(tags.album)
    }

    @Test
    fun 壊れたファイルでも落ちない() {
        assertNull(AudioTags.read(file("c.flac", "fLaC".toByteArray() + byteArrayOf(4, 0x7F, 0x7F, 0x7F))))
        assertNull(AudioTags.read(file("d.ogg", ByteArray(10))))
        assertNull(AudioTags.read(File(tmp.root, "無いファイル.flac").path))
    }
}

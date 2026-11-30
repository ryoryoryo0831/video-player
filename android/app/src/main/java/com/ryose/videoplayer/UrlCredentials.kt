package com.ryose.videoplayer

import java.net.URLDecoder

/**
 * URL に埋め込まれたログイン情報（`scheme://ユーザー:パスワード@ホスト/…`）を取り出し、外した URL を作る。
 * Android の Uri を使わないので、単体テストで確かめられる
 */
object UrlCredentials {
    data class Split(val url: String, val user: String?, val password: String?)

    fun split(url: String): Split {
        val start = url.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: return Split(url, null, null)
        // ホストの部分は、次の「/」「?」「#」まで
        val end = url.indexOfAny(charArrayOf('/', '?', '#'), start).let { if (it < 0) url.length else it }
        val at = url.lastIndexOf('@', end - 1)
        if (at < start) return Split(url, null, null)
        val info = url.substring(start, at)
        // 「udp://@239.0.0.1:1234」の @ は「受け取る側」の印なので、そのまま残す
        if (info.isEmpty()) return Split(url, null, null)
        val colon = info.indexOf(':')
        val user = decode(if (colon >= 0) info.substring(0, colon) else info)
        val password = if (colon >= 0) decode(info.substring(colon + 1)) else null
        val stripped = url.substring(0, start) + url.substring(at + 1)
        return Split(stripped, user.takeIf { it.isNotEmpty() }, password)
    }

    /** %xx を戻す（URLDecoder は「+」を空白にしてしまうので、先に %2B にしておく） */
    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
}

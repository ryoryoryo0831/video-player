package com.ryose.videoplayer

/**
 * ネットワークのフォルダの URL から、「サーバー › 共有 › … › フォルダ」の道順を作る。
 * お気に入りから開いたときも、上の場所の表示に途中の階層を出し、「戻る」で一つ上へ上がれるようにするため。
 * android.net.Uri を使わず文字列だけで扱う（単体テストで動かすため）
 */
object NetPathRules {
    data class Step(val uri: String, val title: String)

    /** フォルダの階層が URL のパスにそのまま出る種類（DLNA などは URL から階層が分からない） */
    private val HIERARCHICAL = setOf("smb", "ftp", "ftps", "sftp", "nfs")

    /**
     * [uri] のフォルダまでの道順。最後は [title] のフォルダ。
     * [base] は登録したサーバー（または見つかったサーバー）。[uri] がその下なら、そこから始める。
     * 階層が分からない URL なら null（呼ぶ側はフォルダ 1 つだけを開く）
     */
    fun chain(uri: String, title: String, base: Step?): List<Step>? {
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = uri.substring(0, schemeEnd).lowercase()
        if (scheme !in HIERARCHICAL || '?' in uri || '#' in uri) return null
        val afterScheme = schemeEnd + 3
        val pathStart = uri.indexOf('/', afterScheme).let { if (it < 0) uri.length else it }
        val authority = uri.substring(afterScheme, pathStart)
        if (authority.isEmpty()) return null

        val trimmedBase = base?.uri?.trimEnd('/')
        val root: Step
        val rest: String
        if (base != null && trimmedBase != null && trimmedBase.length > afterScheme &&
            (uri.trimEnd('/') == trimmedBase || uri.startsWith("$trimmedBase/"))
        ) {
            root = base
            rest = uri.removePrefix(trimmedBase)
        } else {
            root = Step("$scheme://$authority/", hostOf(authority))
            rest = uri.substring(pathStart)
        }
        val segments = rest.split('/').filter { it.isNotEmpty() }
        // お気に入りがサーバーそのものなら、サーバーの 1 段だけ
        if (segments.isEmpty()) return listOf(Step(uri, title))
        val rootUri = root.uri.trimEnd('/')
        val steps = mutableListOf(root)
        // 途中の階層（最後のフォルダはお気に入りの名前で出すので、ここでは足さない）
        for (i in 0 until segments.size - 1) {
            steps += Step(rootUri + "/" + segments.subList(0, i + 1).joinToString("/"), decode(segments[i]))
        }
        steps += Step(uri, title)
        return steps
    }

    /**
     * ファイル（またはフォルダ）の一つ上のフォルダの URL。「smb://nas/動画/a.mkv」→「smb://nas/動画」、「smb://nas/動画」→「smb://nas/」。
     * サーバーそのもの・階層が分からない URL なら null
     */
    fun parentOf(uri: String): String? {
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = uri.substring(0, schemeEnd).lowercase()
        if (scheme !in HIERARCHICAL || '?' in uri || '#' in uri) return null
        val afterScheme = schemeEnd + 3
        val pathStart = uri.indexOf('/', afterScheme).let { if (it < 0) uri.length else it }
        if (pathStart == afterScheme) return null
        val segments = uri.substring(pathStart).split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val root = uri.substring(0, pathStart)
        return if (segments.size == 1) "$root/" else root + "/" + segments.dropLast(1).joinToString("/")
    }

    /** 「user@host:445」→「host」、「[fe80::1]」→「fe80::1」 */
    fun hostOf(authority: String): String {
        val noUser = authority.substringAfterLast('@')
        return if (noUser.startsWith("[")) noUser.substringAfter('[').substringBefore(']')
        else noUser.substringBefore(':')
    }

    /** %E3%81%82 のような書き方を文字に戻す（「+」は空白にしない。壊れた書き方はそのまま残す） */
    fun decode(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.write(hex)
                    i += 3
                    continue
                }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return out.toString("UTF-8")
    }
}

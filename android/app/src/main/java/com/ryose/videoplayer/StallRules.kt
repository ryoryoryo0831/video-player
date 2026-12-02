package com.ryose.videoplayer

/**
 * 画面の処理（メインスレッド）が止まったときに、記録に何を書くかの決まり（AppWatch が使う）
 */
object StallRules {
    /** これより長く止まったら記録する（人が「引っかかった」と感じるくらい） */
    const val THRESHOLD_MS = 700L
    /** 続けて止まったときに、記録を書く間隔（この間に止まった回数はまとめて次の行に書く） */
    const val MIN_INTERVAL_MS = 10_000L
    /** 記録に書く処理の数 */
    const val FRAMES = 3

    private const val OWN_PACKAGE = "com.ryose.videoplayer."

    /**
     * 止まっていたときに動いていた処理を短く書く。このアプリの処理があればそれを優先し（どこを直せばよいかが分かる）、
     * 無ければいちばん上の処理（ライブラリ・Android の中）を書く
     */
    fun describe(frames: List<StackTraceElement>): String {
        val own = frames.filter { it.className.startsWith(OWN_PACKAGE) }
        val pick = (own.ifEmpty { frames }).take(FRAMES)
        if (pick.isEmpty()) return "（処理が分からない）"
        val top = frames.firstOrNull()
        val parts = pick.map { short(it) }
        // いちばん上がこのアプリの外なら、何を待っていたか（ファイル・ネットワーク・ロックなど）も添える
        return if (top != null && own.isNotEmpty() && !top.className.startsWith(OWN_PACKAGE)) {
            parts.joinToString(" ← ") + "（いちばん上：${short(top)}）"
        } else {
            parts.joinToString(" ← ")
        }
    }

    /** 「PlaybackService.seekTo:985」の形にする */
    fun short(e: StackTraceElement): String {
        val cls = e.className.substringAfterLast('.')
        return if (e.lineNumber > 0) "$cls.${e.methodName}:${e.lineNumber}" else "$cls.${e.methodName}"
    }

    /** 記録を書くか（前に書いてから [MIN_INTERVAL_MS] たっていれば書く） */
    fun shouldLog(nowMs: Long, lastLoggedMs: Long?): Boolean =
        lastLoggedMs == null || nowMs - lastLoggedMs >= MIN_INTERVAL_MS
}

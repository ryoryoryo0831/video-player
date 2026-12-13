package com.ryose.videoplayer

import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * NAS の動画の「字幕ファイルを追加」で出す、NAS のフォルダから字幕を選ぶメニュー。
 * 最初から動画のあるフォルダを開く（Android のファイル選択は NAS の場所を知らず、端末のフォルダから始まるため）。
 * フォルダを移るときはメニューを閉じずに中身を差し替える
 *
 * @param options ログイン情報（ServerStore.optionsFor。裏のスレッドで読んでおく）
 * @param base 登録したサーバー（上の場所の表示を、そのサーバーの名前から始める）
 * @param pickFromPhone 「スマホから選ぶ」（今までの Android のファイル選択）
 */
class NetSubtitlePicker(
    private val activity: AppCompatActivity,
    private val service: () -> PlaybackService?,
    private val item: PlaylistItem,
    private val options: List<String>,
    private val base: NetPathRules.Step?,
    private val pickFromPhone: () -> Unit,
    private val showInfo: (text: String, autoHide: Boolean) -> Unit,
) {
    private var sheet: ActionSheet? = null
    private var listJob: Job? = null
    private val videoName = NetSubtitles.nameOf(item.uri)

    fun show(start: Uri) {
        sheet = ActionSheet.show(
            activity, "字幕ファイルを選ぶ", rows(start, null, loading = true), subtitle = place(start),
            onDismiss = { listJob?.cancel() },
        )
        open(start)
    }

    private fun open(folder: Uri) {
        val libVLC = service()?.libVLC ?: return
        listJob?.cancel()
        sheet?.update(rows(folder, null, loading = true), place(folder))
        listJob = activity.lifecycleScope.launch {
            val entries = NetSubtitles.list(libVLC, folder, options)
            sheet?.update(rows(folder, entries, loading = false), place(folder))
        }
    }

    private fun rows(folder: Uri, entries: List<NetSubtitles.Entry>?, loading: Boolean): List<SheetItem> = buildList {
        add(SheetItem(R.drawable.ic_storage, "スマホから選ぶ", "端末の中の字幕ファイル") { pickFromPhone() })
        NetPathRules.parentOf(folder.toString())?.let { parent ->
            add(SheetItem(R.drawable.ic_back, "上のフォルダへ", keepOpen = true) { open(parent.toUri()) })
        }
        when {
            loading -> add(SheetItem(R.drawable.ic_folder_open, "フォルダを読んでいます…", enabled = false) {})
            entries == null -> add(
                SheetItem(R.drawable.ic_folder, "このフォルダを読めませんでした", "NAS につながっているか確かめてください", enabled = false) {}
            )
            else -> {
                val files = entries.filterNot { it.isFolder }
                // この動画と同じ名前の字幕を先頭に（日本語らしいものから。自動で読み込むときと同じ順）
                val order = Subtitles.matchNames(videoName, files.map { it.name })
                val matched = order.toSet()
                files.sortedBy { order.indexOf(it.name).let { i -> if (i < 0) Int.MAX_VALUE else i } }.forEach { e ->
                    add(SheetItem(R.drawable.ic_subtitles, e.name, if (e.name in matched) "この動画の字幕" else null, active = e.name in matched) {
                        load(folder, e, files)
                    })
                }
                if (files.isEmpty()) add(SheetItem(R.drawable.ic_subtitles, "このフォルダに字幕ファイルはありません", enabled = false) {})
                entries.filter { it.isFolder }.forEach { e ->
                    add(SheetItem(R.drawable.ic_folder, e.name, keepOpen = true) { open(e.uri) })
                }
            }
        }
    }

    /** 選んだ字幕を写して読み込む（メニューは閉じる） */
    private fun load(folder: Uri, entry: NetSubtitles.Entry, siblings: List<NetSubtitles.Entry>) {
        showInfo("字幕を読み込んでいます…", false)
        activity.lifecycleScope.launch {
            val file = NetSubtitles.fetch(activity, folder, entry, siblings, options)
            val s = service()
            when {
                file == null || s == null -> showInfo("字幕ファイルを読み込めませんでした（NAS につながっているか確かめてください）", true)
                // 読み込んでいる間に次の動画へ進んだら、別の動画に付けない
                s.currentItem?.key != item.key -> showInfo("動画が変わったので、字幕は読み込みませんでした", true)
                else -> {
                    s.addSubtitle(file)
                    PlaybackLog.add("NAS の字幕を選んで読み込んだ：${entry.name}")
                    showInfo("字幕を読み込みました", true)
                }
            }
        }
    }

    /** 上の場所の表示（「NAS › 動画 › ドラマ」） */
    private fun place(folder: Uri): String {
        val s = folder.toString()
        val title = NetPathRules.decode(s.trimEnd('/').substringAfterLast('/'))
        return NetPathRules.chain(s, title, base)?.joinToString(" › ") { it.title } ?: NetPathRules.decode(s)
    }

    companion object {
        /** [folder] がその下にある登録したサーバー（裏のスレッドで。ServerStore を読むため） */
        fun baseFor(store: ServerStore, folder: Uri): NetPathRules.Step? {
            val s = folder.toString()
            return store.all()
                .filter { it.scheme.equals(folder.scheme, true) && it.host.equals(folder.host, true) }
                .map { NetPathRules.Step(it.uri.toString(), it.name) }
                .filter { s.startsWith(it.uri.trimEnd('/') + "/") || s.trimEnd('/') == it.uri.trimEnd('/') }
                .maxByOrNull { it.uri.length }
        }
    }
}


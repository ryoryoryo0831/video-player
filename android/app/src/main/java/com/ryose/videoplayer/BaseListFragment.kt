package com.ryose.videoplayer

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton

/** 動画・フォルダ・履歴・プレイリストの各タブに共通する一覧画面 */
abstract class BaseListFragment : Fragment(R.layout.fragment_list) {

    protected lateinit var list: RecyclerView
    protected lateinit var emptyView: View
    protected lateinit var emptyIcon: ImageView
    protected lateinit var emptyText: TextView
    protected lateinit var grantButton: Button
    protected lateinit var loading: ProgressBar
    protected lateinit var fab: FloatingActionButton
    protected lateinit var resume: ResumeStore
    protected lateinit var adapter: MediaAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 削除の確認画面を出している間にアプリが終了させられても、戻ってきたら後始末できるように
        pendingDelete = savedInstanceState?.getString(KEY_PENDING_DELETE)?.let {
            runCatching { PlaylistItem.fromJson(org.json.JSONObject(it)) }.getOrNull()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingDelete?.let { outState.putString(KEY_PENDING_DELETE, it.toJson().toString()) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        list = view.findViewById(R.id.list)
        emptyView = view.findViewById(R.id.emptyView)
        emptyIcon = view.findViewById(R.id.emptyIcon)
        emptyText = view.findViewById(R.id.emptyText)
        grantButton = view.findViewById(R.id.grantButton)
        loading = view.findViewById(R.id.loading)
        fab = view.findViewById(R.id.fab)
        resume = ResumeStore(requireContext())
        adapter = MediaAdapter(resume, ::onRowClick, ::onRowLongClick) { row -> row is Row.Media || hasExtraActions(row) }
        setColumns(listColumns())
        list.adapter = adapter
        // 長い一覧（曲・ISO など）を一気に動かすつまみ。動かしている間は頭文字を出す
        FastScrollBar.attach(list) { pos -> FastScrollBar.initialOf(rowName(adapter.rows.getOrNull(pos))) }
        grantButton.setOnClickListener {
            // 「再試行」などに使っているときはその処理、そうでなければ「アクセスを許可」
            val action = emptyAction
            if (action != null) action() else onGrantClick()
        }
    }

    /** 空のときのボタンを「アクセスを許可」以外（「再試行」など）に使っているときの処理 */
    private var emptyAction: (() -> Unit)? = null

    override fun onResume() {
        super.onResume()
        // 再生画面から戻ったとき、視聴位置のバーを更新
        adapter.refreshProgress()
        updateSubtitle()
    }

    /** ツールバーに表示する補足（件数や今いるフォルダなど） */
    protected open fun subtitle(): String? = null

    protected fun updateSubtitle() {
        if (isResumed) (activity as? AppCompatActivity)?.supportActionBar?.subtitle = subtitle()
    }

    // ---------- 画面の中の絞り込み（フォルダ・履歴タブの検索） ----------

    /** 絞り込みの文字（空なら全部出す） */
    private var filterQuery = ""
    /** 絞り込む前の、最後に出した一覧（文字を変えたら、これから絞り込み直す） */
    private var lastShown: (() -> Unit)? = null

    /**
     * いま出している一覧を名前で絞り込む検索を、ツールバーの [R.id.action_filter] に付ける。
     * 動画・音楽タブの検索（ViewModel で全体を探す）と違い、いま画面にある行だけを絞り込む
     */
    protected fun setUpFilter(menu: android.view.Menu, hint: String) {
        val item = menu.findItem(R.id.action_filter) ?: return
        val searchView = item.actionView as androidx.appcompat.widget.SearchView
        searchView.queryHint = hint
        if (filterQuery.isNotEmpty()) {
            item.expandActionView()
            searchView.setQuery(filterQuery, false)
        }
        searchView.setOnQueryTextListener(object : androidx.appcompat.widget.SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?) = true
            override fun onQueryTextChange(q: String?): Boolean {
                val next = q.orEmpty().trim()
                if (next != filterQuery) {
                    filterQuery = next
                    lastShown?.invoke()
                }
                return true
            }
        })
    }

    /** [actionLabel] と [action] を渡すと、空のときにボタン（「再試行」など）を出す */
    protected fun showRows(
        rows: List<Row>,
        emptyMessage: String,
        emptyIconRes: Int = R.drawable.ic_movie,
        actionLabel: String? = null,
        action: (() -> Unit)? = null,
    ) {
        lastShown = { showRows(rows, emptyMessage, emptyIconRes, actionLabel, action) }
        if (filterQuery.isNotEmpty()) {
            val filtered = filterRows(rows, filterQuery)
            showRowsNow(filtered, "「$filterQuery」に一致するものはありません。", R.drawable.ic_search, null, null)
            return
        }
        showRowsNow(rows, emptyMessage, emptyIconRes, actionLabel, action)
    }

    private fun showRowsNow(
        rows: List<Row>,
        emptyMessage: String,
        emptyIconRes: Int,
        actionLabel: String?,
        action: (() -> Unit)?,
    ) {
        loading.visibility = View.GONE
        adapter.favoriteKeys = favoriteKeys()
        adapter.rows = rows
        focusFirstRowOnTv(rows)
        if (rows.isEmpty()) {
            emptyText.text = emptyMessage
            emptyIcon.setImageResource(emptyIconRes)
            if (actionLabel != null && action != null) {
                emptyAction = action
                grantButton.text = actionLabel
                grantButton.visibility = View.VISIBLE
            } else {
                emptyAction = null
                grantButton.visibility = View.GONE
            }
            emptyView.visibility = View.VISIBLE
            list.visibility = View.GONE
        } else {
            emptyView.visibility = View.GONE
            list.visibility = View.VISIBLE
        }
        updateSubtitle()
    }

    /** 「アクセスを許可」が押されたとき（動画・音楽タブは一覧を読む許可、フォルダタブはすべてのファイル） */
    protected open fun onGrantClick() {
        (activity as? MainActivity)?.requestMediaAccess()
    }

    protected open val needPermissionText: Int get() = R.string.need_media_permission

    protected fun showNeedPermission() {
        loading.visibility = View.GONE
        adapter.rows = emptyList()
        emptyText.setText(needPermissionText)
        emptyIcon.setImageResource(R.drawable.ic_folder)
        emptyAction = null
        grantButton.setText(R.string.grant_permission)
        grantButton.visibility = View.VISIBLE
        emptyView.visibility = View.VISIBLE
        list.visibility = View.GONE
        updateSubtitle()
    }

    /**
     * 一覧の列の数。タブレットなど幅の広い画面では、行を 2〜3 列に並べる
     * （幅の広い画面ではタブが左にあるので、その分を引いて考える）
     */
    protected fun listColumns(): Int {
        val w = resources.configuration.screenWidthDp
        val usable = if (w >= 600) w - RAIL_WIDTH_DP else w
        return (usable / 440).coerceIn(1, 3)
    }

    /** 列の数を変える（見出しの行はいつも横いっぱい） */
    protected fun setColumns(span: Int) {
        if (span <= 1) {
            val lm = list.layoutManager
            if (lm !is LinearLayoutManager || lm is androidx.recyclerview.widget.GridLayoutManager) {
                list.layoutManager = LinearLayoutManager(requireContext())
            }
            return
        }
        val lm = list.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        if (lm?.spanCount == span) return
        list.layoutManager = androidx.recyclerview.widget.GridLayoutManager(requireContext(), span).apply {
            spanSizeLookup = object : androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (adapter.rows.getOrNull(position) is Row.Header) span else 1
            }
        }
    }

    protected open fun onRowClick(position: Int) {}

    /**
     * 下（左）のタブを押し直したとき：フォルダやアルバムの中にいたらいちばん上の階層へ戻り、一覧の一番上を見せる
     */
    fun onTabReselected() {
        if (view == null) return
        if (!goToTopLevel()) scrollToTop()
    }

    /** いちばん上の階層へ戻す（戻したら true。一番上を見せるのも各画面で行う）。階層の無い画面は何もしない */
    protected open fun goToTopLevel(): Boolean = false

    /** 一覧の一番上へ。遠いときはいったん近くまで飛んでから滑らかに動かす（何千行もあっても待たされないように） */
    private fun scrollToTop() {
        val lm = list.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
        if (lm == null) {
            list.scrollToPosition(0)
            return
        }
        if (lm.findFirstVisibleItemPosition() > 20) list.scrollToPosition(8)
        list.smoothScrollToPosition(0)
    }

    /** 一覧に並んでいる動画をまとめてプレイリストにして、指定の行から再生する */
    protected fun playMediaAt(position: Int, advance: Boolean = true) {
        val rows = adapter.rows
        val target = rows.getOrNull(position) as? Row.Media ?: return
        val media = rows.filterIsInstance<Row.Media>()
        requireActivity().playItems(media.map { it.item }, media.indexOf(target), advance = advance)
    }

    /** ファイルの名前を変えた・消したあとに一覧を読み込み直す（画面ごとに上書き） */
    protected open fun onFilesChanged() {}

    /** Android の確認画面で削除しようとしているもの */
    private var pendingDelete: PlaylistItem? = null

    private val systemDelete = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val item = pendingDelete
        pendingDelete = null
        if (result.resultCode == android.app.Activity.RESULT_OK && item != null) {
            FileActions.forget(requireContext(), item)
            onFilesChanged()
        }
    }

    /** 長押しメニューに追加する項目（画面ごとに上書き） */
    protected open fun extraActions(row: Row): List<SheetItem> = emptyList()

    /** 行に︙ボタンを出すか（メニューを作るのが重い画面は、軽い判定に上書きする） */
    protected open fun hasExtraActions(row: Row): Boolean = extraActions(row).isNotEmpty()

    private fun onRowLongClick(position: Int) = showRowMenu(position)

    /** 行のメニュー（長押し・︙ボタン・リモコンのメニューボタンと同じもの） */
    protected fun showRowMenu(position: Int) {
        val row = adapter.rows.getOrNull(position) ?: return
        val ctx = requireContext()
        val actions = mutableListOf<SheetItem>()
        if (row is Row.Media) {
            val item = row.item
            actions += SheetItem(R.drawable.ic_play, "再生") { onRowClick(position) }
            val fav = FavoriteMedia.isFavorite(ctx, item)
            actions += SheetItem(
                if (fav) R.drawable.ic_star else R.drawable.ic_star_border,
                if (fav) "お気に入りから外す" else "お気に入りに追加",
                active = fav,
            ) {
                val before = PlaylistStore(ctx).get(FavoriteMedia.PLAYLIST_ID)?.items.orEmpty()
                val added = FavoriteMedia.toggle(ctx, item)
                onFavoritesChanged()
                if (added) {
                    android.widget.Toast.makeText(ctx, "お気に入りに追加しました", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    // 外したときは「元に戻す」で、元の順番のまま戻せる
                    requireActivity().showUndo("お気に入りから外しました") {
                        PlaylistStore(ctx).setItems(FavoriteMedia.PLAYLIST_ID, before)
                        if (view != null) onFavoritesChanged()
                    }
                }
            }
            actions += SheetItem(R.drawable.ic_playlist_add, "プレイリストに追加") { PlaylistDialogs.addToPlaylist(ctx, listOf(item)) }
            // 何かを再生中なら、そのキューに加えられる
            if (PlaybackService.hasQueue) {
                actions += SheetItem(R.drawable.ic_skip_next, "次に再生") { PlaybackService.enqueueFrom(ctx, listOf(item), next = true) }
                actions += SheetItem(R.drawable.ic_queue, "再生キューに追加") { PlaybackService.enqueueFrom(ctx, listOf(item), next = false) }
            }
        }
        actions += extraActions(row)
        if (row is Row.Media && FileActions.isLocal(row.item)) {
            val item = row.item
            actions += SheetItem(R.drawable.ic_share, "共有") { FileActions.share(ctx, item) }
            actions += SheetItem(R.drawable.ic_info, "詳細") { viewLifecycleOwner.lifecycleScope.launch { FileActions.showDetails(ctx, item) } }
            if (FileActions.canRename(ctx, item)) {
                actions += SheetItem(R.drawable.ic_edit, "名前を変更") { FileActions.rename(ctx, item) { onFilesChanged() } }
            }
            if (FileActions.canDelete(ctx, item)) actions += SheetItem(R.drawable.ic_delete, "削除") {
                pendingDelete = item
                FileActions.delete(ctx, item, { systemDelete.launch(it) }) { onFilesChanged() }
            }
        }
        if (actions.isEmpty()) return
        val (title, subtitle) = when (row) {
            is Row.Media -> row.item.title to row.meta.takeIf { it.isNotEmpty() }
            is Row.Folder -> row.name to row.info.takeIf { it.isNotEmpty() }
            is Row.Header -> return
        }
        ActionSheet.show(ctx, title, actions, subtitle)
    }

    private var initialFocusDone = false

    /** テレビのリモコンで、すぐに一覧を選び始められるように、最初の 1 回だけ先頭の行を選んでおく */
    private fun focusFirstRowOnTv(rows: List<Row>) {
        if (initialFocusDone || rows.isEmpty() || !AppSettings.isTv(requireContext())) return
        initialFocusDone = true
        list.post {
            val focused = activity?.currentFocus
            // ほかの所（検索の入力など）を選んでいるときはそのまま
            if (focused == null || focused === list) {
                list.findViewHolderForAdapterPosition(rows.indexOfFirst { it !is Row.Header }.coerceAtLeast(0))
                    ?.itemView?.requestFocus()
            }
        }
    }

    /** お気に入りを変えたあと、一覧の ★ を付け直す */
    protected open fun onFavoritesChanged() {
        adapter.favoriteKeys = favoriteKeys()
        adapter.notifyItemRangeChanged(0, adapter.itemCount)
    }

    private fun favoriteKeys(): Set<String> =
        PlaylistStore(requireContext()).get(FavoriteMedia.PLAYLIST_ID)?.items?.mapTo(HashSet()) { it.key } ?: emptySet()

    private companion object {
        const val KEY_PENDING_DELETE = "pending_delete"
    }
}

/** 幅の広い画面で左に並べるタブ（ナビゲーションレール）の幅（layout-w600dp/activity_main.xml。標準の 80dp） */
const val RAIL_WIDTH_DP = 80

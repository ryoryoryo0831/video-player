package com.ryose.videoplayer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.navigation.NavigationBarView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    /** タブ（縦長の画面では下に並ぶ BottomNavigationView、幅の広い画面では左に並ぶ NavigationRailView） */
    private lateinit var bottomNav: NavigationBarView
    private var currentTab = R.id.tab_videos

    /** 画面の下のミニプレイヤー（プレイリスト画面と共通） */
    private lateinit var miniBar: MiniPlayerBar

    // 許可の結果は各タブの onResume で確認して読み込み直す
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /**
     * 動画・音楽の一覧を読む許可。
     * 1 回断られただけなら、タブの「アクセスを許可」からもう一度聞ける。
     * 二度と聞けない状態（「今後表示しない」・2 回断られた）のときだけ、端末の設定など、ほかの方法を案内する
     */
    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.isEmpty() || result.values.any { it }) return@registerForActivityResult
            // 初めてのお願いを閉じただけでも「もう聞かない」と同じ結果になるので、2回目に断られてから設定へ案内する
            val prefs = getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
            val denials = prefs.getInt(KEY_MEDIA_DENIALS, 0) + 1
            prefs.edit { putInt(KEY_MEDIA_DENIALS, denials) }
            if (denials >= 2 && result.keys.none { shouldShowRequestPermissionRationale(it) }) {
                showAccessChoices()
            }
        }

    /** 通知の許可（再生中の通知・ロック画面の操作用）。結果に関係なく、聞くのは一度だけ */
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val openDocuments =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) return@registerForActivityResult
            // 名前やファイルの場所を調べるのは時間がかかることがあるので、画面の処理とは別のところで行う
            lifecycleScope.launch {
                val items = withContext(Dispatchers.IO) {
                    uris.map {
                        try {
                            contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (_: SecurityException) {
                        }
                        PlaylistItem(it, queryDisplayName(it) ?: it.lastPathSegment ?: "メディア", resolvePath(it))
                    }
                }
                playItems(items, 0)
            }
        }

    // テレビでは文字を大きくする（離れて見るので）
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.tvScaled(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 起動中の画面（スプラッシュ画面）。テーマを元に戻すので super.onCreate より前に呼ぶ
        installSplashScreen()
        enableEdgeToEdgeWithoutScrim()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))

        // Android 15 以降の全画面表示に合わせて、ステータスバー等の分だけ余白をとる
        // （下のナビゲーションバーの分は BottomNavigationView が自分で余白をとる）
        // 横向きのときのカメラの切り欠き（ディスプレイカットアウト）にも重ならないように
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            insets
        }
        // 幅の広い画面（タブが左）では、一覧とミニプレイヤーの下にナビゲーションバーの分の余白をとる
        findViewById<View?>(R.id.contentColumn)?.let { column ->
            ViewCompat.setOnApplyWindowInsetsListener(column) { v, insets ->
                v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
                insets
            }
        }

        bottomNav = findViewById(R.id.bottomNav)
        currentTab = savedInstanceState?.getInt(KEY_TAB, R.id.tab_videos) ?: R.id.tab_videos
        bottomNav.selectedItemId = currentTab
        bottomNav.setOnItemSelectedListener {
            showTab(it.itemId)
            true
        }
        // 今のタブを押し直したら、そのタブのいちばん上（フォルダの中ならトップ）へ戻る
        bottomNav.setOnItemReselectedListener {
            (supportFragmentManager.findFragmentByTag("tab_${it.itemId}") as? BaseListFragment)?.onTabReselected()
        }
        showTab(currentTab)

        miniBar = MiniPlayerBar(this)
        // 新しい版が GitHub にあれば知らせる（12 時間に 1 回まで。画面を作り直したときは確かめない）
        if (savedInstanceState == null) AppUpdater.checkOnStart(this)
    }

    override fun onStart() {
        super.onStart()
        miniBar.onStart()
        // 更新のダウンロード中に画面を回した・ほかの画面から戻ったときは、進み具合の表示を引き継ぐ
        AppUpdater.attach(this)
        // 保存していたデータが読めなかったら知らせる（黙って空にすると「消えた」ように見えるので）
        DataProblems.showIfAny(this)
    }

    override fun onStop() {
        super.onStop()
        miniBar.onStop()
    }

    override fun onResume() {
        super.onResume()
        maybeAskNotificationPermission()
    }

    /**
     * Android 13 以降は、再生中の通知を出すのに許可が要る。
     * 起動してすぐに許可の画面を重ねないよう、動画・音楽を読む許可の流れが済んでから（何か読める状態になってから）一度だけ聞く
     */
    private fun maybeAskNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || AppSettings.notificationPermissionAsked(this)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            AppSettings.setNotificationPermissionAsked(this)
            return
        }
        if (!(hasMediaAccess(audio = false) || hasMediaAccess(audio = true))) return
        AppSettings.setNotificationPermissionAsked(this)
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** 「元に戻す」のお知らせを出す位置（ミニプレイヤーか下のタブの上。タブが左にある画面ではミニプレイヤーの上だけ） */
    fun snackbarAnchor(): View? = when {
        miniBar.view.isVisible -> miniBar.view
        bottomNav is com.google.android.material.bottomnavigation.BottomNavigationView && bottomNav.isVisible -> bottomNav
        else -> null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    /** タブを切り替える。見えていないタブは一時停止状態にして、メニューや「戻る」が混ざらないようにする */
    private fun showTab(id: Int) {
        currentTab = id
        val fm = supportFragmentManager
        val tag = "tab_$id"
        val tx = fm.beginTransaction().setReorderingAllowed(true)
        var target = fm.findFragmentByTag(tag)
        fm.fragments.filter { it != target }.forEach {
            tx.hide(it)
            tx.setMaxLifecycle(it, Lifecycle.State.STARTED)
        }
        if (target == null) {
            target = newTab(id)
            tx.add(R.id.container, target, tag)
        } else {
            tx.show(target)
        }
        tx.setMaxLifecycle(target, Lifecycle.State.RESUMED)
        tx.commit()
        supportActionBar?.subtitle = null
    }

    private fun newTab(id: Int): Fragment = when (id) {
        R.id.tab_music -> MusicFragment()
        R.id.tab_folders -> FoldersFragment()
        R.id.tab_history -> HistoryFragment()
        R.id.tab_playlists -> PlaylistsFragment()
        else -> VideosFragment()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_open) {
            openDocuments.launch(arrayOf("video/*", "audio/*"))
            return true
        }
        if (item.itemId == R.id.action_settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return true
        }
        if (item.itemId == R.id.action_open_url) {
            NetworkDialogs.openUrl(this)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** 動画・音楽タブの「アクセスを許可」 */
    fun requestMediaAccess() {
        mediaPermissionLauncher.launch(mediaPermissions())
    }

    private fun showAccessChoices() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("アクセスが許可されていません")
            .setMessage("端末の設定でこのアプリの「権限」から「音楽とオーディオ」「写真と動画」を許可するか、「すべてのファイルへのアクセス」を許可してください。")
            .setPositiveButton("アプリの設定を開く") { _, _ ->
                runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                }
            }
            .setNeutralButton("すべてのファイル") { _, _ -> requestStorageAccess() }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            // 機種（Android TV など）によっては設定画面が無いので、順に試す
            val intents = listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
            )
            val opened = intents.any { runCatching { startActivity(it) }.isSuccess }
            if (!opened) {
                android.widget.Toast.makeText(this, "この端末では設定画面を開けませんでした", android.widget.Toast.LENGTH_LONG).show()
            }
        } else {
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private companion object {
        const val KEY_TAB = "tab"
        const val PERMISSION_PREFS = "permissions"
        /** 動画・音楽へのアクセスを断られた回数 */
        const val KEY_MEDIA_DENIALS = "media_denials"
    }
}

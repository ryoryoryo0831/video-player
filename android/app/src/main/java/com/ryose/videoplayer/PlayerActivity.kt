package com.ryose.videoplayer

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/** 動画の再生画面。再生そのものは PlaybackService が担当し、この画面は表示と操作を受け持つ */
class PlayerActivity : AppCompatActivity() {

    /** ホームボタンなどで動画の画面を離れたときの動作 */
    private enum class LeaveAction(val label: String) {
        POPUP("自由な小窓で再生（大きさ・場所を自由に変えられる）"),
        PIP("小窓で再生（ピクチャーインピクチャー）"),
        AUDIO("音声だけ再生"),
        PAUSE("一時停止"),
    }

    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var touchLayer: View
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var centerControls: View
    private lateinit var titleView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timeCurrent: TextView
    private lateinit var timeDuration: TextView
    private lateinit var playButton: ImageButton
    private lateinit var nextButton: ImageButton
    private lateinit var speedButton: TextView
    private lateinit var repeatButton: ImageButton
    private lateinit var unlockButton: ImageButton
    private lateinit var abBar: AbRepeatBar
    /** 再生位置などの表示に使う、再生サービスの「今再生しているもの」 */
    private lateinit var nowPlaying: NowPlayingViewModel
    /** DVD のメニュー用の十字キー（DvdPad.kt） */
    private lateinit var dvdPad: DvdPad
    /** タップ・スワイプ・ダブルタップ・長押し・ピンチ（PlayerGestures.kt） */
    private lateinit var gestures: PlayerGestures
    /** 字幕・音声・映像トラックのメニュー（TrackMenus.kt） */
    private lateinit var trackMenus: TrackMenus
    private lateinit var castButton: ImageButton
    private lateinit var castInfo: TextView
    private lateinit var gestureInfo: TextView
    private lateinit var restartButton: TextView
    private lateinit var seekPreview: View
    private lateinit var seekPreviewImage: ImageView
    private lateinit var seekPreviewTime: TextView
    private lateinit var loadingView: View
    private lateinit var errorPanel: View
    private lateinit var errorMessage: TextView
    private lateinit var audioManager: AudioManager
    private val a11y: AccessibilityManager? by lazy { getSystemService(AccessibilityManager::class.java) }

    private val handler = Handler(Looper.getMainLooper())
    private val hasPip by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }

    private var svc: PlaybackService? = null
    /**
     * 一覧などから開かれたときの Intent。サービスにつながったら、再生するリストにして再生を始める
     * （リストにするときに ContentProvider へ問い合わせることがあるので、裏のスレッドで行う）
     */
    private var loadIntent: Intent? = null
    /** アプリが裏で終了させられたあとに画面が復元された場合、開き直すための Intent */
    private var restoreIntent: Intent? = null
    /** サービスにつながったときの準備（裏での読み込み）の番号。待っている間に次の準備が始まったら、古いほうは使わない */
    private var readyGeneration = 0
    /** この画面が映像の表示先になっているか */
    private var viewsAttached = false
    /** いま映像を出しているか（VLC の Vout イベントで知らされる数） */
    private var voutCount = 0

    /**
     * 映像の出し先（SurfaceView）の準備ができたとき、少し（0.25 秒）待っても映像が出ていなければ出し直す。
     * 出し先の準備ができる前に映像を頼むと、VLC は「出し先が無い」として映像を出すのをあきらめ、
     * あとで出し先ができてもやり直さない（libVLC の android/display.c と MediaPlayer の作り）。
     * 自由な小窓から全画面に戻ったときは画面を新しく作るので、これが起きて映像が出なかった
     */
    private val surfacesCallback = object : org.videolan.libvlc.interfaces.IVLCVout.Callback {
        override fun onSurfacesCreated(vlcVout: org.videolan.libvlc.interfaces.IVLCVout) {
            handler.removeCallbacks(ensureVideoTask)
            handler.postDelayed(ensureVideoTask, 250)
        }

        override fun onSurfacesDestroyed(vlcVout: org.videolan.libvlc.interfaces.IVLCVout) {
            handler.removeCallbacks(ensureVideoTask)
        }
    }

    private fun stopWatchingSurfaces(s: PlaybackService) {
        handler.removeCallbacks(ensureVideoTask)
        s.removeVideoCallback(surfacesCallback)
    }

    private val ensureVideoTask = Runnable {
        val s = svc ?: return@Runnable
        if (!viewsAttached || voutCount > 0 || s.isPreparing || s.renderer != null || s.currentItem?.isAudio != false) return@Runnable
        s.setVideoEnabled(false)
        s.restoreVideo()
    }
    /** 一覧などで選ばれた動画のリストを、裏で用意している途中か */
    private var loadPending = false
    /** 今の曲が音楽・再生するものが無かったので、映像の表示先にならずに閉じた（音楽は止めない） */
    private var closedWithoutVideo = false

    private var lengthMs = 0L
    private var videoW = 0
    private var videoH = 0
    private var scaleIndex = 0

    // 画面の状態
    private var controlsVisible = true
    private var locked = false
    private var userSeeking = false
    private var inPip = false
    /** 回転ボタンで固定した向き（null なら設定どおり） */
    private var manualOrientation: Int? = null

    private val scales = listOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT to "画面に合わせる",
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN to "画面いっぱい（端をカット）",
        MediaPlayer.ScaleType.SURFACE_FILL to "引き伸ばし",
        MediaPlayer.ScaleType.SURFACE_16_9 to "16:9",
        MediaPlayer.ScaleType.SURFACE_4_3 to "4:3",
        MediaPlayer.ScaleType.SURFACE_ORIGINAL to "元のサイズ",
    )

    private val hideInfo = Runnable { gestureInfo.visibility = View.GONE }
    private val hideControlsTask = Runnable { hideControls() }
    private val hideUnlockTask = Runnable { unlockButton.visibility = View.GONE }
    private val hideRestartTask = Runnable { restartButton.visibility = View.GONE }
    /** 読み込み中の表示（ローカルのファイルではすぐ終わるので、少し待ってから出す） */
    private var loadingScheduled = false
    private val showLoadingTask = Runnable {
        loadingScheduled = false
        loadingView.visibility = View.VISIBLE
    }
    private val isTv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }

    /** シークバーを動かしている間、映像も追いかけて動かす（間引いて移動） */
    private var lastPreviewSeek = 0L

    /** シークバーを動かしている間に出す、その位置の画像 */
    private lateinit var thumbs: SeekThumbnails
    /** 画像を出したい位置（-1 なら出さない）。画像づくりが追いつかないときは最新の位置だけ作る */
    private val previewTarget = MutableStateFlow(-1L)
    /** 画像で見せている（このときは映像は動かさず、指を離したときに移動する） */
    private var previewImages = false

    private val pickSubtitle =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { addSubtitleFromUri(it) } }

    /**
     * この画面から設定・字幕ファイルの選択などを開いたところ（[onResume] で戻す）。
     * 自分で別の画面を開いたときも Android は [onUserLeaveHint] を呼ぶので、そのときは小窓にしない
     * （1.0.160 までは、再生中に︙→設定で動画が勝手に自由な小窓になり、戻るとホーム画面に出ていた）
     */
    private var openingInnerScreen = false

    /** この画面から別の画面を開く（小窓に切り替えないように印を付けてから） */
    private fun openInnerScreen(open: () -> Unit) {
        openingInnerScreen = true
        open()
    }

    private val listener = object : PlaybackService.Listener {
        override fun onPlayerEvent(e: MediaPlayer.Event) = handleEvent(e)
        // 選ばれた動画を読み込んでいる間は、前に再生していたもの（音楽など）の切り替わり・終了で閉じない
        override fun onItemChanged() { if (!loadPending) updateItem() }
        // 再生サービスが MediaPlayer を取り替えた：映像の出し先を新しいものにつなぎ直す
        override fun onPlayerReplaced() {
            val s = svc ?: return
            if (!viewsAttached) return
            voutCount = 0
            s.attachVideo(videoLayout, surfacesCallback)
            // 出し先は動画を渡す前から用意できているので、映像の出し直し（ensureVideoTask）は要らない。
            // 走らせると、開いている途中の動画を 0 秒へ動かして、続きから再生の位置が失われることがある
            handler.removeCallbacks(ensureVideoTask)
        }
        override fun onModesChanged() = updateModes()
        override fun onPlaybackStopped() { if (!loadPending) finish() }
        override fun onRenderersChanged() = updateModes()
        override fun onPlaybackError(error: PlaybackService.PlaybackError): Boolean {
            // 小窓（PiP）では操作できないので、いままでどおり終了してもらう
            if (isFinishing || isDestroyed || inPip || svc?.currentItem?.isAudio == true) return false
            showError(error)
            return true
        }
    }

    private val dialogHandler by lazy { VlcDialogHandler(this) { svc?.currentItem?.uri } }

    private val connection = PlaybackConnection(this, autoCreate = true, onConnected = ::onServiceReady, onDisconnected = { svc = null })

    /** 画面を離れたときの動作（設定画面・その他メニューで切り替え。初期設定は自由な小窓で再生） */
    private var leaveAction: LeaveAction
        get() = runCatching { LeaveAction.valueOf(AppSettings.leaveAction(this)) }.getOrNull()
            ?.takeIf { it != LeaveAction.PIP || hasPip } ?: LeaveAction.POPUP
        set(v) = AppSettings.setLeaveAction(this, v.name)

    private val canPopup get() = Settings.canDrawOverlays(this)

    /**
     * OS の小窓（ピクチャーインピクチャー）を使うか。
     * 自由な小窓の設定でも、まだ許可が無いときは OS の小窓で代わりに再生する
     */
    private fun usesSystemPip() = hasPip &&
        (leaveAction == LeaveAction.PIP || (leaveAction == LeaveAction.POPUP && !canPopup))

    /** 自由な小窓に再生を引き渡して、この画面を閉じるところ */
    private var handedToPopup = false

    // 設定（画面を開くたびに読み直す）
    /** 何秒か戻す・進むときの長さ（設定の「スキップする秒数」。リモコンの早送り・巻き戻し、OS の小窓のボタン） */
    private var doubleTapMs = 10_000L

    private fun readSettings() {
        doubleTapMs = AppSettings.doubleTapMs(this)
        gestures.readSettings()
    }

    // ---------- ライフサイクル ----------

    // テレビでは文字を大きくする（離れて見るので）
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.tvScaled(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        volumeControlStream = AudioManager.STREAM_MUSIC

        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        run {
            // 操作パネルと一緒に出すシステムのバーは、映像の上に透明で重ねる
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = "#66000000".toColorInt()
        }
        updateSystemBars()

        videoLayout = findViewById(R.id.videoLayout)
        touchLayer = findViewById(R.id.touchLayer)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        centerControls = findViewById(R.id.centerControls)
        titleView = findViewById(R.id.titleView)
        seekBar = findViewById(R.id.seekBar)
        dvdPad = DvdPad(findViewById(R.id.dvdPad), handler, { svc }, { inPip || locked })
        trackMenus = TrackMenus(this, { svc }, { pickSubtitleFile() }, { showInfo(it) })
        abBar = AbRepeatBar(
            findViewById(R.id.abPanel),
            findViewById<AbRangeView>(R.id.abRange).also { it.seekBar = seekBar },
            onMessage = { showInfo(it) },
            onUsed = { scheduleHide() },
        )
        timeCurrent = findViewById(R.id.timeCurrent)
        timeDuration = findViewById(R.id.timeDuration)
        nowPlaying = ViewModelProvider(this)[NowPlayingViewModel::class.java]
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                nowPlaying.state.collect(::renderProgress)
            }
        }
        playButton = findViewById(R.id.playButton)
        nextButton = findViewById(R.id.nextButton)
        speedButton = findViewById(R.id.speedButton)
        repeatButton = findViewById(R.id.repeatButton)
        unlockButton = findViewById(R.id.unlockButton)
        castButton = findViewById(R.id.castButton)
        castInfo = findViewById(R.id.castInfo)
        gestureInfo = findViewById(R.id.gestureInfo)
        restartButton = findViewById(R.id.restartButton)
        seekPreview = findViewById(R.id.seekPreview)
        seekPreviewImage = findViewById(R.id.seekPreviewImage)
        seekPreviewTime = findViewById(R.id.seekPreviewTime)
        loadingView = findViewById(R.id.loadingIndicator)
        errorPanel = findViewById(R.id.errorPanel)
        errorMessage = findViewById(R.id.errorMessage)
        findViewById<View>(R.id.errorRetry).setOnClickListener {
            hideError()
            svc?.retry()
        }
        // 閉じると onStop で再生も終わる
        findViewById<View>(R.id.errorClose).setOnClickListener { finish() }
        // 送るアプリを選ぶ画面に移っても、小窓にならないように
        findViewById<View>(R.id.errorShareLog).setOnClickListener { openInnerScreen { PlaybackLogScreen.share(this) } }
        thumbs = SeekThumbnails(applicationContext)
        collectSeekPreviews()
        restartButton.setOnClickListener {
            svc?.seekTo(0)
            restartButton.visibility = View.GONE
            showInfo(getString(R.string.player_restart))
        }
        audioManager = getSystemService(AudioManager::class.java)

        onBackPressedDispatcher.addCallback(this) {
            when {
                locked -> showUnlockBriefly()
                // テレビのリモコンでは、まず操作パネルを隠す
                isTv && controlsVisible -> hideControls()
                else -> finish()
            }
        }

        setupControls()
        gestures = PlayerGestures(this, touchLayer, videoLayout, gestureHost)
        gestures.attach()
        setupInsets()
        updateTouchLayerDescription()
        if (savedInstanceState == null) takeLoadFrom(intent) else restoreIntent = intent
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeLoadFrom(intent)
        // 別の動画が選ばれた場合、表示中ならすぐ切り替える（裏にいた場合は onStart でつながってから）
        val s = svc
        if (s != null && loadIntent != null) onServiceReady(s)
    }

    /** 一覧などから開かれた場合は、再生する Intent を受け取っておく（通知から開かれた場合は何もしない） */
    private fun takeLoadFrom(intent: Intent) {
        if (intent.safeBooleanExtra(PlaybackService.EXTRA_FROM_SESSION)) return
        loadIntent = intent
        manualOrientation = null
    }

    override fun onStart() {
        super.onStart()
        // 小窓（PiP）のまま画面が消えて戻ってきた場合は、つながったままなので表示し直すだけ
        val s = svc
        if (s != null) onServiceReady(s) else connection.bind()
    }

    private fun onServiceReady(s: PlaybackService) {
        svc = s
        abBar.svc = s
        abBar.refresh()
        s.addListener(listener)
        // ネットワーク再生でログインや証明書の確認を求められたときにダイアログを出す
        s.setDialogCallbacks(dialogHandler)
        // 再生サービスが一度終了していたら（アプリが OS に終了させられたあとに、アプリの一覧から戻ったときなど）、
        // 覚えておいた前回の続き（どの動画のどこまで）から再生し直す。前回の続きが無いときだけ、最初に開いたときの指示で開き直す
        // （以前は最初に開いたときの指示を使っていたので、次の話に進んでいても最初の話を最初から再生していた）
        var fallback: Intent? = null
        restoreIntent?.let { ri ->
            restoreIntent = null
            if (s.currentItem == null && loadIntent == null && !ri.safeBooleanExtra(PlaybackService.EXTRA_FROM_SESSION)) {
                fallback = ri
            }
        }
        val li = loadIntent
        val gen = ++readyGeneration
        loadPending = li != null
        if (li == null && s.currentItem != null) {
            setUpPlayer(s, null, null)
            return
        }
        // 再生するリストづくり（ContentProvider への問い合わせ）や前回の続きの読み込みは裏で行う
        scheduleLoading()
        lifecycleScope.launch {
            var load = li?.let { playlistFromIntentAsync(it) }
            val saved = if (load == null && s.currentItem == null) {
                withContext(Dispatchers.IO) { LastSession.load(applicationContext) }
            } else null
            val fb = fallback
            if (load == null && fb != null && saved?.restorable(videoOnly = true) != true) load = playlistFromIntentAsync(fb)
            // 待っている間に画面を離れた・別の動画が選ばれた
            if (gen != readyGeneration || svc !== s) return@launch
            if (loadIntent === li) loadIntent = null
            loadPending = false
            setUpPlayer(s, load, saved)
        }
    }

    /**
     * 映像の表示先になって再生を始める（[load] は一覧などから渡されたリスト、
     * [saved] は再生サービスが止められていたときに読み込み直す前回の続き）
     */
    private fun setUpPlayer(s: PlaybackService, load: Triple<List<PlaylistItem>, Int, Boolean>?, saved: LastSession.Saved?) {
        // 今の曲が音楽・再生するものが無いときは、映像の表示先にならずに閉じる（音楽はそのまま続ける）
        if (load == null) {
            val restorable = s.currentItem == null && saved?.restorable(videoOnly = true) == true
            val cur = s.currentItem ?: saved?.current?.takeIf { restorable }
            if (cur == null || cur.isAudio) {
                closedWithoutVideo = true
                hideLoading()
                finish()
                return
            }
        }
        // 自由な小窓で再生していたら、この画面に戻す
        s.closePopup()
        if (load != null) s.ensureEngineUpToDate()
        // 「︙ → 設定」で字幕の見た目などを変えて戻ってきたら、今の動画にもすぐ反映する
        val engineRebuilt = load == null && s.currentItem?.isAudio == false && s.recreateEngineKeepingItem()
        if (!viewsAttached) {
            voutCount = 0
            s.attachVideo(videoLayout, surfacesCallback)
            viewsAttached = true
        }
        s.videoUiAttached = true
        // 裏に回っている間に再生サービスが OS に止められていたら、前回の動画を一時停止のまま用意し直す
        if (load == null && s.currentItem == null) s.restoreLastSession(play = false, videoOnly = true, saved = saved)
        when {
            load != null -> startPendingLoad(s, load)
            s.currentItem == null || s.currentItem?.isAudio == true -> {
                closedWithoutVideo = true
                finish()
                return
            }
            engineRebuilt -> s.replayAfterEngineChange()
            // 裏に回っていた動画に戻ってきたとき（読み込んだままなので、字幕などの選択はそのまま）
            else -> s.restoreVideo()
        }
        refreshAll()
        askOverlayPermissionOnce()
    }

    private fun startPendingLoad(s: PlaybackService, load: Triple<List<PlaylistItem>, Int, Boolean>) {
        val (items, index, shuffle) = load
        // 一覧から渡されたリストなら、終わったら次へ進むかどうかも一覧の指定に従う
        s.load(items, index, shuffle, advance = items !== Playlist.items || Playlist.autoAdvance)
        val start = if (AppSettings.resume(this)) ResumeStore(this).get(items[index].key) else 0L
        if (start > 0) {
            showInfo("続きから再生  ${formatTime(start)}")
            // 最初から見たいときのために、少しの間だけボタンを出す
            restartButton.visibility = View.VISIBLE
            handler.removeCallbacks(hideRestartTask)
            handler.postDelayed(hideRestartTask, 8000)
        }
    }

    override fun onResume() {
        super.onResume()
        openingInnerScreen = false
        readSettings()
        // 設定画面で向きの設定が変わっていたら反映する
        applyOrientation()
        // 許可を出して戻ってきたときなど：OS の小窓に自動で入るかどうかを今の状態に合わせる
        updatePipParams()
        svc?.let { it.setDialogCallbacks(dialogHandler) }
    }

    override fun onPause() {
        super.onPause()
        gestures.endLongPressSpeed()
        // 別の画面が前に出たら、そちらがダイアログを担当する
        svc?.let { it.setDialogCallbacks(null) }
    }

    override fun onStop() {
        super.onStop()
        dvdPad.stop()
        // 自由な小窓に引き渡した：再生はそのまま続ける
        if (handedToPopup) {
            disconnect()
            return
        }
        val s = svc
        if (s != null) {
            when {
                // 今の曲が音楽だったので開かずに閉じた・まだ再生の準備ができていない：再生には触らない
                closedWithoutVideo || !viewsAttached -> {}
                // キャスト中はテレビで再生を続ける（戻るボタンで閉じても止めない）
                s.renderer != null -> {}
                // 戻るボタンで閉じた
                isFinishing -> s.stopPlayback()
                // 小窓（PiP）のまま画面が消えた：音声だけ続ける（小窓を閉じた場合は onPictureInPictureModeChanged で終了する）
                inPip -> if (s.isPlaying) s.setVideoEnabled(false) else s.park()
                // 設定が「音声だけ再生」なら映像を止めて音声だけ続ける
                leaveAction == LeaveAction.AUDIO && s.isPlaying -> s.setVideoEnabled(false)
                // 普段は一時停止して映像だけ止めておき、戻ってきたら続きから
                else -> s.park()
            }
            if (viewsAttached) {
                s.videoUiAttached = false
                stopWatchingSurfaces(s)
                s.detachVideo()
                viewsAttached = false
            }
            // 小窓のときは、閉じられたことを受け取れるようにつないだままにしておく
            if (inPip && !isFinishing) return
            s.removeListener(listener)
        }
        disconnect()
    }

    private fun disconnect() {
        svc?.removeListener(listener)
        connection.unbind()
        svc = null
        abBar.svc = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (pipReceiverRegistered) runCatching { unregisterReceiver(pipReceiver) }
        thumbs.release()
        disconnect()
        // 明るさを変えてすぐ閉じたときも覚える（まだなら。覚え済みなら同じ値を書くだけ）
        saveBrightness.run()
        handler.removeCallbacksAndMessages(null)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateSystemBars()
    }

    // ---------- 表示の更新 ----------

    private fun handleEvent(e: MediaPlayer.Event) {
        when (e.type) {
            // 開いている・読み込んでいる間はくるくるを出す
            MediaPlayer.Event.Opening -> {
                hideError()
                scheduleLoading()
            }
            MediaPlayer.Event.Buffering -> if (e.buffering < 100f) scheduleLoading() else hideLoading()
            MediaPlayer.Event.Playing -> {
                hideLoading()
                hideError()
                setPlayIcon(true)
                videoLayout.keepScreenOn = true
                scheduleHide()
                updatePipParams()
            }
            MediaPlayer.Event.Paused -> {
                hideLoading()
                setPlayIcon(false)
                videoLayout.keepScreenOn = false
                showControls(autoHide = false)
                updatePipParams()
            }
            MediaPlayer.Event.Stopped -> {
                hideLoading()
                setPlayIcon(false)
                videoLayout.keepScreenOn = false
            }
            // 次へ進む・エラーを表示するのはサービスからの知らせで行う
            MediaPlayer.Event.EncounteredError, MediaPlayer.Event.EndReached -> hideLoading()
            // 再生位置・長さの表示は、再生サービスの「今再生しているもの」から（renderProgress）
            MediaPlayer.Event.Vout -> {
                voutCount = e.voutCount
                if (voutCount > 0) handler.removeCallbacks(ensureVideoTask)
                hideLoading()
                if (e.voutCount > 0) onVideoReady()
            }
        }
    }

    /** 再生・一時停止ボタンの絵と、読み上げの名前を合わせる */
    private fun setPlayIcon(playing: Boolean) {
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = getString(if (playing) R.string.player_pause else R.string.player_play)
    }

    // ---------- 読み込み中・再生エラーの表示 ----------

    private fun scheduleLoading() {
        if (loadingScheduled || loadingView.isVisible || inPip || errorPanel.isVisible) return
        loadingScheduled = true
        handler.postDelayed(showLoadingTask, LOADING_DELAY_MS)
    }

    private fun hideLoading() {
        handler.removeCallbacks(showLoadingTask)
        loadingScheduled = false
        loadingView.visibility = View.GONE
    }

    /** 再生できなかった理由と「再試行」「閉じる」を出す */
    private fun showError(error: PlaybackService.PlaybackError) {
        hideLoading()
        hideControls()
        setPlayIcon(false)
        videoLayout.keepScreenOn = false
        errorMessage.text = if (error.title.isNotEmpty()) "${error.title}\n\n${error.reason}" else error.reason
        errorPanel.visibility = View.VISIBLE
        // リモコン（Android TV）でもすぐ選べるように
        findViewById<View>(R.id.errorRetry).requestFocus()
    }

    private fun hideError() {
        errorPanel.visibility = View.GONE
    }

    private fun refreshAll() {
        val s = svc ?: return
        // 見ていない間に変わったものがあっても、今の状態から出し直す（再生位置の表示も合わせる）
        s.refreshNowPlaying()
        updateItem()
        val t = s.position
        seekBar.progress = t.toInt()
        timeCurrent.text = formatTime(t)
        setPlayIcon(s.isPlaying)
        videoLayout.keepScreenOn = s.isPlaying
        if (s.videoTracksCount > 0) onVideoReady()
        // 再生できなかったまま戻ってきたときは、理由をもう一度出す
        val error = s.lastError
        if (error != null) showError(error) else hideError()
        if (s.isPreparing) scheduleLoading() else hideLoading()
    }

    /** 表示中の動画（曲の情報が後から届いたときに、シークバーを 0 に戻さないように区別する） */
    private var shownItemKey: String? = null

    private fun updateItem() {
        val s = svc ?: return
        // DVD（ISO）のときだけ、メニューを表示しているかを見張って十字キーを出す
        dvdPad.onItemChanged(s.currentItem?.isDiscImage == true)
        // 曲・動画が変わると A-B リピートは解除される（前に使っていたファイルなら、覚えていた区間が戻る）
        abBar.refresh()
        s.takeAbRestoredMessage()?.let { showInfo(it) }
        titleView.text = s.displayTitle()
        val key = s.currentItem?.key
        if (key != shownItemKey) {
            shownItemKey = key
            // その動画で変えた明るさに戻す（覚えていなければ端末の明るさ）
            if (key != null) applyBrightness(perVideo.brightness(key) ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            lengthMs = 0
            seekBar.progress = 0
            timeDuration.text = formatTime(0)
        }
        if (s.lastError == null) hideError()
        // 次の曲・動画を開く準備中
        if (s.isPreparing) scheduleLoading()
        setLength(s.lengthMs)
        updateModes()
    }

    private fun updateModes() {
        val s = svc ?: return
        // 次が無いときは押せないようにする（薄くするだけでなく、読み上げでも「無効」と伝わるように）
        nextButton.isEnabled = s.hasNext()
        nextButton.alpha = if (s.hasNext()) 1f else 0.4f
        speedButton.text = formatRate(s.rate)
        speedButton.contentDescription = getString(R.string.player_speed_desc, formatRate(s.rate).removeSuffix("x"))
        repeatButton.setImageResource(if (s.repeat == PlaybackService.Repeat.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        repeatButton.alpha = if (s.repeat == PlaybackService.Repeat.OFF) 0.5f else 1f
        repeatButton.setColorFilter(
            if (s.repeat == PlaybackService.Repeat.OFF) Color.WHITE else ContextCompat.getColor(this, R.color.accent)
        )
        ViewCompat.setStateDescription(
            repeatButton,
            getString(
                when (s.repeat) {
                    PlaybackService.Repeat.OFF -> R.string.player_state_off
                    PlaybackService.Repeat.ALL -> R.string.player_repeat_all
                    PlaybackService.Repeat.ONE -> R.string.player_repeat_one_video
                }
            ),
        )
        abBar.refresh()
        val cast = s.renderer
        castButton.setImageResource(if (cast != null) R.drawable.ic_cast_connected else R.drawable.ic_cast)
        castInfo.isVisible = cast != null
        castInfo.text = cast?.let { "${it.displayName ?: it.name} で再生中" }
        updatePipParams()
    }

    /**
     * 再生位置と長さを表示する（再生サービスの「今再生しているもの」が変わるたびに）。
     * 一時停止で操作パネルを出す・映像が出たなど、一度だけ起きることは handleEvent で受け取る
     */
    private fun renderProgress(np: PlaybackService.NowPlaying?) {
        // 開かれた動画の読み込みが済むまでは、前に再生していたものの位置を出さない
        if (np == null || svc == null || loadPending) return
        setLength(np.lengthMs)
        if (!userSeeking) {
            seekBar.progress = np.positionMs.toInt()
            // 秒が変わったときだけ書き換える（同じ文字でも書き換えると、毎回画面の並べ直しが起きる）
            timeCurrent.setTextIfChanged(formatTime(np.positionMs))
        }
    }

    private fun setLength(ms: Long) {
        if (ms <= 0 || ms == lengthMs) return
        lengthMs = ms
        seekBar.max = ms.toInt()
        // リモコンの左右で動かすときは 10 秒ずつ（初期設定では全体の 5%：2 時間の映画なら 6 分も動いていた）
        seekBar.keyProgressIncrement = 10_000
        timeDuration.text = formatTime(ms)
        abBar.refresh()
    }

    private fun onVideoReady() {
        val s = svc ?: return
        val vt = s.currentVideoTrack() ?: return
        var w = vt.width
        var h = vt.height
        if (vt.sarNum > 0 && vt.sarDen > 0) w = w * vt.sarNum / vt.sarDen
        // スマホで縦に撮った動画などは回転情報を考慮する
        if (vt.orientation >= 4) w = h.also { h = w }
        if (w <= 0 || h <= 0) return
        videoW = w
        videoH = h
        applyOrientation()
        s.setVideoScale(scales[scaleIndex].first)
        updatePipParams()
    }

    // ---------- 字幕・音声トラック ----------

    /** 「字幕ファイルを追加」：NAS の動画なら、動画のあるフォルダから選ぶメニュー。それ以外は Android のファイル選択 */
    private fun pickSubtitleFile() {
        val item = svc?.currentItem
        val folder = item?.let { NetSubtitles.folderOf(it) }
        if (item == null || folder == null) return pickSubtitleFromPhone()
        lifecycleScope.launch {
            val (options, base) = withContext(Dispatchers.IO) {
                val store = ServerStore(this@PlayerActivity)
                store.optionsFor(item.uri) to NetSubtitlePicker.baseFor(store, folder)
            }
            NetSubtitlePicker(
                this@PlayerActivity, { svc }, item, options, base, { pickSubtitleFromPhone() }, { text, autoHide -> showInfo(text, autoHide) },
            ).show(folder)
        }
    }

    private fun pickSubtitleFromPhone() = openInnerScreen { pickSubtitle.launch(arrayOf("*/*")) }

    private fun addSubtitleFromUri(uri: Uri) {
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { queryDisplayName(uri) } ?: "subtitle.srt"
            if (!Subtitles.isSubtitleName(name)) {
                Toast.makeText(this@PlayerActivity, "字幕ファイル（.srt .ass .ssa .vtt .smi .sub .idx）を選んでください", Toast.LENGTH_LONG).show()
                return@launch
            }
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    // 間違えて大きなファイルを選んでもメモリが足りなくならないように、上限を超えたら読まない
                    val bytes = contentResolver.openInputStream(uri)!!.use { Subtitles.readLimited(it) }
                    bytes?.let { Subtitles.saveToCache(this@PlayerActivity, uri.toString(), name, it) }
                }.getOrNull()
            }
            val s = svc
            if (file == null || s == null) {
                Toast.makeText(this@PlayerActivity, "字幕ファイルを読み込めませんでした（大きすぎるか、読めないファイルです）", Toast.LENGTH_LONG).show()
                return@launch
            }
            s.addSubtitle(file)
            showInfo("字幕を読み込みました")
        }
    }

    // ---------- 画面サイズ・向き・その他メニュー ----------

    private fun cycleScale() {
        val s = svc ?: return
        gestures.resetZoom()
        scaleIndex = (scaleIndex + 1) % scales.size
        s.setVideoScale(scales[scaleIndex].first)
        showInfo(scales[scaleIndex].second)
    }

    /**
     * 画面の向きを決める。
     * 回転ボタンで固定していればその向き、設定が「自動回転」ならスマホの向きに合わせて回り
     * （端末の自動回転がオフでも再生画面は回る）、「動画に合わせる」なら動画の縦横で決める
     */
    private fun applyOrientation() {
        requestedOrientation = manualOrientation ?: when {
            AppSettings.playerOrientation(this) == "video" && videoW > 0 && videoH > 0 ->
                if (videoW >= videoH) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            AppSettings.playerOrientation(this) == "video" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            // 回転ロック中は回さない（寝転んで見るときなど）
            AppSettings.playerOrientation(this) == "user" -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    /** 回転ボタン：自動 → 横に固定 → 縦に固定 → 自動 … */
    private fun toggleOrientation() {
        manualOrientation = when (manualOrientation) {
            null -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> null
        }
        applyOrientation()
        showInfo(
            when (manualOrientation) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> "横向きに固定"
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> "縦向きに固定"
                else -> if (AppSettings.playerOrientation(this) == "video") "向き：動画に合わせる" else "向き：自動回転"
            }
        )
    }

    private fun cycleRepeat() {
        val s = svc ?: return
        s.cycleRepeat()
        showInfo(
            when (s.repeat) {
                PlaybackService.Repeat.OFF -> "リピート：オフ"
                PlaybackService.Repeat.ALL -> "リピート：すべて"
                PlaybackService.Repeat.ONE -> "リピート：1本"
            }
        )
    }

    /**
     * 右上の「︙」メニュー。よく使う機能は上のマス目に、ほかは行に並べる
     * （全部を行にすると 17 行にもなって、目当ての項目を探しにくかった）
     */
    private fun showMoreMenu() {
        val s = svc ?: return
        val item = s.currentItem ?: return
        val fav = FavoriteMedia.isFavorite(this, item)
        val sleep = PlayerDialogs.sleepLabel(s)
        val eqOn = EqualizerPrefs.load(this).enabled
        val tiles = buildList {
            add(SheetItem(R.drawable.ic_shuffle, "シャッフル", if (s.shuffle) "オン" else null, active = s.shuffle) {
                s.toggleShuffle()
                showInfo(if (s.shuffle) "シャッフル：オン" else "シャッフル：オフ")
            })
            add(SheetItem(R.drawable.ic_ab, "A-Bリピート", s.abLabel(), active = s.abLabel() != null) { openAbRepeat() })
            add(SheetItem(R.drawable.ic_timer, "スリープ", PlayerDialogs.sleepShortLabel(s), active = sleep != null) {
                PlayerDialogs.showSleepTimer(this@PlayerActivity, s)
            })
            add(SheetItem(R.drawable.ic_equalizer, "イコライザー", if (eqOn) "オン" else null, active = eqOn) {
                PlayerDialogs.showEqualizer(this@PlayerActivity, s)
            })
            add(SheetItem(R.drawable.ic_jump, "時間を指定") { showJumpDialog() })
            add(SheetItem(R.drawable.ic_camera, "スクショ") { takeScreenshot() })
            if (s.chapters().isNotEmpty()) add(SheetItem(R.drawable.ic_chapters, "チャプター", "${s.chapters().size} 個") { showChapters() })
            // DVD・Blu-ray（ISO）の本編・特典映像などを選ぶ
            val titleCount = s.titles().size
            if (titleCount > 1) add(SheetItem(R.drawable.ic_movie, "タイトル", "$titleCount 個") { showTitles() })
            // DVD のメニューを開いて、十字キーで操作する
            if (s.discMenuTitle() >= 0) add(SheetItem(R.drawable.ic_album, "DVD メニュー") { openDvdMenu() })
            if (s.videoTracksCount > 1) add(SheetItem(R.drawable.ic_movie, "映像トラック") { trackMenus.showVideoTracks() })
        }
        val items = buildList {
            add(SheetItem(if (fav) R.drawable.ic_star else R.drawable.ic_star_border, if (fav) "お気に入りから外す" else "お気に入りに追加", active = fav) {
                val added = FavoriteMedia.toggle(this@PlayerActivity, item)
                showInfo(if (added) "お気に入りに追加しました" else "お気に入りから外しました")
            })
            add(SheetItem(R.drawable.ic_playlist_add, "プレイリストに追加") { PlaylistDialogs.addToPlaylist(this@PlayerActivity, listOf(item)) })
            add(SheetItem(R.drawable.ic_queue, "再生キュー", "${s.orderPos + 1} / ${s.order.size}") { PlayerDialogs.showQueue(this@PlayerActivity, s) })
            add(SheetItem(R.drawable.ic_popup, "小窓で再生", "自由な小窓・ピクチャーインピクチャー・画面を離れたとき") { showPopupMenu() })
            add(SheetItem(R.drawable.ic_memory, "デコード", if (s.hwDecodingFor(item)) "ハードウェア（タップでソフトウェアに）" else "ソフトウェア（タップでハードウェアに）") {
                val hw = s.toggleHwDecoding()
                showInfo(if (hw) "ハードウェアデコードに切り替えました" else "ソフトウェアデコードに切り替えました")
            })
            add(SheetItem(R.drawable.ic_settings, "設定") {
                openInnerScreen { startActivity(Intent(this@PlayerActivity, SettingsActivity::class.java)) }
            })
        }
        ActionSheet.show(this, s.displayTitle(), items, tiles = tiles)
    }

    /** A-B リピートの操作パネルを、シークバーの上に出す */
    private fun openAbRepeat() {
        abBar.openPanel()
        showControls()
        if ((svc?.abA ?: -1) < 0) showInfo("くり返したい区間の始めで「A」、終わりで「B」を押してください")
    }

    /** 小窓のメニュー（自由な小窓・OS の小窓・画面を離れたときの動き） */
    private fun showPopupMenu() {
        val items = buildList {
            add(SheetItem(R.drawable.ic_popup, "自由な小窓で再生", "大きさ・場所を自由に変えられる小窓") { startPopup() })
            if (hasPip) add(SheetItem(R.drawable.ic_pip, "ピクチャーインピクチャーで再生", "Android の小窓") { enterPip() })
            add(SheetItem(R.drawable.ic_exit, "画面を離れたとき", leaveAction.label) { showLeaveActionMenu() })
        }
        ActionSheet.show(this, "小窓で再生", items)
    }

    private fun showLeaveActionMenu() {
        val options = LeaveAction.entries.filter { it != LeaveAction.PIP || hasPip }
        val current = leaveAction
        ActionSheet.show(this, "ホームボタンなどで画面を離れたとき", options.map { o ->
            val icon = when (o) {
                LeaveAction.POPUP -> R.drawable.ic_popup
                LeaveAction.PIP -> R.drawable.ic_pip
                LeaveAction.AUDIO -> R.drawable.ic_music_note
                LeaveAction.PAUSE -> R.drawable.ic_pause
            }
            SheetItem(if (o == current) R.drawable.ic_check else icon, o.label, active = o == current) {
                leaveAction = o
                updatePipParams()
                showInfo("画面を離れたとき：${o.label}")
                if (o == LeaveAction.POPUP && !canPopup) askOverlayPermission()
            }
        })
    }

    /** 「1:23:45」「83:10」「90」（秒）などで入力した時間へ移動する */
    private fun showJumpDialog() {
        val s = svc ?: return
        val dp = resources.displayMetrics.density
        val input = android.widget.EditText(this).apply {
            hint = "例：1:23:45 / 12:30"
            inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME
            setText(formatTime(s.position))
            selectAll()
        }
        val box = android.widget.FrameLayout(this).apply {
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("時間を指定して移動" + if (lengthMs > 0) "（長さ ${formatTime(lengthMs)}）" else "")
            .setView(box)
            .setPositiveButton("移動") { _, _ ->
                val ms = parseTime(input.text.toString())
                if (ms == null) showInfo("時間の形式が正しくありません")
                else {
                    s.seekTo(ms)
                    showInfo(formatTime(ms))
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
        input.requestFocus()
    }

    /** "1:23:45" → ミリ秒。数字だけなら秒 */
    private fun parseTime(text: String): Long? {
        val parts = text.trim().replace('：', ':').split(':')
        if (parts.isEmpty() || parts.size > 3) return null
        val nums = parts.map { it.trim().toLongOrNull() ?: return null }
        if (nums.any { it < 0 }) return null
        val sec = nums.fold(0L) { acc, n -> acc * 60 + n }
        return sec * 1000
    }

    /** チャプターの一覧（タップでそこへ移動） */
    private fun showChapters() {
        val s = svc ?: return
        val chapters = s.chapters()
        if (chapters.isEmpty()) return
        val current = s.currentChapter
        ActionSheet.show(this, "チャプター（${chapters.size}）", chapters.mapIndexed { i, c ->
            SheetItem(
                if (i == current) R.drawable.ic_play else R.drawable.ic_chapters,
                c.name?.takeIf { it.isNotBlank() } ?: "チャプター ${i + 1}",
                formatTime(c.timeOffset),
                active = i == current,
            ) { svc?.setChapter(i) }
        }, scrollTo = if (current > 3) current - 2 else -1)
    }

    // ---------- DVD のメニュー ----------

    /** ︙の「DVD メニュー」：メニューを開いて十字キーを出す */
    private fun openDvdMenu() {
        if (svc == null) return
        if (!dvdPad.openMenu()) {
            showInfo("この DVD にはメニューがありません")
            return
        }
        hideControls()
    }

    /** DVD・Blu-ray のタイトルの一覧（本編・特典映像など）。選ぶとそのタイトルを最初から再生する */
    private fun showTitles() {
        val s = svc ?: return
        val titles = s.titles()
        if (titles.isEmpty()) return
        val current = s.currentTitle()
        ActionSheet.show(this, "タイトル（${titles.size}）", titles.mapIndexed { i, t ->
            val name = t.name?.takeIf { it.isNotBlank() } ?: "タイトル ${i + 1}"
            val detail = listOfNotNull(
                t.duration.takeIf { it > 0 }?.let { formatTime(it) },
                if (t.isMenu) "メニュー" else null,
            ).joinToString(" · ")
            SheetItem(
                if (i == current) R.drawable.ic_play else R.drawable.ic_movie, name, detail.ifEmpty { null },
                active = i == current,
            ) {
                s.playTitle(i)
                showInfo(name)
            }
        }, scrollTo = if (current > 3) current - 2 else -1)
    }

    /** いま表示している映像をそのまま画像として保存する */
    private fun takeScreenshot() {
        val surface = findSurface(videoLayout)
        // 映像の面がまだ無い・作り直している途中のときは撮れない
        if (surface == null || surface.width == 0 || surface.height == 0 || !surface.holder.surface.isValid) {
            showInfo("スクリーンショットを撮れませんでした")
            return
        }
        try {
            val bitmap = createBitmap(surface.width, surface.height)
            android.view.PixelCopy.request(surface, bitmap, { result ->
                if (result != android.view.PixelCopy.SUCCESS) {
                    showInfo("スクリーンショットを撮れませんでした")
                    return@request
                }
                val name = (svc?.currentItem?.title?.substringBeforeLast('.') ?: "screenshot") +
                    "_" + formatTime(svc?.position ?: 0).replace(':', '-')
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) { Screenshots.save(this@PlayerActivity, bitmap, name) }
                    showInfo(if (saved != null) "保存しました\n$saved" else "保存できませんでした")
                }
            }, handler)
        } catch (_: Exception) {
            // 呼んだ瞬間に映像の面が無くなった（IllegalArgumentException）など
            showInfo("スクリーンショットを撮れませんでした")
        } catch (_: OutOfMemoryError) {
            showInfo("スクリーンショットを撮れませんでした")
        }
    }

    /** VLC の映像を表示している SurfaceView を探す（字幕用の面より先にある） */
    private fun findSurface(view: View): android.view.SurfaceView? {
        if (view is android.view.SurfaceView) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) findSurface(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    // ---------- 音量（100% を超えるブースト） ----------

    /** 端末の音量と VLC の音量を合わせた値（0〜200%） */
    private fun currentVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val sys = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
        val boost = svc?.volume ?: 100
        return if (sys >= 100 && boost > 100) boost else sys
    }

    private fun applyVolumePercent(percent: Int) {
        val s = svc ?: return
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (percent <= 100) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * max + 50) / 100, 0)
            s.setBoostVolume(100)
        } else {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            s.setBoostVolume(percent)
        }
    }

    private fun volumeText(percent: Int) = "音量 $percent%" + if (percent > 100) "（ブースト）" else ""

    /**
     * リモコン（Android TV）やキーボードでの操作と、音量ボタンでのブースト。
     * コントロールが隠れているときは、左右でシーク、決定・上下でコントロールを表示する
     */
    /**
     * DVD のメニューを表示している間は、リモコン・キーボードの十字キーでメニューを操作する。
     * onKeyDown より先に受け取る（決定キーは、選ばれている画面全体の touchLayer が先に「クリック」として取ってしまうため）
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (!errorPanel.isVisible && dvdPad.dispatchKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        val s0 = svc
        // エラーの表示中は、十字キーで「再試行」「閉じる」を選べるようにする（シークや操作パネルに取られない）
        if (errorPanel.isVisible && keyCode in DPAD_KEYS) return super.onKeyDown(keyCode, event)
        if (s0 != null && !locked) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_SPACE -> {
                    s0.togglePlay(); showControls(); return true
                }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { s0.play(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { s0.pause(); showControls(autoHide = false); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { s0.seekBy(doubleTapMs); showInfo("${doubleTapMs / 1000}秒進む"); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { s0.seekBy(-doubleTapMs); showInfo("${doubleTapMs / 1000}秒戻る"); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { s0.next(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { s0.previous(); return true }
                // テレビのリモコンの「メニュー（≡）」で︙のメニュー、字幕・音声のボタンでそれぞれのメニュー
                android.view.KeyEvent.KEYCODE_MENU -> { showMoreMenu(); return true }
                android.view.KeyEvent.KEYCODE_CAPTIONS -> { trackMenus.showSubtitles(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { trackMenus.showAudio(); return true }
                android.view.KeyEvent.KEYCODE_INFO -> { toggleControls(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_STOP -> { finish(); return true }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (!controlsVisible) {
                    val forward = keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                    s0.seekBy(if (forward) 10_000 else -10_000)
                    showInfo(if (forward) "10秒進む" else "10秒戻る")
                    return true
                }
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (!controlsVisible) {
                    showControls()
                    playButton.requestFocus()
                    return true
                }
            }
            // コントロールを操作している間は隠さない
            if (controlsVisible) scheduleHide()
        }
        val s = svc
        if (s != null && AppSettings.audioBoost(this)) {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val atMax = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) >= max
            when {
                keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP && atMax -> {
                    val p = (maxOf(s.volume, 100) + 10).coerceAtMost(200)
                    s.setBoostVolume(p)
                    showInfo(volumeText(p))
                    return true
                }
                keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN && s.volume > 100 -> {
                    val p = (s.volume - 10).coerceAtLeast(100)
                    s.setBoostVolume(p)
                    showInfo(volumeText(p))
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- コントロールの表示 ----------

    private fun setupControls() {
        fun View.onTap(action: () -> Unit) = setOnClickListener {
            action()
            scheduleHide()
        }
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        // 小窓のボタン：設定に合わせて、自由な小窓か OS の小窓にする
        findViewById<View>(R.id.pipButton).setOnClickListener {
            if (leaveAction == LeaveAction.PIP && hasPip) enterPip() else startPopup()
        }
        playButton.onTap { svc?.togglePlay() }
        findViewById<View>(R.id.prevButton).onTap { svc?.previous() }
        nextButton.onTap { svc?.next() }
        repeatButton.onTap { cycleRepeat() }
        findViewById<View>(R.id.moreButton).onTap { showMoreMenu() }
        findViewById<View>(R.id.lockButton).setOnClickListener { setLocked(true) }
        unlockButton.setOnClickListener { setLocked(false) }
        findViewById<View>(R.id.subtitleButton).onTap { trackMenus.showSubtitles() }
        findViewById<View>(R.id.audioButton).onTap { trackMenus.showAudio() }
        speedButton.onTap { svc?.let { PlayerDialogs.showSpeed(this, it) { updateModes() } } }
        findViewById<View>(R.id.aspectButton).onTap { cycleScale() }
        castButton.onTap { svc?.let { PlayerDialogs.showCast(this, it) } }
        findViewById<View>(R.id.rotateButton).onTap { toggleOrientation() }
        // テレビでは使えないボタン（画面ロック・画面の向き・小窓）は出さない（リモコンで通り過ぎる回数も減る）
        if (isTv) {
            listOf(R.id.lockButton, R.id.rotateButton, R.id.pipButton).forEach { findViewById<View>(it).visibility = View.GONE }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                timeCurrent.text = formatTime(progress.toLong())
                // 指で動かしている最中でなければ（リモコンの左右キーなど）すぐに移動する
                if (!userSeeking) {
                    svc?.seekTo(progress.toLong())
                    scheduleHide()
                } else {
                    updateSeekPreview(progress)
                    if (previewImages) {
                        previewTarget.value = progress.toLong()
                    } else {
                        // 画像を作れない動画（ネットワークなど）は、映像が追いかけて見えるように時々移動する
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastPreviewSeek > 300) {
                            lastPreviewSeek = now
                            svc?.seekTo(progress.toLong())
                        }
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
                handler.removeCallbacks(hideControlsTask)
                startSeekPreview(sb.progress)
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                seekPreview.visibility = View.GONE
                previewTarget.value = -1
                svc?.seekTo(sb.progress.toLong())
                userSeeking = false
                scheduleHide()
            }
        })
    }

    // ---------- シーク中のプレビュー ----------

    private fun startSeekPreview(progress: Int) {
        previewImages = thumbs.supports(svc?.currentItem)
        seekPreviewImage.setImageDrawable(null)
        seekPreviewImage.isVisible = previewImages
        seekPreview.visibility = View.VISIBLE
        updateSeekPreview(progress)
        if (previewImages) previewTarget.value = progress.toLong()
    }

    /** 時間を書きかえて、シークバーのつまみの真上に置く */
    private fun updateSeekPreview(progress: Int) {
        seekPreviewTime.text = formatTime(progress.toLong())
        val parent = seekPreview.parent as View
        seekPreview.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = seekPreview.measuredWidth
        val h = seekPreview.measuredHeight
        val bar = IntArray(2).also { seekBar.getLocationInWindow(it) }
        val origin = IntArray(2).also { parent.getLocationInWindow(it) }
        val track = seekBar.width - seekBar.paddingLeft - seekBar.paddingRight
        val fraction = if (seekBar.max > 0) progress.toFloat() / seekBar.max else 0f
        val thumbX = bar[0] - origin[0] + seekBar.paddingLeft + track * fraction
        val dp = resources.displayMetrics.density
        val margin = 8 * dp
        seekPreview.translationX = (thumbX - w / 2f).coerceIn(margin, maxOf(margin, parent.width - w - margin))
        seekPreview.translationY = bar[1] - origin[1] + seekBar.paddingTop - h - 12 * dp
    }

    /** 画像づくりは裏で行い、間に合わなかった途中の位置は飛ばす */
    private fun collectSeekPreviews() {
        val dp = resources.displayMetrics.density
        val maxW = (176 * dp).toInt()
        val maxH = (99 * dp).toInt()
        lifecycleScope.launch {
            previewTarget.collect { ms ->
                val item = svc?.currentItem
                if (ms < 0 || item == null || !previewImages) return@collect
                val frame = thumbs.frameAt(item, ms, maxW, maxH)
                if (!userSeeking || !previewImages) return@collect
                if (frame != null) {
                    seekPreviewImage.setImageBitmap(frame)
                } else if (!thumbs.supports(item)) {
                    // この動画は画像を作れなかった：代わりに映像そのものを動かして見せる
                    previewImages = false
                    seekPreviewImage.visibility = View.GONE
                    updateSeekPreview(seekBar.progress)
                    svc?.seekTo(seekBar.progress.toLong())
                }
            }
        }
    }

    private fun setupInsets() {
        val topPad = topBar.paddingTop
        val sidePad = topBar.paddingLeft
        // システムのバーやカメラの切り欠きと重ならないように、その分だけ内側に寄せる
        // （バーが隠れているときも同じ位置にしておき、表示を切り替えてもボタンが動かないようにする）
        fun safe(insets: WindowInsetsCompat) = androidx.core.graphics.Insets.max(
            insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()),
            insets.getInsets(WindowInsetsCompat.Type.displayCutout()),
        )
        ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val cut = safe(insets)
            v.updatePadding(left = sidePad + cut.left, top = topPad + cut.top, right = sidePad + cut.right)
            insets
        }
        val bottomPad = bottomBar.paddingBottom
        val bottomSide = bottomBar.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { v, insets ->
            val cut = safe(insets)
            v.updatePadding(left = bottomSide + cut.left, right = bottomSide + cut.right, bottom = bottomPad + cut.bottom)
            insets
        }
        // ロック解除・「最初から再生」のボタンも、切り欠きやナビゲーションバーに隠れないようにずらす
        val unlockStart = (unlockButton.layoutParams as ViewGroup.MarginLayoutParams).marginStart
        ViewCompat.setOnApplyWindowInsetsListener(unlockButton) { v, insets ->
            val cut = safe(insets)
            v.updateLayoutParams<ViewGroup.MarginLayoutParams> { marginStart = unlockStart + cut.left }
            insets
        }
        val restartLp = restartButton.layoutParams as ViewGroup.MarginLayoutParams
        val restartEnd = restartLp.marginEnd
        val restartBottom = restartLp.bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(restartButton) { v, insets ->
            val cut = safe(insets)
            v.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginEnd = restartEnd + cut.right
                bottomMargin = restartBottom + cut.bottom
            }
            insets
        }
    }

    private fun View.fadeIn() {
        animate().cancel()
        if (visibility != View.VISIBLE) {
            alpha = 0f
            visibility = View.VISIBLE
        }
        animate().alpha(1f).setDuration(150).start()
    }

    private fun View.fadeOut() {
        animate().cancel()
        animate().alpha(0f).setDuration(200).withEndAction { visibility = View.GONE }.start()
    }

    private fun showControls(autoHide: Boolean = true) {
        // 再生エラーの表示中は、その上に操作パネルを重ねない
        if (locked || inPip || errorPanel.isVisible) return
        topBar.fadeIn()
        bottomBar.fadeIn()
        centerControls.fadeIn()
        controlsVisible = true
        placeInfo(animate = true)
        updateTouchLayerDescription()
        updateSystemBars()
        handler.removeCallbacks(hideControlsTask)
        if (autoHide) scheduleHide()
    }

    private fun toggleControls() {
        if (controlsVisible) hideControls() else showControls()
    }

    private fun hideControls() {
        handler.removeCallbacks(hideControlsTask)
        topBar.fadeOut()
        bottomBar.fadeOut()
        centerControls.fadeOut()
        controlsVisible = false
        placeInfo(animate = true)
        updateTouchLayerDescription()
        updateSystemBars()
    }

    /** 画面のタップ（TalkBack ではダブルタップ）で何が起きるかを読み上げる */
    private fun updateTouchLayerDescription() {
        touchLayer.contentDescription =
            getString(if (controlsVisible) R.string.player_hide_controls else R.string.player_show_controls)
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControlsTask)
        if (!controlsVisible || userSeeking || svc?.isPlaying != true) return
        // A-B リピートの A・B を決めている途中は隠さない（B を押したいときにボタンが消えていないように）
        if (abBar.open && svc?.let { it.abA < 0 || it.abB < 0 } == true) return
        // TalkBack で操作している間は自動で隠さない（ボタンを探している間に消えないように）
        if (a11y?.isTouchExplorationEnabled == true) return
        // 「操作の時間」のユーザー補助設定があれば、その長さだけ出しておく
        val delay = if (Build.VERSION.SDK_INT >= 29) {
            a11y?.getRecommendedTimeoutMillis(
                CONTROLS_HIDE_MS, AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_ICONS,
            ) ?: CONTROLS_HIDE_MS
        } else CONTROLS_HIDE_MS
        handler.postDelayed(hideControlsTask, delay.toLong())
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        if (lock) {
            hideControls()
            showInfo("画面をロックしました")
            showUnlockBriefly()
        } else {
            handler.removeCallbacks(hideUnlockTask)
            unlockButton.visibility = View.GONE
            showControls()
        }
    }

    private fun showUnlockBriefly() {
        unlockButton.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlockTask)
        handler.postDelayed(hideUnlockTask, 2500)
    }

    /** 操作パネルが出ている間はシステムのバー（時計・ナビゲーション）も出し、隠れたら一緒に隠す */
    private fun updateSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (controlsVisible && !locked && !inPip) show(WindowInsetsCompat.Type.systemBars())
            else hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun showInfo(text: String, autoHide: Boolean = true) {
        gestureInfo.text = text
        gestureInfo.visibility = View.VISIBLE
        placeInfo(animate = false)
        handler.removeCallbacks(hideInfo)
        if (autoHide) handler.postDelayed(hideInfo, infoDuration(text))
    }

    /**
     * お知らせを出しておく時間。「ズーム 1.5 倍」のような短いものは 1.2 秒、
     * 「お気に入りに追加しました」のような文は読み終わるまで（長いものほど長く、最大 4 秒）
     */
    private fun infoDuration(text: String): Long = (900L + text.length * 90L).coerceIn(1200L, 4000L)

    /**
     * 真ん中の再生ボタンが出ているときは、お知らせをボタンの上に出す（重なって読めない・押せないことがないように）。
     * ボタンが消えたら真ん中に戻す
     */
    private fun placeInfo(animate: Boolean) {
        if (!gestureInfo.isVisible) {
            gestureInfo.translationY = 0f
            return
        }
        // 大きさが決まってから（文字を変えた直後はまだ前の大きさ）位置を計算する
        gestureInfo.doOnPreDraw {
            val gap = 12 * resources.displayMetrics.density
            val target = if (controlsVisible) -(centerControls.height / 2f + gestureInfo.height / 2f + gap) else 0f
            gestureInfo.animate().cancel()
            if (animate) gestureInfo.animate().translationY(target).setDuration(150).start()
            else gestureInfo.translationY = target
        }
    }

    // ---------- ピクチャーインピクチャー ----------

    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (videoW > 0 && videoH > 0) {
            val ratio = videoW.toFloat() / videoH
            val r = when {
                ratio > 2.39f -> Rational(239, 100)
                ratio < 1 / 2.39f -> Rational(100, 239)
                else -> Rational(videoW, videoH)
            }
            builder.setAspectRatio(r)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(svc?.isPlaying == true && usesSystemPip() && svc?.renderer == null)
        }
        builder.setActions(pipActions())
        return builder.build()
    }

    /** 小窓に出すボタン（戻る・再生/一時停止・進む。5 個まで出せる端末では前へ・次へも） */
    private fun pipActions(): List<RemoteAction> {
        fun action(icon: Int, title: String, code: Int) = RemoteAction(
            Icon.createWithResource(this, icon), title, title,
            PendingIntent.getBroadcast(
                this, code, Intent(ACTION_PIP).setPackage(packageName).putExtra(EXTRA_PIP, code),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        val playing = svc?.isPlaying == true
        val sec = doubleTapMs / 1000
        val basic = listOf(
            action(R.drawable.ic_stat_rewind, "${sec}秒戻る", PIP_REWIND),
            if (playing) action(R.drawable.ic_stat_pause, "一時停止", PIP_PLAY_PAUSE)
            else action(R.drawable.ic_stat_play, "再生", PIP_PLAY_PAUSE),
            action(R.drawable.ic_stat_forward, "${sec}秒進む", PIP_FORWARD),
        )
        if (maxNumPictureInPictureActions < 5) return basic
        return listOf(action(R.drawable.ic_stat_skip_previous, "前へ", PIP_PREVIOUS)) + basic +
            action(R.drawable.ic_stat_skip_next, "次へ", PIP_NEXT)
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val s = svc ?: return
            when (intent.getIntExtra(EXTRA_PIP, -1)) {
                PIP_REWIND -> s.seekBy(-doubleTapMs)
                PIP_PLAY_PAUSE -> s.togglePlay()
                PIP_FORWARD -> s.seekBy(doubleTapMs)
                PIP_PREVIOUS -> s.previous()
                PIP_NEXT -> s.next()
            }
        }
    }
    private var pipReceiverRegistered = false

    private fun updatePipParams() {
        if (hasPip) runCatching { setPictureInPictureParams(pipParams()) }
    }

    private fun enterPip() {
        if (hasPip) {
            runCatching { enterPictureInPictureMode(pipParams()) }
                .onFailure { PlaybackLog.add("OS の小窓（PiP）にできなかった（${it.javaClass.simpleName}: ${it.message}）") }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (openingInnerScreen) return
        val s = svc ?: return
        if (!s.isPlaying || s.renderer != null) return
        when {
            leaveAction == LeaveAction.POPUP && canPopup -> startPopup()
            // Android 12 以降は setAutoEnterEnabled で自動的に PiP になる
            Build.VERSION.SDK_INT < 31 && usesSystemPip() -> enterPip()
        }
    }

    // ---------- 自由な小窓 ----------

    /** 再生を自由な小窓に引き渡して、この画面を閉じる */
    private fun startPopup() {
        val s = svc ?: return
        if (s.renderer != null) {
            showInfo("キャスト中は小窓にできません")
            return
        }
        if (!canPopup) {
            askOverlayPermission()
            return
        }
        handedToPopup = true
        s.removeListener(listener)
        // 画面を閉じる前と同じように、いったん映像を止めてから小窓に付け替える
        s.setVideoEnabled(false)
        s.videoUiAttached = false
        stopWatchingSurfaces(s)
        s.detachVideo()
        viewsAttached = false
        if (!s.showPopup()) {
            handedToPopup = false
            s.addListener(listener)
            voutCount = 0
            s.attachVideo(videoLayout, surfacesCallback)
            viewsAttached = true
            s.videoUiAttached = true
            s.restoreVideo()
            Toast.makeText(this, "小窓を表示できませんでした", Toast.LENGTH_SHORT).show()
            return
        }
        finish()
    }

    /**
     * 自由な小窓の設定なのにまだ許可が無いときは、最初の 1 回だけ先にお願いしておく
     * （ホームボタンで離れるときには確認の画面を出せないので）
     */
    private fun askOverlayPermissionOnce() {
        if (isTv || leaveAction != LeaveAction.POPUP || canPopup || AppSettings.popupPermissionAsked(this)) return
        AppSettings.setPopupPermissionAsked(this)
        askOverlayPermission()
    }

    /** 「他のアプリの上に重ねて表示」の許可をお願いする */
    private fun askOverlayPermission() {
        MaterialAlertDialogBuilder(this)
            .setTitle("自由な小窓を使うには")
            .setMessage(
                "ほかのアプリを使っている間も小窓を表示するため、「他のアプリの上に重ねて表示」の許可が必要です。\n\n" +
                    "次の画面で Orbit のスイッチをオンにして、戻ってきてください。"
            )
            .setPositiveButton("設定を開く") { _, _ ->
                runCatching {
                    openInnerScreen {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
                    }
                }
            }
            .apply { if (hasPip) setNeutralButton("いつもの小窓を使う") { _, _ -> enterPip() } }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip && !pipReceiverRegistered) {
            ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)
            pipReceiverRegistered = true
        } else if (!inPip && pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipReceiver) }
            pipReceiverRegistered = false
        }
        if (inPip) {
            gestures.resetZoom()
            hideControls()
            hideLoading()
            unlockButton.visibility = View.GONE
            gestureInfo.visibility = View.GONE
        } else if (lifecycle.currentState == Lifecycle.State.CREATED) {
            // 小窓が閉じられた
            svc?.stopPlayback()
            disconnect()
            finish()
        }
    }

    // ---------- ジェスチャー（PlayerGestures.kt） ----------

    private val gestureHost = object : PlayerGestures.Host {
        override val service: PlaybackService? get() = svc
        override val locked: Boolean get() = this@PlayerActivity.locked
        override val lengthMs: Long get() = this@PlayerActivity.lengthMs
        override fun toggleControls() = this@PlayerActivity.toggleControls()
        override fun showUnlockBriefly() = this@PlayerActivity.showUnlockBriefly()
        override fun showInfo(text: String, autoHide: Boolean) = this@PlayerActivity.showInfo(text, autoHide)
        override fun hideInfoLater(delayMs: Long) {
            handler.removeCallbacks(hideInfo)
            handler.postDelayed(hideInfo, delayMs)
        }
        override fun currentBrightness(): Float = this@PlayerActivity.currentBrightness()
        override fun setBrightness(value: Float) {
            applyBrightness(value)
            // 指を動かしている間は何度も呼ばれるので、止まってから覚える
            val key = shownItemKey ?: return
            handler.removeCallbacks(saveBrightness)
            saveBrightness = Runnable { perVideo.setBrightness(key, value) }
            handler.postDelayed(saveBrightness, 500)
        }
        override fun currentVolumePercent(): Int = this@PlayerActivity.currentVolumePercent()
        override fun applyVolumePercent(percent: Int) = this@PlayerActivity.applyVolumePercent(percent)
        override fun volumeText(percent: Int): String = this@PlayerActivity.volumeText(percent)
    }

    private val perVideo by lazy { PerVideoStore(this) }
    private var saveBrightness = Runnable {}

    private fun applyBrightness(value: Float) {
        if (window.attributes.screenBrightness == value) return
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    // 端末の明るさの最大値は Android の内部の値なので、R.integer では指せず名前で探すしかない
    @android.annotation.SuppressLint("DiscouragedApi")
    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0) return b
        return try {
            // 機種によって最大値が 255 とは限らない（1023 や 4095 など）ので、端末の設定値の最大を調べる
            val res = android.content.res.Resources.getSystem()
            val id = res.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            val max = (if (id != 0) res.getInteger(id) else 255).takeIf { it > 0 } ?: 255
            (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS).toFloat() / max).coerceIn(0.01f, 1f)
        } catch (_: Exception) {
            0.5f
        }
    }

    private companion object {
        /** 読み込み中の表示を出すまで待つ時間（ローカルのファイルでちらつかないように） */
        const val LOADING_DELAY_MS = 400L
        /** 操作パネルを自動で隠すまでの時間 */
        const val CONTROLS_HIDE_MS = 4000
        /** 十字キー（と決定キー） */
        val DPAD_KEYS = setOf(
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
        )
        const val ACTION_PIP = "com.ryose.videoplayer.PIP_CONTROL"
        const val EXTRA_PIP = "control"
        const val PIP_REWIND = 1
        const val PIP_PLAY_PAUSE = 2
        const val PIP_FORWARD = 3
        const val PIP_PREVIOUS = 4
        const val PIP_NEXT = 5
    }
}

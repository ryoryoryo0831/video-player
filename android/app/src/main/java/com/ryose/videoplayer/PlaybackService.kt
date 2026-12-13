package com.ryose.videoplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.wifi.WifiManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.Dialog
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererDiscoverer
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.io.FileNotFoundException

/**
 * 再生を担当するサービス。画面（動画・音楽）はこのサービスにつないで操作する。
 * 画面を閉じても、画面を消しても再生を続け、通知・ロック画面・イヤホンのボタンから操作できる。
 */
class PlaybackService : Service() {

    enum class Repeat { OFF, ALL, ONE }

    /** 画面側が受け取る通知。必要なものだけ実装すればよい */
    interface Listener {
        fun onPlayerEvent(e: MediaPlayer.Event) {}
        /** 再生する曲・動画が変わった（タイトル・ジャケットなども） */
        fun onItemChanged() {}
        /** シャッフル・リピート・スリープタイマーなどが変わった */
        fun onModesChanged() {}
        /** 再生が終わった・止められた */
        fun onPlaybackStopped() {}
        /** キャスト先（Chromecast など）の一覧が変わった */
        fun onRenderersChanged() {}
        /**
         * MediaPlayer を新しいものに取り替えた（別の曲・動画を開くとき）。
         * 古いものの映像の出し先は外してあるので、映像を出している画面は新しい [player] につなぎ直す
         */
        fun onPlayerReplaced() {}
        /**
         * 再生できなかった（次へ進めないとき）。画面に表示したら true を返す。
         * どの画面も表示しなければ、トーストを出して再生を終える
         */
        fun onPlaybackError(error: PlaybackError): Boolean = false
    }

    /** 再生できなかったときの知らせ（[reason] は「ファイルが見つかりません」などの短い理由） */
    data class PlaybackError(val title: String, val reason: String)

    /** 再生する前の準備（ファイルを開く・ログイン情報を読む）の結果。時間がかかることがあるので裏で行う */
    private sealed class Source {
        class Local(val path: String) : Source()
        class Network(val options: List<String>) : Source()
        class Fd(val pfd: ParcelFileDescriptor) : Source()
        class Failed(val reason: String) : Source()
    }

    /** 曲の情報（音楽ファイルに埋め込まれたタイトル・アーティスト・ジャケット） */
    data class TrackMeta(val title: String?, val artist: String?, val album: String?, val art: Bitmap?)

    /** 画面に出す「今再生しているもの」（PlaybackService.nowPlaying） */
    data class NowPlaying(
        val item: PlaylistItem,
        val title: String,
        val subtitle: String,
        val isPlaying: Boolean,
        val positionMs: Long,
        val lengthMs: Long,
        /** 曲のジャケット（無ければ null） */
        val art: Bitmap?,
        val shuffle: Boolean = false,
        val repeat: Repeat = Repeat.OFF,
        val rate: Float = 1f,
        /** スリープタイマーで止める時刻（0 なら未設定） */
        val sleepAt: Long = 0L,
        /** 今の曲・動画が終わったら止める */
        val sleepAtEnd: Boolean = false,
        val hasNext: Boolean = false,
    )

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    // 再生の準備の途中で思わぬ例外が出ても、アプリごと落とさずに「再生できない」にして、記録に残す
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e ->
            PlaybackLog.add("再生の準備で思わぬエラー：${e.javaClass.simpleName}: ${e.message}（${e.stackTrace.firstOrNull()}）")
            if (currentItem != null) onPlaybackError(REASON_UNREADABLE)
        }
    )
    // 再生そのものではない裏の処理（履歴・曲の情報とジャケット・字幕）。失敗しても記録に残すだけで、
    // 再生できている曲を「再生できない」にして次へ飛ばさない（scope と分けておく）
    private val auxScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e ->
            PlaybackLog.add("裏の処理で思わぬエラー（再生は続ける）：${e.javaClass.simpleName}: ${e.message}（${e.stackTrace.firstOrNull()}）")
        }
    )
    private val listeners = mutableListOf<Listener>()

    lateinit var libVLC: LibVLC
        private set
    /**
     * 再生エンジン。画面（再生画面・音楽画面・小窓・ミニプレイヤー）からは直接触らせず、下の「画面から使う再生の状態と操作」を通す。
     * 次の曲・動画を開くときなどに取り替える（retirePlayer）ので、画面が古いものを持ったまま触ると、止めている途中の VLC を待って固まるため
     */
    private lateinit var player: MediaPlayer
    private lateinit var session: MediaSessionCompat
    private lateinit var resume: ResumeStore
    private lateinit var history: HistoryStore
    private lateinit var audioManager: AudioManager

    var items: List<PlaylistItem> = emptyList()
        private set
    var index = 0
        private set
    /** 再生する順番（items のインデックス）。シャッフル中は並びが変わる */
    var order: List<Int> = emptyList()
        private set
    var orderPos = 0
        private set
    var shuffle = false
        private set
    /** 動画が終わったら次の動画へ進むか（「動画」タブの一覧から再生したときは設定しだい） */
    var autoAdvance = true
        private set
    var repeat = Repeat.OFF
        private set
    var lengthMs = 0L
        private set
    var rate = 1f
        private set
    /** 曲の速度（動画は動画ごとに覚えるので、曲は曲で直前の速度を続ける） */
    private var musicRate = 1f
    private val perVideo = PerVideoStore(this)
    var meta: TrackMeta? = null
        private set
    /** スリープタイマーで止める時刻（0 なら未設定） */
    val sleepAt: Long get() = sleep.stopAt
    /** 今の曲・動画が終わったら止める */
    val sleepAtEnd: Boolean get() = sleep.atEnd
    /** 動画を裏で音声だけ再生している・一時停止している（映像を止めている）状態 */
    var videoTrackDisabled = false
        private set
    /** 画面が無い間に始まった動画（:no-video で開いたので、映像を戻すには開き直しが必要） */
    private var startedWithoutVideo = false
    /** 動画の画面が表示されているか（表示されていない間に始まる動画は音声だけ再生する） */
    var videoUiAttached = false

    /** 自由な小窓（ポップアップ再生） */
    private var popup: PopupPlayer? = null
    val isPopupShowing: Boolean get() = popup?.isShowing == true

    /** 今の動画を自由な小窓で表示する（許可が無いなどで出せなければ false） */
    fun showPopup(): Boolean {
        val item = currentItem ?: return false
        if (item.isAudio || renderer != null) return false
        val p = popup ?: PopupPlayer(this).also { popup = it }
        return p.show()
    }

    /** 自由な小窓を閉じる（再生は続ける） */
    fun closePopup() {
        popup?.dismiss()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        popup?.onScreenChanged()
    }

    /** 動画の映像を止めて音声だけ再生する／映像を戻す */
    fun setVideoEnabled(enabled: Boolean) {
        if (enabled == !videoTrackDisabled) return
        player.setVideoTrackEnabled(enabled)
        videoTrackDisabled = !enabled
    }

    private var openFd: ParcelFileDescriptor? = null
    /** 「字幕ファイルを追加」で読み込んだ字幕（動画ごと） */
    private val addedSubtitles = mutableMapOf<String, MutableList<File>>()
    private var foreground = false
    /** 通知を出しているか（一時停止中は通知だけ残してサービスの常駐をやめる） */
    private var notificationShown = false
    private var pausedByFocus = false
    private var hasFocus = false
    /** 今の曲・動画で再生エラーが起きて、次へ進む処理を済ませた */
    private var errorHandled = false
    /** 続けて再生できなかった数（全部だめなときに延々と次へ進まないように） */
    private var errorStreak = 0
    private var wifiLock: WifiManager.WifiLock? = null

    /** 再生を始めるたびに増える番号（裏での準備が終わる前に別の曲・動画に変わったら、古い準備の結果は捨てる） */
    private var playGeneration = 0
    /** 今の曲・動画を開く準備中（ファイルを開く・ログイン情報を読むなどを裏で行っている間） */
    private var preparing = false
    /** 準備が終わったら始める位置・一時停止で始めるか（準備中のシーク・一時停止はここに反映する） */
    private var preparingStart = 0L
    private var preparingPaused = false
    val isPreparing: Boolean get() = preparing
    /** 今の曲・動画で起きた、画面に表示中の再生エラー（再試行・別の曲で消える） */
    var lastError: PlaybackError? = null
        private set

    val currentItem: PlaylistItem? get() = items.getOrNull(index)
    /** 再生中か（準備中は、準備が終わったら再生を始めるかどうか） */
    val isPlaying: Boolean get() = if (preparing) !preparingPaused else player.isPlaying

    /** 開き直すときの位置（準備中なら、これから始める位置） */
    private fun reloadPosition(): Long = if (preparing) preparingStart else player.time.coerceAtLeast(0)

    // ---------- 画面から使う再生の状態と操作 ----------
    // 画面は状態をここから読み、操作もここに頼む（MediaPlayer を直接触らない）。いつも今の MediaPlayer に対して行う

    /** 今の再生位置（準備中なら、これから始める位置） */
    val position: Long get() = reloadPosition()

    val videoTracksCount: Int get() = runCatching { player.videoTracksCount }.getOrDefault(0)

    /** 今の映像の大きさ・比・回転（まだ分からなければ null） */
    fun currentVideoTrack(): IMedia.VideoTrack? = runCatching { player.currentVideoTrack }.getOrNull()

    fun audioTracks(): Array<MediaPlayer.TrackDescription> = runCatching { player.audioTracks }.getOrNull() ?: emptyArray()
    val audioTrack: Int get() = runCatching { player.audioTrack }.getOrDefault(-1)
    fun spuTracks(): Array<MediaPlayer.TrackDescription> = runCatching { player.spuTracks }.getOrNull() ?: emptyArray()
    val spuTrack: Int get() = runCatching { player.spuTrack }.getOrDefault(-1)
    fun videoTracks(): Array<MediaPlayer.TrackDescription> = runCatching { player.videoTracks }.getOrNull() ?: emptyArray()
    val videoTrack: Int get() = runCatching { player.videoTrack }.getOrDefault(-1)

    fun selectVideoTrack(id: Int) {
        runCatching { player.setVideoTrack(id) }
    }

    /** 字幕・音声のずれ（マイクロ秒） */
    val spuDelay: Long get() = runCatching { player.spuDelay }.getOrDefault(0L)
    val audioDelay: Long get() = runCatching { player.audioDelay }.getOrDefault(0L)

    fun setSpuDelay(us: Long) {
        runCatching { player.setSpuDelay(us) }
    }

    fun setAudioDelay(us: Long) {
        runCatching { player.setAudioDelay(us) }
    }

    val currentChapter: Int get() = runCatching { player.chapter }.getOrDefault(-1)

    fun setChapter(index: Int) {
        runCatching { player.setChapter(index) }
    }

    /** 再生画面の画面サイズ（全体・画面に合わせる・16:9 など） */
    fun setVideoScale(scale: MediaPlayer.ScaleType) {
        runCatching { player.setVideoScale(scale) }
    }

    /** 再生画面の映像の出し先（VLCVideoLayout）をつなぐ。出し先の準備は callback で分かる */
    fun attachVideo(layout: VLCVideoLayout, callback: IVLCVout.Callback) {
        player.vlcVout.addCallback(callback)
        player.attachViews(layout, null, true, false)
    }

    /** 映像の出し先の準備を見張るのをやめる */
    fun removeVideoCallback(callback: IVLCVout.Callback) {
        runCatching { player.vlcVout.removeCallback(callback) }
    }

    /** 再生画面の映像の出し先を外す */
    fun detachVideo() {
        runCatching { player.detachViews() }
    }

    /**
     * 自由な小窓の映像の出し先（SurfaceView）を VLC に直接つなぐ。VLCVideoLayout（attachViews）は、
     * 画面（Activity）の中でないと描く大きさを VLC に伝えないため、小窓では映像が出なかった。大きさは setPopupVideoSize で伝える
     */
    fun attachPopupVideo(
        video: android.view.SurfaceView, subtitles: android.view.SurfaceView, callback: IVLCVout.Callback,
        layoutListener: IVLCVout.OnNewVideoLayoutListener, width: Int, height: Int,
    ) {
        val vout = player.vlcVout
        // 万一ほかの出し先がつながったままなら外す（つながったまま付けると VLC がエラーにする）
        if (vout.areViewsAttached()) player.detachViews()
        if (vout.areViewsAttached()) vout.detachViews()
        vout.setVideoView(video)
        vout.setSubtitlesView(subtitles)
        vout.addCallback(callback)
        vout.attachViews(layoutListener)
        setPopupVideoSize(width, height)
        // 小窓では、映像の全体が見えるようにする（全画面に戻ったら、その画面の設定に戻る）
        player.setAspectRatio(null)
        player.setScale(0f)
    }

    fun setPopupVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) runCatching { player.vlcVout.setWindowSize(width, height) }
    }

    fun detachPopupVideo(callback: IVLCVout.Callback) {
        runCatching { player.vlcVout.removeCallback(callback) }
        runCatching { player.vlcVout.detachViews() }
    }

    // ---------- サービスのライフサイクル ----------

    override fun onCreate() {
        super.onCreate()
        resume = ResumeStore(this)
        abRepeat = AbRepeater(AbStore(this), object : AbRepeater.Host {
            override val timeMs: Long get() = player.time.coerceAtLeast(0)
            override val lengthMs: Long get() = this@PlaybackService.lengthMs
            override val itemKey: String? get() = currentItem?.key
            override fun seek(ms: Long) {
                player.setTime(ms)
            }
            override fun onChanged() = dispatch { it.onModesChanged() }
        })
        history = HistoryStore(this)
        audioManager = getSystemService(AudioManager::class.java)
        repeat = runCatching { Repeat.valueOf(prefs().getString("repeat", null) ?: "OFF") }.getOrDefault(Repeat.OFF)

        // 重さを確かめるため、VLC の本体の用意にかかった時間を記録に残す（起動時に裏で作り終えていれば短い）
        val engineStarted = android.os.SystemClock.elapsedRealtime()
        createEngine()
        PlaybackLog.add("再生サービスを起動（VLC の用意 ${android.os.SystemClock.elapsedRealtime() - engineStarted} ms）")

        session = MediaSessionCompat(this, "VideoPlayer").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = previous()
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onStop() = stopPlayback()
                // 何秒か戻す・進む（秒数は設定の「スキップする秒数」）
                override fun onRewind() = seekBy(-AppSettings.doubleTapMs(this@PlaybackService))
                override fun onFastForward() = seekBy(AppSettings.doubleTapMs(this@PlaybackService))
                override fun onCustomAction(action: String?, extras: Bundle?) {
                    when (action) {
                        CUSTOM_REWIND -> onRewind()
                        CUSTOM_FORWARD -> onFastForward()
                    }
                }
            })
            // アプリが止まったあとでも、イヤホンや Bluetooth の再生ボタンで前回の続きを再生できるように
            setMediaButtonReceiver(
                PendingIntent.getBroadcast(
                    this@PlaybackService, 0,
                    Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this@PlaybackService, MediaButtonReceiver::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
        }

        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val foregroundStart = runCatching { intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true }.getOrDefault(false)
        // startForegroundService で起こされたときは、何よりも先に常駐を始める（時間内に始めないとアプリが落ちる）
        if (foregroundStart && !startForegroundIfNeeded() && currentItem == null) {
            // 常駐を始められなかった：再生するものも無いので、そのまま終わる
            stopSelf()
            return START_NOT_STICKY
        }
        if (currentItem == null && action in RESUMING_ACTIONS) {
            // 再生サービスが一度止められていたら（通知・イヤホンのボタンから起こされた）、前回の続きを用意する。
            // 前回の再生キューはファイルから読むので裏で読み、読み終わってからボタンの操作をする
            scope.launch {
                val saved = withContext(Dispatchers.IO) { LastSession.load(this@PlaybackService) }
                val resumes = action == ACTION_PLAY_PAUSE || action == ACTION_PLAY
                val restored = currentItem == null && restoreLastSession(play = resumes, evenIfStopped = true, saved = saved)
                handleStartAction(intent, action, restored)
                finishStartCommand(foregroundStart)
            }
            return START_NOT_STICKY
        }
        handleStartAction(intent, action, restored = false)
        finishStartCommand(foregroundStart)
        return START_NOT_STICKY
    }

    /** 通知・イヤホンのボタンや一覧の画面から頼まれた操作 */
    private fun handleStartAction(intent: Intent?, action: String?, restored: Boolean) {
        when (action) {
            // 前回の続きを読み込み直したときは、もう再生が始まっている
            ACTION_PLAY_PAUSE -> if (!restored) togglePlay()
            ACTION_PLAY -> if (!restored) play()
            ACTION_NEXT -> next()
            ACTION_PREVIOUS -> previous()
            ACTION_STOP -> stopPlayback()
            ACTION_ENQUEUE, ACTION_PLAY_NEXT -> {
                val list = runCatching { intent?.getStringExtra(EXTRA_ITEMS) }.getOrNull()?.let { json ->
                    runCatching {
                        val arr = org.json.JSONArray(json)
                        (0 until arr.length()).map { PlaylistItem.fromJson(arr.getJSONObject(it)) }
                    }.getOrNull()
                }.orEmpty()
                enqueue(list, next = action == ACTION_PLAY_NEXT)
                if (list.isNotEmpty() && currentItem != null) {
                    Toast.makeText(
                        this, if (action == ACTION_PLAY_NEXT) "次に再生します" else "再生キューに追加しました", Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            // 一時停止中の通知をスワイプで消した：画面で見ていなければ終了する
            ACTION_DISMISS -> if (!videoUiAttached && !isPlaying) stopPlayback()
        }
    }

    private fun finishStartCommand(foregroundStart: Boolean) {
        if (foregroundStart) {
            // 常駐は始めてある。前回の続きが無くて再生するものが無ければ終わる
            if (currentItem == null) stopPlayback()
        } else if (currentItem == null && listeners.isEmpty()) {
            // 何も再生するものが無い：起こされただけなので終わる
            stopSelf()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 最近使ったアプリから消されたとき、再生中でなければ終了する
        if (!isPlaying) stopPlayback()
    }

    override fun onDestroy() {
        hasQueue = false
        _nowPlaying.value = null
        popup?.dismiss()
        savePosition()
        // OS に止められた場合も、押しても何も起きない通知を残さない
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        stopRendererDiscovery()
        renderer?.release()
        renderer = null
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        auxScope.cancel()
        runCatching { unregisterReceiver(noisyReceiver) }
        abandonFocus()
        releaseWifiLock()
        session.release()
        // 片付けも裏で（再生中に終了した場合は、止める処理も含まれるため）
        val p = player
        p.setEventListener(null)
        runCatching { p.detachViews() }
        runCatching { if (p.vlcVout.areViewsAttached()) p.vlcVout.detachViews() }
        vlcWorker.execute { runCatching { p.release() } }
        vlcWorker.shutdown()
        // VLC の本体（libVLC）は次に開くときのために残しておく（VlcEngine）
        closeFd()
        super.onDestroy()
    }

    // ---------- VLC のエンジン ----------

    /** エンジンを作ったときのオプション（字幕の見た目などの設定が変わったら作り直す） */
    private var engineOptions: List<String> = emptyList()
    private var dialogCallbacks: Dialog.Callbacks? = null

    private fun createEngine() {
        val options = AppSettings.vlcOptions(this)
        // 本体はアプリで 1 つ（起動時に裏で作ってある）。設定が変わっていれば作り直される
        libVLC = VlcEngine.obtain(this, options)
        engineOptions = options
        player = newPlayer()
        dialogCallbacks?.let { Dialog.setCallbacks(libVLC, it) }
    }

    /** 新しい MediaPlayer（再生の知らせを受け取り、イコライザーを付ける） */
    private fun newPlayer(): MediaPlayer = MediaPlayer(libVLC).also { p ->
        p.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) = onPlayerEvent(event)
        })
        player = p
        applyEqualizer()
        // キャスト中なら、新しいものもキャスト先で再生する
        renderer?.let { p.setRenderer(it) }
    }

    /**
     * 止める・片付けるのに時間がかかる VLC の処理を、画面の処理とは別に 1 本ずつ行う。
     * テレビ（Fire TV・MediaTek）で、動画の画面を閉じたときの「再生を止める」（libvlc_media_player_stop）が終わらず、
     * 画面の処理の中で待っていたためにアプリ全体が固まった（ANR）記録があった
     */
    private val vlcWorker = java.util.concurrent.Executors.newCachedThreadPool { r ->
        // 1 本ごとに別のスレッドで止める（1 つが終わらなくても、ほかのものは止められるように）
        Thread(r, "vlc-retire").apply { isDaemon = true }
    }

    /**
     * 今の MediaPlayer を片付けて、新しいものに取り替える（再生を終えるとき）。
     * 古いものは、画面の処理の中で映像の出し先から外し、止める・片付けるのは裏で行う。
     * 止めている間に画面から再生位置などを聞くと、VLC の中の鍵を待って同じように固まるので、以後は新しいものだけを使う
     */
    private fun retirePlayer(replace: Boolean = true) {
        val old = player
        old.setEventListener(null)
        // 止め終わるまでの間（終わらないこともある）に、古い曲・動画の音が新しいものと重ならないように
        runCatching { old.setVolume(0) }
        runCatching { old.pause() }
        runCatching { old.detachViews() }
        runCatching { if (old.vlcVout.areViewsAttached()) old.vlcVout.detachViews() }
        // エンジンごと作り直すときは、新しいものはそこで作る
        if (replace) {
            newPlayer()
            // 映像を出している画面（動画の画面・自由な小窓）に、新しいものへつなぎ直してもらう
            dispatch { it.onPlayerReplaced() }
        }
        lastRetire = vlcWorker.submit(Runnable {
            runCatching { old.stop() }
            runCatching { old.release() }
        })
    }

    /** いちばん最近の、古い MediaPlayer を止める処理（終わったかを確かめるため） */
    @Volatile
    private var lastRetire: java.util.concurrent.Future<*>? = null

    /**
     * 古い MediaPlayer が止まるのを少しだけ待つ（裏のスレッドで呼ぶ）。
     * テレビなどはハードウェアのデコーダーを同時に 1 つしか使えないことが多く、
     * 古いものが使ったままだと、次の動画がソフトウェアのデコードになって重くなるため。
     * 止まらないときは待ちすぎずに先へ進む
     */
    private fun awaitRetire() {
        runCatching { lastRetire?.get(RETIRE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    /**
     * 設定（字幕の見た目など）が変わっていたら、エンジンを作り直す。
     * 新しく再生を始める直前、動画の画面につなぐ前に呼ぶ。
     */
    fun ensureEngineUpToDate() {
        if (videoUiAttached || !engineOutdated()) return
        rebuildEngine()
    }

    fun engineOutdated() = AppSettings.vlcOptions(this) != engineOptions

    private fun rebuildEngine() {
        savePosition()
        stopRendererDiscovery()
        renderer?.release()
        renderer = null
        // 古い MediaPlayer は裏で止めて片付ける（retirePlayer）。古い本体は VlcEngine が新しいものを作ったあとに片付ける
        retirePlayer(replace = false)
        createEngine()
        dispatch { it.onPlayerReplaced() }
    }

    /** エンジンを作り直したあとに、同じ動画を同じ位置から開き直すための記録（位置・再生中だったか） */
    private var pendingReplay: Pair<Long, Boolean>? = null

    /**
     * 再生中の動画はそのままに、設定（字幕の見た目など）が変わっていたらエンジンを作り直す。
     * 動画の画面につなぐ前に呼び、つないだあとで [replayAfterEngineChange] を呼ぶ。作り直したら true
     */
    fun recreateEngineKeepingItem(): Boolean {
        // キャスト中は作り直さない（キャストが切れてしまうので）
        if (currentItem == null || videoUiAttached || renderer != null || !engineOutdated()) return false
        pendingReplay = reloadPosition() to isPlaying
        rebuildEngine()
        return true
    }

    fun replayAfterEngineChange() {
        val (t, playing) = pendingReplay ?: return
        pendingReplay = null
        reopenCurrent(t, paused = !playing, "設定が変わったので")
    }

    /** VLC からの質問（ログイン・証明書の確認など）を表示する画面を登録する */
    fun setDialogCallbacks(callbacks: Dialog.Callbacks?) {
        dialogCallbacks = callbacks
        Dialog.setCallbacks(libVLC, callbacks)
    }

    fun addListener(l: Listener) {
        if (l !in listeners) listeners += l
    }

    fun removeListener(l: Listener) {
        listeners -= l
    }

    /** [timeMs] は TimeChanged で届いた再生位置（ほかの知らせでは null） */
    private fun dispatch(timeMs: Long? = null, action: (Listener) -> Unit) {
        listeners.toList().forEach(action)
        // 画面に知らせることがあったら、「今再生しているもの」も新しくする
        publishNowPlaying(timeMs)
    }

    /**
     * 画面が見る「今再生しているもの」を新しくする（同じ中身なら StateFlow は知らせない）。
     * 再生位置は TimeChanged の値（[timeMs]）か、読み直したとき（[refreshNowPlaying]）だけ新しくする。
     * シークの直後にほかの知らせ（Buffering など）でまだ古い位置を読んで、シークバーを戻さないように
     */
    private fun publishNowPlaying(timeMs: Long? = null) {
        if (!::player.isInitialized) return
        val item = currentItem
        _nowPlaying.value = item?.let {
            val prev = _nowPlaying.value
            val pos = timeMs ?: prev?.takeIf { p -> p.item == it && !preparing }?.positionMs ?: position
            NowPlaying(
                it, displayTitle(), displaySubtitle(), isPlaying, pos, lengthMs, meta?.art,
                shuffle, repeat, rate, sleepAt, sleepAtEnd, hasNext(),
            )
        }
    }

    /** 画面に戻ってきたときなど：今の再生位置・状態を読み直して「今再生しているもの」を新しくする */
    fun refreshNowPlaying() = publishNowPlaying(position)

    private fun prefs() = getSharedPreferences("player", MODE_PRIVATE)

    // ---------- 読み込みと再生 ----------

    /** 新しいプレイリストで再生を始める（[paused] なら一時停止した状態で用意だけする） */
    fun load(
        newItems: List<PlaylistItem>, startIndex: Int, shuffled: Boolean,
        paused: Boolean = false, advance: Boolean = true, presetOrder: List<Int>? = null,
    ) {
        if (startIndex !in newItems.indices) return
        savePosition()
        autoAdvance = advance
        sleep.resetAtEnd()
        errorStreak = 0
        items = newItems
        index = startIndex
        shuffle = shuffled
        hasQueue = true
        buildOrder()
        // 前回の続きを読み込み直すときは、並べ替えた順番もそのまま戻す
        if (presetOrder != null && presetOrder.size == newItems.size) {
            order = presetOrder
            orderPos = QueueRules.positionOf(order, index)
        }
        ensureEngineUpToDate()
        // 画面から切り離されても動き続けるように「開始済み」のサービスにしておく
        startService(Intent(this, PlaybackService::class.java))
        playCurrent(startPositionOf(newItems[startIndex]), paused)
        // 画面が表示されている今のうちに常駐を始める（再生開始を待つと、その前に画面を離れた場合に始められない）
        startForegroundIfNeeded()
        if (paused) scheduleIdleStop()
        dispatch { it.onModesChanged() }
    }

    /**
     * 前回の再生キューを読み込み直す（再生サービスが OS に止められたあとなど）。
     * [videoOnly]・[audioOnly] で、前回が動画（音楽）だったときだけに限る。読み込めたら true。
     * [saved] は裏のスレッドで読んでおいたもの（省くとここでファイルを読む）
     */
    fun restoreLastSession(
        play: Boolean, videoOnly: Boolean = false, audioOnly: Boolean = false, evenIfStopped: Boolean = false,
        saved: LastSession.Saved? = LastSession.load(this),
    ): Boolean {
        if (currentItem != null) return true
        val s = saved ?: return false
        // わざと終わらせた再生は、画面に戻っただけでは元に戻さない（ボタンで再生を頼まれたときは戻す）
        if (!s.restorable(videoOnly = videoOnly, audioOnly = audioOnly, evenIfStopped = evenIfStopped)) return false
        // DVD（ISO）は、メニューからではなく見ていたタイトル（話）の続きから
        resumeDiscOnce = true
        PlaybackLog.add("前回の続きを読み込み直す：${s.current?.title}")
        load(s.items, s.index, s.shuffle, paused = !play, advance = s.advance, presetOrder = s.order)
        return currentItem != null
    }

    /**
     * 今の曲・動画を開いて再生を始める。
     * ファイルを開く・ログイン情報を読むなどの時間がかかる準備は裏で行い、終わってから VLC に渡す
     * （準備中のシーク・一時停止は [preparingStart]・[preparingPaused] に反映される）
     */
    /**
     * 同じ曲・動画を同じ位置から開き直す（設定の反映・映像を出し直す・キャスト・デコードの切り替え・字幕の文字コード）。
     * 開き直しはここだけを通す。DVD（ISO）は、見ていたタイトル（話）の続きから始める
     * （1.0.160 までは、ここを通らずに開き直していたので、DVD のメニューや本編の頭・別の話の途中に戻っていた）
     */
    private fun reopenCurrent(startMs: Long, paused: Boolean, why: String) {
        val item = currentItem ?: return
        if (item.isDiscImage) {
            if (preparing) {
                // 準備中に開き直す：今の準備が「続きのタイトルから」なら、それを引き継ぐ
                if (resumeDiscGen == playGeneration) resumeDiscOnce = true
            } else if (!isInDiscMenu()) {
                val title = currentTitle()
                if (title > 0) {
                    resume.saveTitle(item.key, title)
                    resumeDiscOnce = true
                }
            }
        }
        PlaybackLog.add("開き直す（$why）：${PlaybackLog.time(startMs)}" + if (resumeDiscOnce) "・見ていたタイトルの続きから" else "")
        playCurrent(startMs, paused)
    }

    private fun playCurrent(startMs: Long, paused: Boolean) {
        val item = currentItem ?: return
        val gen = ++playGeneration
        // 前回の続きとして開くのは、読み込み直した最初の 1 回だけ
        resumeDiscGen = if (resumeDiscOnce) gen else -1
        resumeDiscOnce = false
        preparing = true
        preparingStart = startMs.coerceAtLeast(0)
        preparingPaused = paused
        // 前の曲・動画は止めておく（準備の間に終わって次へ進んだり、違う曲の位置として記録したりしないように）。
        // 止めるのは裏で、MediaPlayer ごと取り替えて行う（テレビなどで止める処理が終わらず、画面が固まらないように）
        if (player.hasMedia()) retirePlayer()
        closeFd()
        lengthMs = 0
        meta = null
        videoTrackDisabled = false
        startedWithoutVideo = false
        errorHandled = false
        lastError = null
        // A-B リピートは解除する。前に A-B リピートをしていたファイルなら、その区間を戻す（区間の外から始まるときは A から）
        preparingStart = abRepeat.onItemOpened(item.key, preparingStart)
        // 動画は、その動画で変えた速度に戻す（覚えていなければ 1 倍）。曲は直前の曲の速度のまま
        rate = if (item.isAudio) musicRate else perVideo.speed(item.key) ?: 1f

        // 履歴は動画だけ（音楽を聴くと動画の履歴が押し出されてしまうので）
        if (!item.isAudio) auxScope.launch(Dispatchers.IO) { history.add(item) }
        LastSession.save(this, items, index, shuffle, order, autoAdvance)
        loadMeta(item, gen)
        updateSession()
        dispatch { it.onItemChanged() }

        scope.launch {
            val source = withContext(Dispatchers.IO) {
                awaitRetire()
                openSource(item)
            }
            if (gen != playGeneration) {
                // 準備している間に別の曲・動画に変わった（止められた）
                (source as? Source.Fd)?.let { runCatching { it.pfd.close() } }
                return@launch
            }
            startMedia(item, gen, source)
        }
    }

    /** ファイルを開く準備（裏のスレッドで呼ぶ） */
    private fun openSource(item: PlaylistItem): Source {
        val path = item.path
        return try {
            when {
                path != null && File(path).canRead() -> Source.Local(path)
                // 登録したサーバーなら、ログイン情報を渡す（パスワードを元に戻すのは重い）
                item.isNetwork -> Source.Network(ServerStore(this).optionsFor(item.uri))
                else -> Source.Fd(contentResolver.openFileDescriptor(item.uri, "r") ?: throw FileNotFoundException())
            }
        } catch (e: Exception) {
            // 理由の手がかりを残す（画面に出すのは短い理由だけなので）
            PlaybackLog.add("開けなかった：${item.title}（${e.javaClass.simpleName}: ${e.message}）")
            Source.Failed(openErrorReason(item, e))
        }
    }

    /** VLC に渡した時刻（再生の記録に、開いてからの時間を残すため） */
    private var openedAt = 0L

    /** 開いてから最初の「再生」が来たか（記録で、開くまでの時間とトラックのまとめを残すのは最初の 1 回だけ） */
    private var playedSinceOpen = false

    /** 開いたものの再生の統計（コマ落ちなど）を、まだ記録に残していないか */
    private var statsPending = false

    /** 今の曲・動画をハードウェアでデコードしているか（記録用） */
    private var hwDecoding = false

    /** 準備ができた曲・動画を VLC に渡して再生を始める */
    private fun startMedia(item: PlaylistItem, gen: Int, source: Source) {
        preparing = false
        // 前の曲・動画の統計を、新しいものに置き換える前に残す（次へ進んだ・選び直したとき）
        logPlaybackStats()
        openedAt = android.os.SystemClock.elapsedRealtime()
        playedSinceOpen = false
        handler.removeCallbacks(trackSummaryTask)
        val startMs = preparingStart
        val paused = preparingPaused
        val media = try {
            when (source) {
                is Source.Local -> Media(libVLC, source.path)
                is Source.Network -> Media(libVLC, item.uri).also { m -> source.options.forEach { m.addOption(it) } }
                is Source.Fd -> {
                    openFd = source.pfd
                    Media(libVLC, source.pfd.fileDescriptor)
                }
                is Source.Failed -> {
                    onPlaybackError(source.reason)
                    updateSession()
                    return
                }
            }
        } catch (e: Exception) {
            PlaybackLog.add("VLC に渡せなかった：${item.title}（${e.javaClass.simpleName}: ${e.message}）")
            onPlaybackError(REASON_UNREADABLE)
            updateSession()
            return
        }
        val hw = hwDecodingFor(item)
        hwDecoding = hw
        media.setHWDecoderEnabled(hw, false)
        PlaybackLog.add("開く：${item.title}（${if (item.isNetwork) "ネットワーク" else "端末"}、${if (hw) "ハードウェア" else "ソフトウェア"}デコード、${PlaybackLog.time(startMs)} から${if (paused) "、一時停止" else ""}）")
        // MPEG-2・AVCHD などのインターレースの映像は、ハードウェアデコードの「画面に直接描く」モードだと
        // VLC の横縞を消す処理（インターレース解除）が効かず、動きのある場面で縞が出る。
        // これらの形式だけは、デコードはハードウェアのまま、絵を VLC に渡して横縞を消してから描く（VLC for Android の「デコードのみ」と同じ）
        if (hw && !item.isAudio && AppSettings.deinterlace(this) != "0" &&
            MediaFiles.isLikelyInterlacedName(item.path ?: item.uri.lastPathSegment ?: item.title)
        ) {
            media.addOption(":no-mediacodec-dr")
        }
        if (!item.isAudio) {
            // 日本語の音声があれば最初から日本語に（あとで切り替えると音が途切れるので。字幕を消すのは TrackSelector）。
            // DVD でも dvdnav が音声の言語の好みとして使う
            media.addOption(":audio-language=ja")
        }
        if (item.isNetwork) {
            media.addOption(":network-caching=${AppSettings.networkCachingMs(this)}")
            // NAS などでは隣の字幕ファイルをアプリが探せないので、VLC に探してもらう
            if (!item.isAudio) media.addOption(":sub-autodetect-file")
        }
        if (item.isDiscImage) {
            // Blu-ray のメニュー（多くは Java で動く）は Android では動かないので出さない
            media.addOption(":no-bluray-menu")
            // 映像が出るまでの待ちを減らす（先読みの長さ。端末内の ISO は読みが速いので短くてよい）
            if (!item.isNetwork) {
                media.addOption(":dvdnav-caching=300")
                media.addOption(":disc-caching=300")
            }
            // 前回の続き（アプリが OS に終了させられたあとなど）は、メニューからではなく、見ていたタイトル（話）の続きから
            val resumeTitle = if (resumeDiscGen == gen && startMs > 0) resume.getTitle(item.key).takeIf { it > 0 } else null
            val startInMenu = AppSettings.dvdMenuStart(this) && resumeTitle == null
            // メニューから始めないときは DVD もメニューを出さない（本編は DiscController が選ぶ。メニューは再生画面の︙から開ける）
            if (!startInMenu) media.addOption(":no-dvdnav-menu")
            disc.prepare(gen, startInMenu, startMs, resumeTitle)
            PlaybackLog.add(
                "DVD の始め方：" + when {
                    resumeTitle != null -> "前回の続き（タイトル $resumeTitle の ${PlaybackLog.time(startMs)}）"
                    startInMenu -> "メニューから"
                    else -> "本編から（${PlaybackLog.time(startMs)}）"
                },
            )
        } else if (startMs > 0) {
            media.addOption(":start-time=${startMs / 1000.0}")
        }
        if (paused) media.addOption(":start-paused")
        // 準備している間に画面を離れた・戻ってきた場合もあるので、映像を出すかどうかは今の状態で決める
        videoTrackDisabled = false
        startedWithoutVideo = false
        if (!item.isAudio && !videoUiAttached && renderer == null) {
            media.addOption(":no-video")
            videoTrackDisabled = true
            startedWithoutVideo = true
        }
        player.setMedia(media)
        media.release()
        player.play()

        loadSubtitles(item, gen)
        updateSession()
    }

    /** ファイルを開けなかった理由 */
    private fun openErrorReason(item: PlaylistItem, e: Exception?): String {
        val path = item.path
        return when {
            // ネットワークのものがここで失敗するのは、つなぐ前（ログイン情報を読むところ）なので、接続の問題ではない
            item.isNetwork -> REASON_UNREADABLE
            path != null && !File(path).exists() -> REASON_MISSING
            // ほかのアプリから開いたもの（履歴など）は、渡されたときの読む許可が切れている
            e is SecurityException -> REASON_NO_PERMISSION
            path != null -> REASON_UNREADABLE
            e is FileNotFoundException -> REASON_MISSING
            else -> REASON_UNREADABLE
        }
    }

    /** VLC が再生できなかった理由（開けたあとでのエラー） */
    private fun playErrorReason(item: PlaylistItem?): String {
        val path = item?.path
        return when {
            item == null -> REASON_FORMAT
            item.isNetwork -> REASON_NETWORK
            // SD カードが抜かれた・再生中に消されたなど
            path != null && !File(path).exists() -> REASON_MISSING
            else -> REASON_FORMAT
        }
    }

    private fun closeFd() {
        runCatching { openFd?.close() }
        openFd = null
    }

    fun togglePlay() {
        if (isPlaying) pause() else play()
    }

    /** [why] は記録に書く、ユーザーの操作でないときの理由（電話が終わった など） */
    fun play(why: String? = null) {
        // 再生したこと自体は VLC の知らせ（onPlayerEvent の「再生（… から）」）で残るので、ここでは理由だけ
        if (why != null && currentItem != null) PlaybackLog.add("再生する理由：$why")
        when {
            currentItem == null -> {}
            // 再生できなかった曲・動画は、開き直してもう一度試す
            lastError != null -> retry()
            // 準備中：準備が終わったら再生を始める（今の VLC には前の曲が残っているので触らない）
            preparing -> {
                preparingPaused = false
                publishNowPlaying()
            }
            else -> player.play()
        }
    }

    /** [why] は記録に書く、ユーザーの操作でないときの理由（イヤホンが外れた など） */
    fun pause(why: String? = null) {
        // 止めたこと自体は VLC の知らせ（onPlayerEvent の「一時停止（…）」）で残るので、ここでは理由だけ
        if (why != null && currentItem != null) PlaybackLog.add("一時停止する理由：$why")
        if (preparing) {
            preparingPaused = true
            publishNowPlaying()
        }
        player.pause()
    }

    /** 再生できなかった曲・動画を、もう一度開き直す（続きから再生する位置があればそこから） */
    fun retry() {
        val item = currentItem ?: return
        errorStreak = 0
        playCurrent(startPositionOf(item), paused = false)
    }

    fun seekTo(ms: Long) {
        val max = if (lengthMs > 0) lengthMs else Long.MAX_VALUE
        if (preparing) {
            // 準備が終わったら、この位置から始める
            preparingStart = ms.coerceIn(0, max)
            publishNowPlaying()
            return
        }
        val from = player.time.coerceAtLeast(0)
        player.setTime(ms.coerceIn(0, max))
        noteSeek(from, ms.coerceIn(0, max))
        updateSession()
    }

    /** シークの記録：つまみを動かしている間の細かい動きは書かず、止まってから「どこからどこへ」を 1 行で */
    private var seekFrom: Long? = null
    private var seekTarget = 0L
    private val seekLogTask = Runnable {
        val from = seekFrom ?: return@Runnable
        seekFrom = null
        PlaybackLog.add("シーク：${PlaybackLog.time(from)} → ${PlaybackLog.time(seekTarget)}")
    }

    private fun noteSeek(from: Long, target: Long) {
        if (seekFrom == null) seekFrom = from
        seekTarget = target
        handler.removeCallbacks(seekLogTask)
        handler.postDelayed(seekLogTask, SEEK_LOG_DELAY_MS)
    }

    fun seekBy(deltaMs: Long) = seekTo(reloadPosition() + deltaMs)

    /** 再生速度を変える。[remember] が false（長押しの 2 倍速）のときは、動画ごとの速度として覚えない */
    fun setPlaybackRate(r: Float, remember: Boolean = true) {
        if (r != rate) PlaybackLog.add("速度：${formatRate(rate)} → ${formatRate(r)}" + if (remember) "" else "（長押しの間だけ）")
        rate = r
        player.rate = r
        if (remember) currentItem?.let { item -> if (item.isAudio) musicRate = r else perVideo.setSpeed(item.key, r) }
        updateSession()
        publishNowPlaying()
    }

    /**
     * 動画画面が裏に回ったとき：一時停止して映像を止めておく。
     * 読み込んだままにしておくので、戻ってきたときに選んだ字幕・音声トラックやずれの調整がそのまま残る
     */
    fun park() {
        if (currentItem == null) return
        // 電話などで一時停止していた場合も、画面を離れたら勝手に再開しない
        pausedByFocus = false
        if (preparing) {
            preparingPaused = true
            publishNowPlaying()
        }
        if (player.isPlaying) player.pause()
        savePosition()
        setVideoEnabled(false)
        updateSession()
    }

    /** 動画の画面に戻ってきたとき：止めていた映像を戻す */
    fun restoreVideo() {
        if (currentItem == null || currentItem?.isAudio == true) return
        // 準備中：準備が終わったときに、画面があれば映像も出す
        if (preparing) return
        if (startedWithoutVideo) {
            // 映像なしで開いた動画は、同じ位置から開き直して映像を出す
            val t = player.time.coerceAtLeast(0)
            reopenCurrent(t, paused = !player.isPlaying, "映像なしで開いた動画に映像を出す")
            return
        }
        if (!videoTrackDisabled) return
        setVideoEnabled(true)
        // 同じ位置へ移動し直す。一時停止中でも今の場面が表示されるように、また再生中でもすぐ映るように。
        // 映像を途中から出し直すと、VLC は次の「区切りの場面」（キーフレーム）が来るまで映像を捨てる
        // （packetizer/h264.c）ので、移動し直さないと数秒映らないことがある
        player.setTime(player.time.coerceAtLeast(0))
    }

    /** 再生を終了して通知も消す（[byUser] は、わざと終わらせたか。しばらく放っておいて終わったときは false） */
    fun stopPlayback(byUser: Boolean = true) {
        if (currentItem != null) PlaybackLog.add(if (byUser) "再生を終える" else "一時停止のまま時間がたったので終える")
        logPlaybackStats()
        handler.removeCallbacks(trackSummaryTask)
        savePosition()
        if (byUser && currentItem != null) LastSession.markStopped(this)
        // 準備中の曲・動画があれば、その結果は使わない
        playGeneration++
        preparing = false
        lastError = null
        // 止めるのは裏で（終わらなくても画面が固まらないように）。キャスト先は新しいものには引き継がない
        val oldRenderer = renderer
        renderer = null
        retirePlayer()
        oldRenderer?.release()
        items = emptyList()
        order = emptyList()
        index = 0
        hasQueue = false
        lengthMs = 0
        meta = null
        cancelSleepTimer()
        abandonFocus()
        releaseWifiLock()
        handler.removeCallbacks(saveTask)
        handler.removeCallbacks(idleStopTask)
        session.isActive = false
        lastMetaKey = null
        lastNotifiedPlaying = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        foreground = false
        notificationShown = false
        dispatch { it.onPlaybackStopped() }
        stopSelf()
    }

    // ---------- 再生順（シャッフル・リピート）。決め方は QueueRules（テストできる部分） ----------

    private fun buildOrder() {
        order = QueueRules.buildOrder(items.size, index, shuffle)
        orderPos = QueueRules.positionOf(order, index)
    }

    fun playAt(pos: Int) {
        if (pos !in order.indices) return
        savePosition()
        orderPos = pos
        index = order[pos]
        playCurrent(startPositionOf(items[index]), false)
    }

    // ---------- 再生キューの編集 ----------

    /** 再生キューに加える（[next] なら今の曲・動画の次に、そうでなければ最後に） */
    fun enqueue(added: List<PlaylistItem>, next: Boolean) {
        if (added.isEmpty() || currentItem == null) return
        // わざわざ加えたのだから、終わったら次へ進む
        autoAdvance = true
        val start = items.size
        items = items + added
        order = QueueRules.enqueue(order, orderPos, start, added.size, next)
        queueChanged()
    }

    /** 再生キューから外す（今再生しているものは外せない） */
    fun removeFromQueue(pos: Int) {
        if (pos !in order.indices || pos == orderPos) return
        val removed = order[pos]
        items = items.filterIndexed { i, _ -> i != removed }
        order = QueueRules.remove(order, pos)
        if (index > removed) index--
        queueChanged()
    }

    /** 再生キューの順番を入れ替える */
    fun moveInQueue(from: Int, to: Int) {
        if (from !in order.indices || to !in order.indices || from == to) return
        order = QueueRules.move(order, from, to)
        queueChanged()
    }

    private fun queueChanged() {
        orderPos = QueueRules.positionOf(order, index)
        LastSession.save(this, items, index, shuffle, order, autoAdvance)
        dispatch { it.onModesChanged() }
    }

    fun hasNext() = QueueRules.hasNext(order, orderPos, repeat, items.size)

    fun next() {
        PlaybackLog.add("次へ")
        val step = QueueRules.next(order, orderPos, index, items.size, repeat, shuffle) ?: return
        order = step.order
        playAt(step.orderPos)
    }

    fun previous() {
        PlaybackLog.add("前へ")
        val pos = QueueRules.previous(order, orderPos, player.time, repeat)
        if (pos == null) seekTo(0) else playAt(pos)
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        PlaybackLog.add("シャッフル：${if (shuffle) "オン" else "オフ"}")
        buildOrder()
        dispatch { it.onModesChanged() }
    }

    fun cycleRepeat() {
        repeat = Repeat.entries[(repeat.ordinal + 1) % Repeat.entries.size]
        prefs().edit { putString("repeat", repeat.name) }
        PlaybackLog.add("くり返し：$repeat")
        dispatch { it.onModesChanged() }
    }

    /**
     * 再生したものが「プレイリスト」（.m3u の URL など）だった場合、中身の曲・動画に置き換えて再生する。
     * 置き換えた場合は true
     */
    private fun expandSubItems(): Boolean {
        if (lengthMs > 0) return false
        val media = player.media ?: return false
        val list = media.subItems()
        try {
            val n = list.count
            if (n == 0) return false
            val subs = (0 until n).map { i ->
                val m = list.getMediaAt(i)
                val uri = m.uri
                val title = m.getMeta(IMedia.Meta.Title)?.takeIf { it.isNotBlank() }
                    ?: uri.lastPathSegment ?: uri.toString()
                m.release()
                PlaylistItem(uri, title)
            }
            items = items.take(index) + subs + items.drop(index + 1)
            buildOrder()
            playCurrent(0, false)
            dispatch { it.onModesChanged() }
            return true
        } finally {
            list.release()
            media.release()
        }
    }

    private fun onEnded() {
        // 再生エラーで次へ進む処理を済ませている
        if (errorHandled) return
        if (expandSubItems()) return
        currentItem?.let { resume.clear(it.key) }
        if (sleep.consumeAtEnd()) {
            // スリープタイマー「この曲の終わりまで」
            stopPlayback()
            return
        }
        when (QueueRules.onEnded(repeat, hasNext(), autoAdvance, currentItem?.isAudio == true)) {
            QueueRules.EndAction.REPEAT_ONE -> playCurrent(0, false)
            QueueRules.EndAction.NEXT -> next()
            QueueRules.EndAction.STOP -> stopPlayback()
        }
    }

    // ---------- キャスト（Chromecast など） ----------

    /** いまキャストしている先（null ならこの端末で再生） */
    var renderer: RendererItem? = null
        private set
    /** 見つかったキャスト先（名前 → 機器） */
    val renderers = linkedMapOf<String, RendererItem>()
    private val rendererDiscoverers = mutableListOf<RendererDiscoverer>()
    private var castMulticast: WifiManager.MulticastLock? = null

    /** 同じネットワークのキャスト先を探し始める（キャストのメニューを開いている間） */
    fun startRendererDiscovery() {
        if (rendererDiscoverers.isNotEmpty()) return
        castMulticast = runCatching {
            applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("VideoPlayerCast").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.getOrNull()
        val descriptions = runCatching { RendererDiscoverer.list(libVLC) }.getOrNull() ?: return
        descriptions.forEach { d ->
            val rd = RendererDiscoverer(libVLC, d.name)
            rd.setEventListener(object : RendererDiscoverer.EventListener {
                override fun onEvent(event: RendererDiscoverer.Event) {
                    val item = event.item ?: return
                    when (event.type) {
                        RendererDiscoverer.Event.ItemAdded -> if (!renderers.containsKey(item.name)) {
                            // イベントが終わると解放されるので、自分でも保持しておく
                            item.retain()
                            renderers[item.name] = item
                            dispatch { it.onRenderersChanged() }
                        }
                        RendererDiscoverer.Event.ItemDeleted -> {
                            renderers.remove(item.name)?.release()
                            dispatch { it.onRenderersChanged() }
                        }
                    }
                }
            })
            if (rd.start()) rendererDiscoverers += rd else rd.release()
        }
    }

    fun stopRendererDiscovery() {
        rendererDiscoverers.forEach {
            it.stop()
            it.release()
        }
        rendererDiscoverers.clear()
        renderers.values.forEach { it.release() }
        renderers.clear()
        runCatching { castMulticast?.release() }
        castMulticast = null
    }

    /** キャスト先を切り替える（null でこの端末に戻す）。再生中なら同じ位置から再生し直す */
    fun castTo(item: RendererItem?) {
        if (item == renderer) return
        val active = currentItem != null
        val position = reloadPosition()
        savePosition()
        renderer?.release()
        renderer = item?.also { it.retain() }
        player.setRenderer(item)
        if (active) {
            reopenCurrent(position, false, if (item == null) "キャストをやめた" else "キャストを始めた")
        }
        dispatch { it.onModesChanged() }
    }

    // ---------- デコード（動画ごとの切り替え） ----------

    /** 動画ごとに「ハードウェア／ソフトウェア」を切り替えたもの（アプリを閉じるまで覚えておく） */
    private val hwOverrides = mutableMapOf<String, Boolean>()

    fun hwDecodingFor(item: PlaylistItem): Boolean =
        hwOverrides[item.key] ?: (AppSettings.hwDecoding(this) && !MediaFiles.prefersSoftwareDecoding(item.path ?: item.uri.lastPathSegment ?: item.title))

    /** 今の動画のデコード方法を切り替えて、同じ位置から開き直す */
    fun toggleHwDecoding(): Boolean {
        val item = currentItem ?: return false
        val hw = !hwDecodingFor(item)
        hwOverrides[item.key] = hw
        val t = reloadPosition()
        val wasPlaying = isPlaying
        reopenCurrent(t, paused = !wasPlaying, if (hw) "ハードウェアデコードにした" else "ソフトウェアデコードにした")
        return hw
    }

    // ---------- A-B リピート（AbRepeater.kt） ----------

    private lateinit var abRepeat: AbRepeater

    val abA: Long get() = abRepeat.range.a
    val abB: Long get() = abRepeat.range.b

    /** ファイルを開いたときに、覚えていた A-B リピートを戻したお知らせ（画面が一度だけ受け取って出す） */
    fun takeAbRestoredMessage(): String? = abRepeat.takeRestoredMessage()

    /** A を今の位置にする。B より後になったら B は外す。結果を文章で返す */
    fun setAbA(): String = abRepeat.setA()

    /** B を今の位置にして、A に戻ってくり返しを始める。A が無い・A より前なら設定しない。結果を文章で返す */
    fun setAbB(): String = abRepeat.setB()

    /** A か B を少しずらす（[deltaMs] がマイナスなら前へ）。ずらせないときは null */
    fun nudgeAb(isA: Boolean, deltaMs: Long): String? = abRepeat.nudge(isA, deltaMs)

    fun clearAb() = abRepeat.clear()

    /** メニューのマス目に出す短い表示（「1:23〜2:45」「A 1:23」）。使っていなければ null */
    fun abLabel(): String? = abRepeat.label()

    // ---------- 音量（100% を超えるブースト） ----------

    /** VLC 側の音量（100 が標準、最大 200） */
    var volume = 100
        private set

    fun setBoostVolume(v: Int) {
        volume = v.coerceIn(0, if (AppSettings.audioBoost(this)) 200 else 100)
        player.setVolume(volume)
    }

    // ---------- チャプター ----------

    fun chapters(): Array<MediaPlayer.Chapter> = runCatching { player.getChapters(-1) }.getOrNull() ?: emptyArray()

    // ---------- DVD・Blu-ray のディスクイメージ（ISO） ----------
    // 段取りは DiscController、判断は DiscRules（テストできる部分）

    private val disc = DiscController(handler, object : DiscController.Host {
        override val generation: Int get() = playGeneration
        override val isDiscItem: Boolean get() = currentItem?.isDiscImage == true
        override val startedWithoutVideo: Boolean get() = this@PlaybackService.startedWithoutVideo
        override val videoTracksCount: Int get() = this@PlaybackService.videoTracksCount
        override fun vlcTitles(): Array<MediaPlayer.Title> = runCatching { player.titles }.getOrNull() ?: emptyArray()
        override fun vlcTitle(): Int = runCatching { player.title }.getOrDefault(-1)
        override fun setVlcTitle(index: Int) {
            runCatching { player.title = index }
        }
        override fun vlcNavigate(direction: Int) {
            runCatching { player.navigate(direction) }
        }
        override fun hasMedia(): Boolean = player.hasMedia()
        override fun setVlcTime(ms: Long) {
            player.setTime(ms)
        }
        override fun onTitleChanged() = dispatch { it.onModesChanged() }
        override fun onPlayingContent() = tracks.schedule()
    })

    /** DVD・Blu-ray のタイトル（本編・特典映像・メニューなど） */
    fun titles(): Array<MediaPlayer.Title> = disc.titles()

    fun currentTitle(): Int = disc.currentTitle()

    /** 再生画面からタイトル（本編・特典・メニュー）を選ぶ */
    fun playTitle(index: Int) = disc.playTitle(index)

    /** DVD のメニューを表示しているか（今のタイトルがメニュー） */
    fun isInDiscMenu(): Boolean = disc.isInMenu()

    /** DVD のメニューのタイトル（無ければ -1） */
    fun discMenuTitle(): Int = disc.menuTitle()

    /** DVD のメニューを開く。開けなければ false */
    fun openDiscMenu(): Boolean = disc.openMenu()

    /** DVD のメニューの操作（MediaPlayer.Navigate の上・下・左・右・決定） */
    fun navigate(direction: Int) = disc.navigate(direction)

    // ---------- 音声・字幕の選び方 ----------
    // 選ぶのは TrackSelector、判断は TrackRules（テストできる部分）

    private val tracks = TrackSelector(handler, TrackChoiceStore(this), object : TrackSelector.Host {
        override fun trackTarget(): String? {
            val item = currentItem ?: return null
            return if (item.isAudio || preparing || isInDiscMenu()) null else item.key
        }
        override fun audioTracks() = this@PlaybackService.audioTracks()
        override fun spuTracks() = this@PlaybackService.spuTracks()
        override val audioTrack: Int get() = this@PlaybackService.audioTrack
        override val spuTrack: Int get() = this@PlaybackService.spuTrack
        override fun setAudioTrack(id: Int) {
            runCatching { player.setAudioTrack(id) }
        }
        override fun setSpuTrack(id: Int) {
            runCatching { player.setSpuTrack(id) }
        }
        override fun hasAddedSubtitles(key: String): Boolean = addedSubtitles[key]?.isNotEmpty() == true
    })

    /** 再生画面のメニューから音声を選ぶ */
    fun selectAudioTrack(id: Int) {
        PlaybackLog.add("手で音声を選んだ：${audioTracks().find { it.id == id }?.name ?: id}")
        tracks.selectAudio(currentItem?.key, id)
    }

    /** 再生画面のメニューから字幕を選ぶ（-1 でオフ） */
    fun selectSpuTrack(id: Int) {
        PlaybackLog.add("手で字幕を選んだ：${if (id == -1) "オフ" else spuTracks().find { it.id == id }?.name ?: id}")
        tracks.selectSpu(currentItem?.key, id)
    }

    // ---------- スリープタイマー（SleepTimer.kt） ----------

    private val sleep = SleepTimer(handler, onExpired = { pause("スリープタイマー") }, onChanged = { dispatch { it.onModesChanged() } })

    fun setSleepTimer(minutes: Int) = sleep.set(minutes)

    fun setSleepAtEnd() = sleep.setAtEnd()

    fun cancelSleepTimer() = sleep.cancel()

    // ---------- イコライザー ----------

    fun applyEqualizer() {
        val s = EqualizerPrefs.load(this)
        if (!s.enabled) {
            player.setEqualizer(null)
            return
        }
        val eq = MediaPlayer.Equalizer.create()
        eq.setPreAmp(s.preamp)
        s.bands.forEachIndexed { i, v -> eq.setAmp(i, v) }
        player.setEqualizer(eq)
    }

    // ---------- プレイヤーのイベント ----------

    private val saveTask = object : Runnable {
        override fun run() {
            savePosition()
            // 一時停止・停止のときにも保存するので、再生中は 15 秒ごとで十分（保存のたびに設定ファイルをまるごと書き直すため）
            handler.postDelayed(this, 15_000)
        }
    }

    private fun onPlayerEvent(e: MediaPlayer.Event) {
        logEvent(e)
        // 準備中に届いた、止めた前の曲・動画の「終わった」「エラー」は無視する（次の曲まで飛ばさないように）
        if (preparing && (e.type == MediaPlayer.Event.EndReached || e.type == MediaPlayer.Event.EncounteredError)) return
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                if (!requestFocus()) {
                    // 通話中など、ほかのアプリが音を使っていて譲ってもらえなかった
                    player.pause()
                    Toast.makeText(this, "ほかのアプリが音声を使用中のため、再生できません", Toast.LENGTH_SHORT).show()
                    return
                }
                errorStreak = 0
                disc.onPlaying(playGeneration)
                tracks.schedule()
                if (player.rate != rate) player.rate = rate
                if (player.volume != volume) player.setVolume(volume)
                handler.removeCallbacks(saveTask)
                handler.post(saveTask)
                if (currentItem?.isNetwork == true) acquireWifiLock()
                handler.removeCallbacks(idleStopTask)
                updateSession()
                startForegroundIfNeeded()
            }
            MediaPlayer.Event.Paused -> {
                handler.removeCallbacks(saveTask)
                savePosition()
                releaseWifiLock()
                updateSession()
                // 一時停止してもしばらくは常駐を続ける（すぐやめると OS に止められて、通知や電話のあとの再開が効かなくなる）
                scheduleIdleStop()
            }
            MediaPlayer.Event.Stopped -> {
                handler.removeCallbacks(saveTask)
                releaseWifiLock()
                // 次の曲・動画を開く準備のために止めたとき：画面には「止まった」と伝えない（読み込み中の表示が消えないように）
                if (preparing) return
                updateSession()
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected ->
                if (e.esChangedType == IMedia.Track.Type.Audio || e.esChangedType == IMedia.Track.Type.Text) tracks.schedule()
            MediaPlayer.Event.LengthChanged -> setLength(e.lengthChanged)
            MediaPlayer.Event.TimeChanged -> {
                if (lengthMs <= 0) setLength(player.length)
                // A-B リピート：B を過ぎたら A に戻る
                abRepeat.onTime(e.timeChanged)
                dispatch(e.timeChanged) { it.onPlayerEvent(e) }
                return
            }
            MediaPlayer.Event.EndReached -> {
                // 画面側にも伝えてから次へ進む
                dispatch { it.onPlayerEvent(e) }
                onEnded()
                return
            }
            MediaPlayer.Event.EncounteredError -> {
                dispatch { it.onPlayerEvent(e) }
                onPlaybackError(playErrorReason(currentItem))
                return
            }
        }
        dispatch { it.onPlayerEvent(e) }
    }

    /**
     * 開けない・再生できないファイルは飛ばして次へ進む。
     * 次が無い（または全部だめな）ときは、画面（動画の画面）に理由を表示してもらい、表示できる画面が無ければ終了する
     */
    private fun onPlaybackError(reason: String) {
        PlaybackLog.add("再生できない：${currentItem?.title}（$reason）")
        if (errorHandled) return
        errorHandled = true
        errorStreak++
        val item = currentItem
        val gen = playGeneration
        handler.post {
            // 待っている間に別の曲・動画に変わった・止められた
            if (gen != playGeneration || currentItem != item) return@post
            val title = item?.title.orEmpty()
            // 終わったら止まる設定のときは、関係ない次の動画へ飛ばない
            if (QueueRules.skipOnError(hasNext(), errorStreak, items.size, autoAdvance, item?.isAudio == true)) {
                Toast.makeText(this, "再生できなかったため、次へ進みます：$title", Toast.LENGTH_SHORT).show()
                next()
                return@post
            }
            val error = PlaybackError(title, reason)
            lastError = error
            // すべての画面に知らせる（1 つでも表示したら、再生キューを残したまま再試行を待つ）
            val shown = listeners.toList().fold(false) { acc, l -> l.onPlaybackError(error) || acc }
            if (shown) {
                updateSession()
                // 画面を離れたまま放っておかれたら終わる
                scheduleIdleStop()
            } else {
                Toast.makeText(this, "再生できませんでした：$title\n$reason", Toast.LENGTH_LONG).show()
                stopPlayback()
            }
        }
    }

    private fun setLength(ms: Long) {
        if (ms <= 0 || ms == lengthMs) return
        lengthMs = ms
        // 履歴に長さを記録しておく（一覧で視聴位置のバーを出すため）
        currentItem?.let { item -> auxScope.launch(Dispatchers.IO) { history.updateDuration(item.key, ms) } }
        updateSession()
    }

    /** 前回の続きを読み込み直すところ（DVD をメニューからではなく、見ていたタイトルの続きから始める） */
    private var resumeDiscOnce = false
    /** 見ていたタイトルの続きから始める DVD の再生の番号（playGeneration。無ければ -1） */
    private var resumeDiscGen = -1

    /** 続きから再生する位置（設定でオフなら最初から） */
    private fun startPositionOf(item: PlaylistItem): Long =
        if (AppSettings.resume(this)) resume.get(item.key) else 0L

    fun savePosition() {
        val item = currentItem ?: return
        // 準備中は VLC に前の曲・動画が残っているので記録しない
        if (preparing) return
        val len = if (lengthMs > 0) lengthMs else player.length
        val t = player.time
        if (t < 0 || len <= 0) return
        // 普通の長さの曲は続きから再生しない（10分以上の音声＝ラジオや朗読などだけ）
        if (item.isAudio && len < 10 * 60_000L) return
        if (item.isDiscImage) {
            // DVD のメニューの中の位置は覚えない。本編などは、どのタイトル（話）かも覚える
            if (isInDiscMenu()) return
            resume.saveTitle(item.key, currentTitle())
        }
        resume.save(item.key, t, len)
    }

    /** 再生の記録（PlaybackLog）に残す出来事。TimeChanged など何度も来るものは残さない */
    private fun logEvent(e: MediaPlayer.Event) {
        fun kind(t: Int) = when (t) {
            IMedia.Track.Type.Audio -> "音声"
            IMedia.Track.Type.Video -> "映像"
            IMedia.Track.Type.Text -> "字幕"
            else -> "その他"
        }
        val position = PlaybackLog.time(runCatching { player.time }.getOrDefault(0))
        val text = when (e.type) {
            MediaPlayer.Event.Playing ->
                if (!playedSinceOpen && !preparing) {
                    playedSinceOpen = true
                    statsPending = true
                    // トラックの情報（コーデック・解像度など）は、すべてそろうまで少し待ってからまとめて残す
                    handler.removeCallbacks(trackSummaryTask)
                    handler.postDelayed(trackSummaryTask, TRACK_SUMMARY_DELAY_MS)
                    "再生（開いてから ${android.os.SystemClock.elapsedRealtime() - openedAt} ms）"
                } else {
                    "再生（$position から）"
                }
            MediaPlayer.Event.Paused -> "一時停止（$position）"
            MediaPlayer.Event.EndReached -> "最後まで再生した"
            MediaPlayer.Event.EncounteredError -> {
                // VLC はエラーの理由を Java 側に渡さない（libVLC 3 には記録を受け取る口が無い）ので、そのときの状況を残す
                val item = currentItem
                "VLC のエラー：${item?.title}（$position・" +
                    "${if (item?.isNetwork == true) "ネットワーク" else "端末"}・" +
                    "${if (hwDecoding) "ハードウェア" else "ソフトウェア"}デコード・" +
                    "形式 ${(item?.path ?: item?.uri?.lastPathSegment)?.substringAfterLast('.', "不明") ?: "不明"}・" +
                    "${if (playedSinceOpen) "再生の途中" else "再生が始まる前"}）"
            }
            MediaPlayer.Event.ESAdded -> "トラックが増えた：${kind(e.esChangedType)} ${e.esChangedID}（開いてから ${android.os.SystemClock.elapsedRealtime() - openedAt} ms）"
            // 開いた直後に、前のものの片付けとしてすべての種類で「-1（なし）」が届く。毎回 10 行ほどになり記録が埋まるので残さない
            // （再生が始まってからの「映像 -1」は、画面を離れて映像を止めたことを表すので残す）
            MediaPlayer.Event.ESDeleted ->
                if (e.esChangedID == -1) return else "トラックが消えた：${kind(e.esChangedType)} ${e.esChangedID}"
            MediaPlayer.Event.ESSelected ->
                if (e.esChangedID == -1 && !playedSinceOpen) return
                else "トラックが選ばれた：${kind(e.esChangedType)} ${e.esChangedID}"
            else -> return
        }
        // 準備中（前の曲・動画が残っている）の知らせは、そうと分かるように
        PlaybackLog.add(if (preparing) "（準備中）$text" else text)
        if (!preparing && (e.type == MediaPlayer.Event.EndReached || e.type == MediaPlayer.Event.EncounteredError)) {
            logPlaybackStats()
        }
    }

    private val trackSummaryTask = Runnable { logTrackSummary() }

    /**
     * 開いた曲・動画のトラックを 1 行にまとめて残す（コーデック・解像度・fps・チャンネル・言語）。
     * 例：「トラック：映像 h264 1920x1080 23.976fps＊／音声 mp4a 2ch 48kHz ja＊」（＊は選ばれているもの）
     */
    private fun logTrackSummary() {
        if (currentItem == null || preparing) return
        val media = player.media ?: return
        try {
            val selected = setOf(player.videoTrack, player.audioTrack, player.spuTrack)
            val parts = (0 until media.trackCount).mapNotNull { media.getTrack(it) }.map { t ->
                buildString {
                    append(
                        when (t) {
                            is IMedia.VideoTrack -> "映像"
                            is IMedia.AudioTrack -> "音声"
                            else -> if (t.type == IMedia.Track.Type.Text) "字幕" else "その他"
                        },
                    )
                    t.codec?.trim()?.takeIf { it.isNotEmpty() }?.let { append(' ').append(it) }
                    when (t) {
                        is IMedia.VideoTrack -> {
                            if (t.width > 0) append(' ').append(t.width).append('x').append(t.height)
                            if (t.frameRateNum > 0 && t.frameRateDen > 0) {
                                append(' ').append(String.format(java.util.Locale.US, "%.3f", t.frameRateNum.toDouble() / t.frameRateDen)
                                    .trimEnd('0').trimEnd('.')).append("fps")
                            }
                        }
                        is IMedia.AudioTrack -> {
                            if (t.channels > 0) append(' ').append(t.channels).append("ch")
                            if (t.rate > 0) append(' ').append(t.rate / 1000.0).append("kHz")
                        }
                    }
                    if (t.bitrate > 0) append(' ').append(t.bitrate / 1000).append("kbps")
                    t.language?.trim()?.takeIf { it.isNotEmpty() }?.let { append(' ').append(it) }
                    t.description?.trim()?.takeIf { it.isNotEmpty() }?.let { append("「").append(it).append("」") }
                    if (t.id in selected) append('＊')
                }
            }
            if (parts.isNotEmpty()) PlaybackLog.add("トラック：" + parts.joinToString("／"))
        } catch (e: Exception) {
            PlaybackLog.add("トラックの情報を読めなかった（${e.javaClass.simpleName}）")
        } finally {
            media.release()
        }
    }

    /**
     * 開いていた曲・動画の再生の統計を 1 行で残す（終わった・止めた・次へ進んだとき）。
     * 映像のコマ落ち・音の欠け・壊れたデータの数で、カクつきや音切れが起きていたかが分かる
     */
    private fun logPlaybackStats() {
        if (!statsPending) return
        statsPending = false
        val media = player.media ?: return
        try {
            val s = media.stats ?: return
            if (s.decodedVideo <= 0 && s.decodedAudio <= 0) return
            PlaybackLog.add(
                buildString {
                    append("再生の統計：")
                    if (s.decodedVideo > 0) {
                        append("映像 表示 ").append(s.displayedPictures).append("・落ちた ").append(s.lostPictures).append(" コマ／")
                    }
                    append("音声 再生 ").append(s.playedAbuffers).append("・欠けた ").append(s.lostAbuffers)
                    append("／壊れたデータ ").append(s.demuxCorrupted).append("・途切れ ").append(s.demuxDiscontinuity)
                    // VLC の数は 32 ビットなので、2 GB を超えると負の数になる。そのときは出さない
                    if (s.readBytes > 0) append("／読んだ量 ").append(s.readBytes / (1024 * 1024)).append(" MB")
                },
            )
        } catch (e: Exception) {
            PlaybackLog.add("再生の統計を読めなかった（${e.javaClass.simpleName}）")
        } finally {
            media.release()
        }
    }

    // ---------- 字幕 ----------

    /** 字幕の文字コードを手で選んだもの（動画ごと。アプリを閉じるまで覚えておく） */
    private val subtitleCharsets = mutableMapOf<String, String>()

    fun subtitleCharset(): String? = currentItem?.let { subtitleCharsets[it.key] }

    /** 隣の字幕ファイルの文字コードを選び直す（null で自動）。同じ位置から開き直して字幕を読み直す */
    fun setSubtitleCharset(name: String?) {
        val item = currentItem ?: return
        if (name == null) subtitleCharsets.remove(item.key) else subtitleCharsets[item.key] = name
        reopenCurrent(reloadPosition(), paused = !isPlaying, "字幕の文字コードを選び直した")
    }

    /** 字幕を VLC に渡す（[gen] は開いたときの番号。同じ動画を開き直した場合も、古い分は渡さない） */
    private fun loadSubtitles(item: PlaylistItem, gen: Int) {
        if (item.isAudio) return
        val manual = addedSubtitles[item.key].orEmpty().toList()
        val path = item.path
        val charset = subtitleCharsets[item.key]
        // 前の動画の NAS の字幕をまだ探し・写していたら取りやめる（テレビで「次へ」を続けて押したときに積み重ならないように）
        netSubtitleJob?.cancel()
        netSubtitleJob = auxScope.launch {
            val auto = if (path == null) emptyList() else withContext(Dispatchers.IO) {
                Subtitles.findFor(path).map { Subtitles.prepare(this@PlaybackService, it, charset) }
            }
            if (gen != playGeneration) return@launch
            (manual + auto).forEachIndexed { i, f ->
                player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(f), i == 0)
            }
            if (path == null) loadNetSubtitles(item, gen, charset, selectFirst = manual.isEmpty())
        }
    }

    /** 字幕を渡す処理（NAS の字幕を探し・写すのに時間がかかるので、次の動画を開いたら取りやめる） */
    private var netSubtitleJob: Job? = null

    /** NAS の動画で、同じ名前の字幕が見つかったか（「文字化けを直す」を出すため） */
    private val netSubtitleFound = mutableSetOf<String>()

    fun hasNetSubtitles(): Boolean = currentItem?.let { it.key in netSubtitleFound } == true

    /**
     * NAS の動画と同じフォルダにある、同じ名前の字幕（movie.srt・movie.ja.srt）を写して読み込む。
     * フォルダを読む・写すのに少し時間がかかるので、再生は先に始めておき、あとから字幕を足す
     */
    private suspend fun loadNetSubtitles(item: PlaylistItem, gen: Int, charset: String?, selectFirst: Boolean) {
        val folder = NetSubtitles.folderOf(item) ?: return
        val options = withContext(Dispatchers.IO) { ServerStore(this@PlaybackService).optionsFor(item.uri) }
        if (gen != playGeneration) return
        val entries = NetSubtitles.list(libVLC, folder, options) ?: return
        val files = entries.filterNot { it.isFolder }
        val names = Subtitles.matchNames(NetSubtitles.nameOf(item.uri), files.map { it.name }).take(NetSubtitles.AUTO_LIMIT)
        if (names.isEmpty()) return
        netSubtitleFound += item.key
        var first = selectFirst
        var loaded = 0
        for (name in names) {
            if (gen != playGeneration) return
            val entry = files.first { it.name == name }
            val file = NetSubtitles.fetch(this, folder, entry, files, options, charset) ?: continue
            if (gen != playGeneration) return
            player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), first)
            first = false
            loaded++
        }
        PlaybackLog.add("NAS の字幕を読み込んだ：${loaded}／${names.size} 件（${names.joinToString("、")}）")
    }

    fun addSubtitle(file: File) {
        val item = currentItem ?: return
        addedSubtitles.getOrPut(item.key) { mutableListOf() }.add(0, file)
        tracks.onSubtitleAdded(item.key)
        player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true)
    }

    // ---------- 曲の情報・ジャケット ----------

    private fun loadMeta(item: PlaylistItem, gen: Int) {
        // ネットワーク上のファイルは読み込みに時間がかかるので調べない
        if (item.isNetwork) return
        auxScope.launch {
            val m = withContext(Dispatchers.IO) { readMeta(item) }
            if (gen != playGeneration) return@launch
            meta = m
            updateSession()
            dispatch { it.onItemChanged() }
        }
    }

    private fun readMeta(item: PlaylistItem): TrackMeta {
        val r = MediaMetadataRetriever()
        return try {
            if (item.path != null) r.setDataSource(item.path) else r.setDataSource(this, item.uri)
            val art = if (item.isAudio) r.embeddedPicture?.let { decodeArt(it) } else null
            val tags = TagText.fixTags(
                item.path,
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
            )
            TrackMeta(
                // タグが壊れていて読めない曲は、ファイル名（以前に壊れたタグを名前として覚えた曲も直す）
                title = (tags.title ?: item.path?.takeIf { TagText.isDestroyed(item.title) }?.let { File(it).nameWithoutExtension })
                    ?.takeIf { item.isAudio && it.isNotBlank() },
                artist = tags.artist?.takeIf { it.isNotBlank() },
                album = tags.album?.takeIf { it.isNotBlank() },
                art = art,
            )
        } catch (_: Exception) {
            TrackMeta(null, null, null, null)
        } finally {
            runCatching { r.release() }
        }
    }

    /** ジャケット画像を 512px 程度に縮小して読み込む */
    private fun decodeArt(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** 画面に表示するタイトル（曲なら埋め込みのタイトルを優先） */
    fun displayTitle(): String = meta?.title ?: currentItem?.title.orEmpty()

    fun displaySubtitle(): String = listOfNotNull(meta?.artist, meta?.album).joinToString(" · ")

    // ---------- 音声フォーカス・イヤホン ----------

    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        hasFocus = false
                        pause("ほかのアプリが音を使い始めた")
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        // 通話中にうっかり再生しても、もう一度フォーカスを求めて断られるようにする
                        hasFocus = false
                        if (isPlaying) {
                            pausedByFocus = true
                            pause("電話などで一時的に")
                        }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        hasFocus = true
                        if (pausedByFocus) {
                            pausedByFocus = false
                            play("電話などが終わった")
                        }
                    }
                }
            }
            .build()
    }

    /** 音声フォーカスを求める。もらえなかったら false */
    private fun requestFocus(): Boolean {
        if (!hasFocus) {
            hasFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        return hasFocus
    }

    private fun abandonFocus() {
        audioManager.abandonAudioFocusRequest(focusRequest)
        hasFocus = false
    }

    // ---------- Wi-Fi（画面が消えていてもネットワーク再生が途切れないように） ----------

    private fun acquireWifiLock() {
        val lock = wifiLock ?: runCatching {
            @Suppress("DEPRECATION")
            applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VideoPlayerStream")
                .apply { setReferenceCounted(false) }
        }.getOrNull()?.also { wifiLock = it } ?: return
        runCatching { if (!lock.isHeld) lock.acquire() }
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
    }

    /** イヤホンが抜けたら一時停止 */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause("イヤホン・Bluetooth が外れた")
        }
    }

    // ---------- 通知・ロック画面（MediaSession） ----------

    private fun updateSession() {
        val item = currentItem ?: return
        // 準備中は、準備が終わったあとの状態（再生か一時停止か）を出す（通知のボタンが逆にならないように）
        val playing = isPlaying
        val skipSec = AppSettings.doubleTapMs(this) / 1000
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or
                    PlaybackStateCompat.ACTION_STOP or PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_FAST_FORWARD
            )
            // Android 13 以降の通知・ロック画面のメディア操作は、前へ・再生・次へのほかに、ここで足したボタンを出す
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(CUSTOM_REWIND, "${skipSec}秒戻る", R.drawable.ic_stat_rewind).build()
            )
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(CUSTOM_FORWARD, "${skipSec}秒進む", R.drawable.ic_stat_forward).build()
            )
            .setState(
                when {
                    // ファイルを開く準備中
                    preparing -> PlaybackStateCompat.STATE_BUFFERING
                    playing -> PlaybackStateCompat.STATE_PLAYING
                    else -> PlaybackStateCompat.STATE_PAUSED
                },
                reloadPosition(),
                if (playing && !preparing) rate else 0f,
            )
            .build()
        session.setPlaybackState(state)
        // 曲の情報や通知は、変わったときだけ作り直す（シークのたびにジャケット画像ごと作り直すと重い）
        val metaKey = listOf(item.key, meta?.title, meta?.artist, meta?.album, lengthMs, System.identityHashCode(meta?.art))
        val metaChanged = metaKey != lastMetaKey
        if (metaChanged) {
            lastMetaKey = metaKey
            session.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, meta?.title ?: item.title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, meta?.artist.orEmpty())
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, meta?.album.orEmpty())
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, lengthMs)
                    .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, meta?.art)
                    .build()
            )
        }
        session.isActive = true
        if (notificationShown && (metaChanged || playing != lastNotifiedPlaying)) notifyNotification()
    }

    /** 最後に MediaSession に渡した曲の情報・通知に出した再生状態（変わったときだけ作り直すため） */
    private var lastMetaKey: List<Any?>? = null
    private var lastNotifiedPlaying: Boolean? = null

    /** 常駐（通知を出したままの再生）を始める。常駐できたら true */
    private fun startForegroundIfNeeded(): Boolean {
        if (foreground) {
            notifyNotification()
            return true
        }
        return try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
            )
            foreground = true
            notificationShown = true
            lastNotifiedPlaying = isPlaying
            true
        } catch (_: Exception) {
            // バックグラウンドからの開始が制限された場合など。通知だけ更新して再生は続ける
            notifyNotification()
            false
        }
    }

    /**
     * 一時停止のまま長い間たったら終わる（前回の続きはファイルに覚えてあるので、
     * 通知・イヤホンのボタンや画面からまた再生できる）。画面で見ている間は待ち続ける
     */
    private val idleStopTask = object : Runnable {
        override fun run() {
            if (isPlaying) return
            // 画面で見ている間や、電話で一時停止している間は待ち続ける
            if (videoUiAttached || listeners.isNotEmpty() || pausedByFocus) {
                handler.postDelayed(this, IDLE_STOP_MS)
                return
            }
            stopPlayback(byUser = false)
        }
    }

    private fun scheduleIdleStop() {
        handler.removeCallbacks(idleStopTask)
        handler.postDelayed(idleStopTask, IDLE_STOP_MS)
    }

    private fun notifyNotification() {
        if (currentItem == null) return
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
            notificationShown = true
            lastNotifiedPlaying = isPlaying
        } catch (_: SecurityException) {
        }
    }

    private fun serviceIntent(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, PlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 今の曲・動画の画面を開く Intent */
    fun screenIntent(): Intent {
        val cls = if (currentItem?.isAudio == true) AudioPlayerActivity::class.java else PlayerActivity::class.java
        return Intent(this, cls).putExtra(EXTRA_FROM_SESSION, true)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "再生中", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "再生中の曲や動画の操作"
                    setShowBadge(false)
                }
            )
        }
        val playing = isPlaying
        val open = PendingIntent.getActivity(
            this, 0, screenIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music_note)
            .setContentTitle(displayTitle())
            .setContentText(displaySubtitle())
            .setLargeIcon(meta?.art)
            .setContentIntent(open)
            .setDeleteIntent(serviceIntent(ACTION_DISMISS, 5))
            // 再生中だけ消せないようにする（一時停止中はスワイプで消すと終了）
            .setOngoing(playing)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_stat_skip_previous, "前へ", serviceIntent(ACTION_PREVIOUS, 1))
            .addAction(
                if (playing) R.drawable.ic_stat_pause else R.drawable.ic_stat_play,
                if (playing) "一時停止" else "再生",
                serviceIntent(ACTION_PLAY_PAUSE, 2),
            )
            .addAction(R.drawable.ic_stat_skip_next, "次へ", serviceIntent(ACTION_NEXT, 3))
            .addAction(R.drawable.ic_stat_close, "終了", serviceIntent(ACTION_STOP, 4))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    companion object {
        private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
        /**
         * 今再生しているもの（再生していなければ null）。再生サービスが唯一の情報源で、
         * 画面（ミニプレイヤーなど）は NowPlayingViewModel を通してこれを見る
         */
        val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

        /** 次の曲・動画を始める前に、古い MediaPlayer が止まるのを待つ長さ */
        private const val RETIRE_WAIT_MS = 1500L
        /** 再生が始まってから、トラックのまとめを記録に残すまで待つ長さ（音声・字幕のトラックが出そろうのを待つ） */
        private const val TRACK_SUMMARY_DELAY_MS = 1500L
        /** シークがこれだけ止まったら、記録に 1 行書く */
        private const val SEEK_LOG_DELAY_MS = 1500L
        const val EXTRA_FROM_SESSION = "from_session"
        /** startForegroundService で起こしたことを表す（すぐに常駐を始める必要がある） */
        const val EXTRA_FOREGROUND = "foreground"
        /** 一時停止のまま、この時間がたったら終わる */
        private const val IDLE_STOP_MS = 30 * 60_000L
        /** 再生できなかった理由（画面・トーストに出す） */
        private const val REASON_MISSING = "ファイルが見つかりません。移動・削除されたか、SD カードが外されている可能性があります"
        private const val REASON_UNREADABLE = "ファイルを読み込めませんでした。読み込みが許可されていない可能性があります"
        private const val REASON_NETWORK = "サーバーに接続できませんでした。ネットワークの状態や、NAS・サーバーが動いているか確認してください"
        private const val REASON_NO_PERMISSION =
            "読む許可が切れています。ほかのアプリから開いた動画は、元のアプリからもう一度開いてください"
        private const val REASON_FORMAT = "この形式は再生できない可能性があります"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        const val ACTION_ENQUEUE = "com.ryose.videoplayer.ENQUEUE"
        const val ACTION_PLAY_NEXT = "com.ryose.videoplayer.PLAY_NEXT"
        const val EXTRA_ITEMS = "items"

        /** 再生キューがあるか（一覧の「次に再生」「キューに追加」を出すかどうかに使う） */
        @Volatile
        var hasQueue = false
            private set

        /** 一覧の画面から、再生中のキューに加える */
        fun enqueueFrom(context: Context, added: List<PlaylistItem>, next: Boolean) {
            val arr = org.json.JSONArray()
            added.forEach { arr.put(it.toJson()) }
            context.startService(
                Intent(context, PlaybackService::class.java)
                    .setAction(if (next) ACTION_PLAY_NEXT else ACTION_ENQUEUE)
                    .putExtra(EXTRA_ITEMS, arr.toString())
            )
        }

        const val ACTION_PLAY_PAUSE = "com.ryose.videoplayer.PLAY_PAUSE"
        const val ACTION_PLAY = "com.ryose.videoplayer.PLAY"
        const val ACTION_NEXT = "com.ryose.videoplayer.NEXT"
        const val ACTION_PREVIOUS = "com.ryose.videoplayer.PREVIOUS"
        private const val ACTION_STOP = "com.ryose.videoplayer.STOP"
        private const val ACTION_DISMISS = "com.ryose.videoplayer.DISMISS"
        /** 通知・ロック画面のメディア操作の「何秒か戻す・進む」 */
        private const val CUSTOM_REWIND = "com.ryose.videoplayer.REWIND"
        private const val CUSTOM_FORWARD = "com.ryose.videoplayer.FORWARD"
        private val RESUMING_ACTIONS = setOf(ACTION_PLAY_PAUSE, ACTION_PLAY, ACTION_NEXT, ACTION_PREVIOUS)
    }
}

package com.ryose.videoplayer

import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 音楽の再生画面（ジャケット・曲名・再生操作） */
class AudioPlayerActivity : AppCompatActivity() {

    private lateinit var art: ImageView
    private lateinit var artCard: MaterialCardView
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var abBar: AbRepeatBar
    private lateinit var timeCurrent: TextView
    private lateinit var timeDuration: TextView
    private lateinit var playButton: ImageButton
    private lateinit var nextButton: ImageButton
    private lateinit var shuffleButton: ImageButton
    private lateinit var repeatButton: ImageButton
    private lateinit var timerButton: ImageButton
    private lateinit var speedButton: TextView

    private var svc: PlaybackService? = null
    /** 一覧などから開かれたときの Intent（再生するリストにするのは、つながってから裏のスレッドで） */
    private var loadIntent: Intent? = null
    /** サービスにつながったときの準備の番号（待っている間に次の準備が始まったら、古いほうは使わない） */
    private var readyGeneration = 0
    private var userSeeking = false
    private var lengthMs = 0L
    /** 曲・動画・ジャケットが変わったときだけ画像を出し直す */
    private var shownArtKey: String? = null
    /** 最後に表示した「今再生しているもの」（再生位置は 0 にしたもの。位置のほかが変わったときだけ書き換える） */
    private var shown: PlaybackService.NowPlaying? = null
    /** 開かれた曲の読み込みが済んで、表示してよい（済むまでは、前に再生していたものを出さない） */
    private var ready = false

    /** 表示する状態（再生サービスの「今再生しているもの」）。操作は svc に頼む */
    private lateinit var nowPlaying: NowPlayingViewModel

    // 表示は nowPlaying の状態から。ここでは A-B リピートの見直しと、再生が終わったときに閉じることだけ
    private val listener = object : PlaybackService.Listener {
        override fun onItemChanged() {
            // 曲・動画が変わると A-B リピートは解除される（前に使っていたファイルなら、覚えていた区間が戻る）
            abBar.refresh()
            svc?.takeAbRestoredMessage()?.let { Toast.makeText(this@AudioPlayerActivity, it, Toast.LENGTH_LONG).show() }
        }

        override fun onModesChanged() = abBar.refresh()
        override fun onPlaybackStopped() = finish()
    }

    private val dialogHandler by lazy { VlcDialogHandler(this) { svc?.currentItem?.uri } }

    private val connection = PlaybackConnection(this, autoCreate = true, onConnected = ::onServiceReady, onDisconnected = { svc = null })

    // テレビでは文字を大きくする（離れて見るので）
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.tvScaled(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdgeWithoutScrim()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_audio_player)
        volumeControlStream = AudioManager.STREAM_MUSIC

        art = findViewById(R.id.art)
        artCard = findViewById(R.id.artCard)
        titleView = findViewById(R.id.title)
        subtitleView = findViewById(R.id.subtitle)
        seekBar = findViewById(R.id.seekBar)
        abBar = AbRepeatBar(
            findViewById(R.id.abPanel),
            findViewById<AbRangeView>(R.id.abRange).also { it.seekBar = seekBar },
            onMessage = { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() },
        )
        timeCurrent = findViewById(R.id.timeCurrent)
        timeDuration = findViewById(R.id.timeDuration)
        playButton = findViewById(R.id.playButton)
        nextButton = findViewById(R.id.nextButton)
        shuffleButton = findViewById(R.id.shuffleButton)
        repeatButton = findViewById(R.id.repeatButton)
        timerButton = findViewById(R.id.timerButton)
        speedButton = findViewById(R.id.speedButton)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        // ジャケットは画面に収まる最大の正方形にする
        val container = findViewById<FrameLayout>(R.id.artContainer)
        container.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val size = minOf(v.width - v.paddingLeft - v.paddingRight, v.height - v.paddingTop - v.paddingBottom)
            if (size > 0 && artCard.layoutParams.width != size) {
                artCard.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            }
        }

        findViewById<View>(R.id.closeButton).setOnClickListener { finish() }
        findViewById<View>(R.id.moreButton).setOnClickListener { showMoreMenu() }
        playButton.setOnClickListener { svc?.togglePlay() }
        findViewById<View>(R.id.prevButton).setOnClickListener { svc?.previous() }
        // 何秒か戻す・進む（秒数は設定の「スキップする秒数」。動画のダブルタップ・小窓と同じ）
        findViewById<View>(R.id.rewindButton).setOnClickListener { svc?.seekBy(-AppSettings.doubleTapMs(this)) }
        findViewById<View>(R.id.forwardButton).setOnClickListener { svc?.seekBy(AppSettings.doubleTapMs(this)) }
        nextButton.setOnClickListener { svc?.next() }
        // アイコンの色だけでは「オフ」と「すべて」を見分けにくいので、押したら文字でも知らせる（動画の画面と同じ）
        shuffleButton.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            s.toggleShuffle()
            Toast.makeText(this, if (s.shuffle) "シャッフル：オン" else "シャッフル：オフ", Toast.LENGTH_SHORT).show()
        }
        repeatButton.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            s.cycleRepeat()
            val text = when (s.repeat) {
                PlaybackService.Repeat.OFF -> "リピート：オフ"
                PlaybackService.Repeat.ALL -> "リピート：すべて"
                PlaybackService.Repeat.ONE -> "リピート：1曲"
            }
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
        // テレビ：開いたとき、決定キーで一時停止・再生できるように再生ボタンを選んでおく
        // （何もしないと、いちばん上の「閉じる」が選ばれ、決定で画面が閉じてしまう）
        if (AppSettings.isTv(this)) playButton.post { playButton.requestFocus() }
        speedButton.setOnClickListener { svc?.let { s -> PlayerDialogs.showSpeed(this, s) { render(nowPlaying.state.value) } } }
        timerButton.setOnClickListener { svc?.let { PlayerDialogs.showSleepTimer(this, it) } }
        findViewById<View>(R.id.eqButton).setOnClickListener { svc?.let { PlayerDialogs.showEqualizer(this, it) } }
        findViewById<View>(R.id.queueButton).setOnClickListener { svc?.let { PlayerDialogs.showQueue(this, it) } }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                timeCurrent.text = formatTime(progress.toLong())
                // 指で動かしている最中でなければ（リモコンの左右キーなど）すぐに移動する。
                // これが無いと、キーで動かしたつまみが次の表示の更新で元の位置に戻っていた
                if (!userSeeking) svc?.seekTo(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                svc?.seekTo(sb.progress.toLong())
                userSeeking = false
            }
        })

        // 選んだ曲を読み込む前に画面が作り直された（回転など）ときも、その曲を再生する
        if (savedInstanceState == null || savedInstanceState.getBoolean(STATE_PENDING_LOAD)) takeLoadFrom(intent)

        nowPlaying = ViewModelProvider(this)[NowPlayingViewModel::class.java]
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                nowPlaying.state.collect(::render)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PENDING_LOAD, loadIntent != null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeLoadFrom(intent)
        svc?.let { onServiceReady(it) }
    }

    /** 一覧などから開かれた場合は、再生する Intent を受け取っておく（通知から開かれた場合は何もしない） */
    private fun takeLoadFrom(intent: Intent) {
        if (intent.safeBooleanExtra(PlaybackService.EXTRA_FROM_SESSION)) return
        loadIntent = intent
        ready = false
    }

    override fun onStart() {
        super.onStart()
        connection.bind()
    }

    override fun onResume() {
        super.onResume()
        // 読み上げ用の名前に秒数を入れる（設定で変えられるので、戻ってくるたびに）
        val sec = AppSettings.doubleTapMs(this) / 1000
        findViewById<View>(R.id.rewindButton).contentDescription = "${sec}秒戻る"
        findViewById<View>(R.id.forwardButton).contentDescription = "${sec}秒進む"
        svc?.let { it.setDialogCallbacks(dialogHandler) }
    }

    override fun onPause() {
        super.onPause()
        // 別の画面が前に出たら、そちらがダイアログを担当する
        svc?.let { it.setDialogCallbacks(null) }
    }

    override fun onStop() {
        super.onStop()
        svc?.removeListener(listener)
        connection.unbind()
        svc = null
        abBar.svc = null
    }

    private fun onServiceReady(s: PlaybackService) {
        svc = s
        abBar.svc = s
        abBar.refresh()
        s.addListener(listener)
        // ネットワーク再生でログインや証明書の確認を求められたときにダイアログを出す
        s.setDialogCallbacks(dialogHandler)
        val li = loadIntent
        val gen = ++readyGeneration
        if (li == null && s.currentItem != null) {
            refreshAll()
            return
        }
        // 再生するリストづくり（ContentProvider への問い合わせ）や前回の続きの読み込みは裏で行う
        lifecycleScope.launch {
            val load = li?.let { playlistFromIntentAsync(it) }
            val saved = if (load == null && s.currentItem == null) {
                withContext(Dispatchers.IO) { LastSession.load(applicationContext) }
            } else null
            // 待っている間に画面を離れた・別の曲が選ばれた
            if (gen != readyGeneration || svc !== s) return@launch
            if (loadIntent === li) loadIntent = null
            load?.let { (items, index, shuffle) -> s.load(items, index, shuffle) }
            // 再生サービスが OS に止められていたら（アプリが裏で終了させられたあとなど）、前回の曲を一時停止のまま用意し直す
            if (s.currentItem == null) s.restoreLastSession(play = false, audioOnly = true, saved = saved)
            if (s.currentItem == null) {
                finish()
                return@launch
            }
            refreshAll()
        }
    }

    private fun refreshAll() {
        svc?.let { s ->
            // 見ていない間に変わったもの（準備中の一時停止など）があっても、今の状態から出す
            s.refreshNowPlaying()
            abBar.refresh()
            s.takeAbRestoredMessage()?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        }
        ready = true
        lengthMs = 0
        shownArtKey = null
        shown = null
        render(nowPlaying.state.value)
    }

    /** 再生サービスの「今再生しているもの」を表示する */
    private fun render(np: PlaybackService.NowPlaying?) {
        if (!ready || np == null) return
        setLength(np.lengthMs)
        if (!userSeeking) {
            seekBar.progress = np.positionMs.toInt()
            // 秒が変わったときだけ書き換える（同じ文字でも書き換えると、毎回画面の並べ直しが起きる）
            timeCurrent.setTextIfChanged(formatTime(np.positionMs))
        }
        // 曲名・ジャケット・ボタンは、位置のほかが変わったときだけ書き換える（再生位置が進むたびに描き直さない）
        val static = np.copy(positionMs = 0)
        if (static == shown) return
        shown = static
        val item = np.item
        titleView.text = np.title
        subtitleView.text = np.subtitle
        val artKey = item.key + (if (np.art != null) "#art" else "")
        if (artKey != shownArtKey) {
            shownArtKey = artKey
            val bitmap = np.art
            if (bitmap != null) {
                art.setPadding(0, 0, 0, 0)
                art.alpha = 1f
                art.scaleType = ImageView.ScaleType.CENTER_CROP
                art.setImageBitmap(bitmap)
            } else {
                val pad = (artCard.layoutParams.width / 4).coerceAtLeast(0)
                art.setPadding(pad, pad, pad, pad)
                art.alpha = 0.4f
                art.scaleType = ImageView.ScaleType.FIT_CENTER
                art.setImageResource(if (item.isAudio) R.drawable.ic_music_note else R.drawable.ic_movie)
            }
        }
        playButton.setImageResource(if (np.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = getString(if (np.isPlaying) R.string.player_pause else R.string.player_play)
        renderModes(np)
    }

    private fun setLength(ms: Long) {
        if (ms <= 0 || ms == lengthMs) return
        lengthMs = ms
        seekBar.max = ms.toInt()
        // リモコン・キーボードの左右で動かすときは 10 秒ずつ
        seekBar.keyProgressIncrement = 10_000
        timeDuration.text = formatTime(ms)
        abBar.refresh()
    }

    /** テレビのリモコンの「メニュー（≡）」で︙のメニュー */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            showMoreMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun tint(button: ImageButton, on: Boolean) {
        val normal = com.google.android.material.color.MaterialColors.getColor(
            button, com.google.android.material.R.attr.colorOnSurface,
        )
        button.setColorFilter(if (on) ContextCompat.getColor(this, R.color.accent) else normal)
        button.alpha = if (on) 1f else 0.6f
    }

    private fun renderModes(s: PlaybackService.NowPlaying) {
        tint(shuffleButton, s.shuffle)
        repeatButton.setImageResource(if (s.repeat == PlaybackService.Repeat.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        tint(repeatButton, s.repeat != PlaybackService.Repeat.OFF)
        tint(timerButton, s.sleepAt > 0 || s.sleepAtEnd)
        // オン・オフなどの状態も読み上げる
        ViewCompat.setStateDescription(shuffleButton, getString(if (s.shuffle) R.string.player_state_on else R.string.player_state_off))
        ViewCompat.setStateDescription(
            repeatButton,
            getString(
                when (s.repeat) {
                    PlaybackService.Repeat.OFF -> R.string.player_state_off
                    PlaybackService.Repeat.ALL -> R.string.player_repeat_all
                    PlaybackService.Repeat.ONE -> R.string.player_repeat_one_track
                }
            ),
        )
        ViewCompat.setStateDescription(
            timerButton, svc?.let { PlayerDialogs.sleepLabel(it) } ?: getString(R.string.player_state_off),
        )
        // 次が無いときは押せないようにする（薄くするだけでなく、読み上げでも「無効」と伝わるように）
        nextButton.isEnabled = s.hasNext
        nextButton.alpha = if (s.hasNext) 1f else 0.4f
        speedButton.text = formatRate(s.rate)
        speedButton.contentDescription = getString(R.string.player_speed_desc, formatRate(s.rate).removeSuffix("x"))
    }

    /** 右上の「︙」メニュー。よく使う機能は上のマス目に、ほかは行に並べる（動画の画面と同じ形） */
    private fun showMoreMenu() {
        val s = svc ?: return
        val item = s.currentItem ?: return
        val chapters = s.chapters()
        val fav = FavoriteMedia.isFavorite(this, item)
        val tiles = buildList {
            add(SheetItem(R.drawable.ic_timer, "スリープ", PlayerDialogs.sleepShortLabel(s), active = PlayerDialogs.sleepLabel(s) != null) {
                PlayerDialogs.showSleepTimer(this@AudioPlayerActivity, s)
            })
            add(SheetItem(R.drawable.ic_ab, "A-Bリピート", s.abLabel(), active = s.abLabel() != null) {
                abBar.openPanel()
                if (s.abA < 0) Toast.makeText(this@AudioPlayerActivity, "くり返したい区間の始めで「A」、終わりで「B」を押してください", Toast.LENGTH_LONG).show()
            })
            if (chapters.isNotEmpty()) add(SheetItem(R.drawable.ic_chapters, "チャプター", "${chapters.size} 個") {
                val current = s.currentChapter
                ActionSheet.show(this@AudioPlayerActivity, "チャプター", chapters.mapIndexed { i, c ->
                    SheetItem(
                        if (i == current) R.drawable.ic_play else R.drawable.ic_chapters,
                        c.name?.takeIf { it.isNotBlank() } ?: "チャプター ${i + 1}",
                        formatTime(c.timeOffset),
                        active = i == current,
                    ) { s.setChapter(i) }
                }, scrollTo = if (current > 3) current - 2 else -1)
            })
            add(SheetItem(
                if (s.renderer != null) R.drawable.ic_cast_connected else R.drawable.ic_cast, "キャスト",
                s.renderer?.let { it.displayName ?: it.name }, active = s.renderer != null,
            ) { PlayerDialogs.showCast(this@AudioPlayerActivity, s) })
        }
        val items = buildList {
            add(SheetItem(if (fav) R.drawable.ic_star else R.drawable.ic_star_border, if (fav) "お気に入りから外す" else "お気に入りに追加", active = fav) {
                val added = FavoriteMedia.toggle(this@AudioPlayerActivity, item)
                Toast.makeText(this@AudioPlayerActivity, if (added) "お気に入りに追加しました" else "お気に入りから外しました", Toast.LENGTH_SHORT).show()
            })
            add(SheetItem(R.drawable.ic_playlist_add, "プレイリストに追加") { PlaylistDialogs.addToPlaylist(this@AudioPlayerActivity, listOf(item)) })
            add(SheetItem(R.drawable.ic_settings, "設定") { startActivity(Intent(this@AudioPlayerActivity, SettingsActivity::class.java)) })
            add(SheetItem(R.drawable.ic_close, "再生を終了") { s.stopPlayback() })
        }
        ActionSheet.show(this, s.displayTitle(), items, s.displaySubtitle().ifEmpty { null }, tiles = tiles)
    }

    private companion object {
        /** 選んだ曲をまだ読み込んでいない（画面の作り直しをまたいで覚えておく） */
        const val STATE_PENDING_LOAD = "pending_load"
    }
}

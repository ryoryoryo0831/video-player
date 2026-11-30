package com.ryose.videoplayer

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.dispose
import coil.load
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch

/**
 * 画面の下の、再生中の曲・動画のミニプレイヤー（view_mini_player.xml）。
 * トップ画面とプレイリスト画面で同じものを使う（2026-11-30 にプレイリスト画面にも付けるため、MainActivity から移した）。
 * 画面の onStart・onStop で [onStart]・[onStop] を呼ぶ
 */
class MiniPlayerBar(private val activity: ComponentActivity) {
    val view: View = activity.findViewById(R.id.miniPlayer)
    private val art: ImageView = activity.findViewById(R.id.miniArt)
    private val title: TextView = activity.findViewById(R.id.miniTitle)
    private val subtitle: TextView = activity.findViewById(R.id.miniSubtitle)
    private val play: ImageButton = activity.findViewById(R.id.miniPlay)
    private val progress: LinearProgressIndicator = activity.findViewById(R.id.miniProgress)
    private val nowPlaying = ViewModelProvider(activity)[NowPlayingViewModel::class.java]
    private var artKey: String? = null
    /** いま出している中身（位置のほか）。同じなら描き直さない */
    private var shown: PlaybackService.NowPlaying? = null

    init {
        view.setOnClickListener { nowPlaying.screenIntent()?.let { activity.startActivity(it) } }
        play.setOnClickListener { nowPlaying.togglePlay() }
        activity.findViewById<View>(R.id.miniNext).setOnClickListener { nowPlaying.next() }
        activity.findViewById<View>(R.id.miniClose).setOnClickListener { nowPlaying.stop() }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                nowPlaying.state.collect(::render)
            }
        }
    }

    fun onStart() = nowPlaying.onScreenStart()

    fun onStop() = nowPlaying.onScreenStop()

    private fun render(np: PlaybackService.NowPlaying?) {
        if (np == null) {
            view.visibility = View.GONE
            artKey = null
            shown = null
            return
        }
        // ミニプレイヤーの上の細いバー（再生位置）
        val len = np.lengthMs
        progress.progress = if (len > 0) (np.positionMs * 1000 / len).toInt().coerceIn(0, 1000) else 0
        // 曲名やボタンは、位置のほかが変わったときだけ書き換える（再生位置が進むたびに描き直さない）
        val now = np.copy(positionMs = 0)
        if (now == shown) return
        shown = now
        val item = np.item
        view.visibility = View.VISIBLE
        title.text = np.title
        subtitle.text = np.subtitle.ifEmpty { if (item.isAudio) "" else "動画" }
        subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
        play.setImageResource(if (np.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        // 画像は曲が変わったときだけ読み込み直す
        val bitmap = np.art
        val key = item.key + (if (bitmap != null) "#art" else "")
        if (key == artKey) return
        artKey = key
        // 画像が無いときのアイコンは、枠いっぱいに引き伸ばさずに真ん中に出す
        fun showIcon(res: Int) {
            art.dispose()
            art.scaleType = ImageView.ScaleType.CENTER
            art.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.text_muted))
            art.setImageResource(res)
        }
        fun showImage() {
            art.scaleType = ImageView.ScaleType.CENTER_CROP
            art.imageTintList = null
        }
        when {
            bitmap != null -> {
                art.dispose()
                showImage()
                art.setImageBitmap(bitmap)
            }
            item.isAudio -> showIcon(R.drawable.ic_music_note)
            item.isNetwork -> showIcon(R.drawable.ic_movie)
            else -> {
                showIcon(R.drawable.ic_movie)
                art.load(VideoThumb(item.path, item.uri)) {
                    placeholder(R.drawable.ic_movie)
                    error(R.drawable.ic_movie)
                    listener(onSuccess = { _, _ -> showImage() })
                }
            }
        }
    }
}

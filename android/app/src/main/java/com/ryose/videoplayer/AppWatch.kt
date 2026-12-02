package com.ryose.videoplayer

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 改良の手がかりを再生の記録（PlaybackLog）に足す。どれも端末の中に書くだけで、どこにも送らない。
 * - どの画面・どのタブを開いたか、アプリが前に出た・裏に回った
 * - 画面の処理が止まった（引っかかった）時間と、そのとき動いていた処理（StallRules）
 * - 前回までに落ちていたこと（CrashLog。1 つの記録を送ってもらえば、落ちたこともわかるように）
 */
object AppWatch {
    /** 今見えている画面の名前（止まったときの記録に添える） */
    @Volatile
    private var screen = "（まだ画面が無い）"
    private var startedActivities = 0
    /** 回転などで画面を作り直している途中（いったん 0 になっても、裏に回ったとは書かない） */
    private var recreating = false
    private val watchdog = Watchdog()

    private const val PREFS = "app_watch"
    private const val KEY_CRASH_REPORTED = "crash_reported_at"
    /** 前回までに落ちていた記録を、一度に書く数 */
    private const val MAX_CRASH_LINES = 5

    /** App.onCreate で、PlaybackLog.init の後に 1 回呼ぶ */
    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is FragmentActivity) {
                    activity.supportFragmentManager.registerFragmentLifecycleCallbacks(tabCallbacks, false)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                if (startedActivities == 1) {
                    // 回転などで作り直しただけなら、裏に回ったわけではないので書かない
                    if (recreating) recreating = false else PlaybackLog.add("アプリが前に出た")
                    watchdog.setActive(true)
                }
            }

            override fun onActivityResumed(activity: Activity) {
                // 一覧はタブが決まったとき（tabCallbacks）に書く。回転などで同じ画面を作り直しただけなら書かない
                if (activity is MainActivity) return
                showScreen(activityName(activity))
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0 && activity.isChangingConfigurations) {
                    recreating = true
                } else if (startedActivities == 0) {
                    PlaybackLog.add("アプリが裏に回った（$screen）")
                    watchdog.setActive(false)
                    // 前に出たときは、同じ画面でももう一度書く
                    lastLogged = null
                }
            }

            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        watchdog.start()
        CoroutineScope(Dispatchers.IO).launch {
            // 起動を遅くしないように、少し後でファイルを読む
            delay(3_000)
            runCatching { reportCrashes(app) }
        }
    }

    /** 一覧のタブ（見えているタブだけが RESUMED になる。MainActivity.showTab） */
    private val tabCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            val tab = tabName(f) ?: return
            showScreen("一覧・$tab")
        }
    }

    private var lastLogged: String? = null

    private fun showScreen(name: String) {
        screen = name
        if (name == lastLogged) return
        lastLogged = name
        PlaybackLog.add("画面：$name")
    }

    private fun activityName(a: Activity): String = when (a) {
        is PlayerActivity -> "動画の再生画面"
        is AudioPlayerActivity -> "音楽の画面"
        is SettingsActivity -> "設定"
        is PlaylistActivity -> "プレイリストの中身"
        is MainActivity -> "一覧"
        else -> a.javaClass.simpleName
    }

    private fun tabName(f: Fragment): String? = when (f) {
        is VideosFragment -> "「動画」タブ"
        is MusicFragment -> "「音楽」タブ"
        is FoldersFragment -> "「フォルダ」タブ"
        is HistoryFragment -> "「履歴」タブ"
        is PlaylistsFragment -> "「プレイリスト」タブ"
        else -> null
    }

    /** 前回の起動から後に落ちていたら、再生の記録にも 1 行ずつ書く（詳しくは「落ちたときの記録」） */
    private fun reportCrashes(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val reportedAt = prefs.getLong(KEY_CRASH_REPORTED, 0L)
        val records = CrashLog.records(context).filter { it.time > reportedAt }
        if (records.isEmpty()) return
        records.take(MAX_CRASH_LINES).asReversed().forEach { r ->
            PlaybackLog.add("前回までに${r.kind}：${CrashLog.formatTime(r.time)}・${r.summary.take(200)}（詳しくは「落ちたときの記録」）")
        }
        if (records.size > MAX_CRASH_LINES) PlaybackLog.add("（ほかにも ${records.size - MAX_CRASH_LINES} 件、落ちたときの記録があります）")
        prefs.edit { putLong(KEY_CRASH_REPORTED, records.maxOf { it.time }) }
    }

    /**
     * 画面の処理（メインスレッド）が止まっていないかを、アプリが前に出ている間だけ見張る。
     * 0.5 秒ごとに画面の処理へ小さな用事を送り、[StallRules.THRESHOLD_MS] たっても済まなければ、
     * そのとき動いていた処理を控えて、済むまでの時間と一緒に記録する
     */
    private class Watchdog : Thread("orbit-watchdog") {
        private val main = Handler(Looper.getMainLooper())
        private val lock = Object()
        private var active = false
        private var lastLoggedAt: Long? = null
        private var suppressed = 0

        init {
            isDaemon = true
        }

        fun setActive(value: Boolean) {
            synchronized(lock) {
                active = value
                lock.notifyAll()
            }
        }

        override fun run() {
            try {
                while (true) {
                    synchronized(lock) { while (!active) lock.wait() }
                    check()
                    sleep(INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
                // 終わるだけ
            }
        }

        private fun check() {
            val answered = AtomicBoolean(false)
            val posted = SystemClock.uptimeMillis()
            main.post { answered.set(true) }
            sleep(StallRules.THRESHOLD_MS)
            if (answered.get()) return
            // 止まっている：今動いている処理を控える
            val frames = Looper.getMainLooper().thread.stackTrace.toList()
            val where = screen
            while (!answered.get() && SystemClock.uptimeMillis() - posted < GIVE_UP_MS) sleep(50)
            val stalled = SystemClock.uptimeMillis() - posted
            val now = SystemClock.elapsedRealtime()
            if (!StallRules.shouldLog(now, lastLoggedAt)) {
                suppressed++
                return
            }
            lastLoggedAt = now
            val more = if (suppressed > 0) "（前の記録の後、ほかに $suppressed 回止まった）" else ""
            suppressed = 0
            val time = if (answered.get()) "%.1f 秒".format(stalled / 1000.0) else "${GIVE_UP_MS / 1000} 秒以上"
            PlaybackLog.add("画面が $time 止まった（$where）：${StallRules.describe(frames)}$more")
        }

        companion object {
            const val INTERVAL_MS = 500L
            /** これ以上は待たない（そのころには OS が「応答なし」を出している） */
            const val GIVE_UP_MS = 30_000L
        }
    }
}

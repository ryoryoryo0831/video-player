package com.ryose.videoplayer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.ILibVLC
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.MediaBrowser
import java.io.File
import kotlin.coroutines.resume

/**
 * NAS（SMB・FTP・SFTP・NFS）の動画の字幕。
 * NAS のファイルは Android のファイルとしては読めないので、VLC でフォルダを読み、VLC で端末のキャッシュに写してから使う。
 * 写してから渡すのは、VLC に直接渡すと Shift_JIS の字幕が文字化けするため（VLC は UTF-8 以外を欧米の文字コードとして読む）。
 * 写したものは端末の字幕と同じように [Subtitles.prepare] で UTF-8 にする。
 * MediaBrowser・MediaPlayer の知らせはメインスレッドに来るので、ここはメインスレッドから使う
 */
object NetSubtitles {
    /** フォルダの中の 1 件（フォルダか字幕ファイル） */
    data class Entry(val name: String, val uri: Uri, val isFolder: Boolean)

    private const val LIST_TIMEOUT_MS = 20_000L
    private const val COPY_TIMEOUT_MS = 30_000L
    /** 自動で読み込む字幕の数の上限（同じ名前の字幕がたくさんあっても、写すのに時間がかからないように） */
    const val AUTO_LIMIT = 4

    /** フォルダを読むときに外すもの（libVLC の MediaBrowser の初めの決まりから、字幕の拡張子を除いたもの） */
    private const val IGNORE_FILE_TYPES = "db,nfo,ini,jpg,jpeg,ljpg,gif,png,pgm,pgmyuv,pbm,pam,tga,bmp,pnm,xpm,xcf,pcx,tif,tiff,lbm,sfv,txt,cdg,psb"

    /** NAS の動画なら、その動画のあるフォルダ。字幕を探せない動画（DLNA・URL・端末の動画）なら null */
    fun folderOf(item: PlaylistItem): Uri? =
        if (!item.isNetwork) null else NetPathRules.parentOf(item.uri.toString())?.toUri()

    /** URL の最後のファイル名（%xx を戻したもの） */
    fun nameOf(uri: Uri): String = uri.lastPathSegment ?: NetPathRules.decode(uri.toString().trimEnd('/').substringAfterLast('/'))

    /**
     * [folder] の中のフォルダと字幕ファイルを読む。読めなければ（返事が無い・ログインできない）null。
     * [options] はログイン情報（ServerStore.optionsFor。裏のスレッドで読んでおく）
     */
    suspend fun list(libVLC: ILibVLC, folder: Uri, options: List<String>): List<Entry>? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val found = ArrayList<Entry>()
        var browser: MediaBrowser? = null
        var finished = false
        fun finish(result: List<Entry>?) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            // MediaBrowser の知らせの中から片付けないように、いったん返してから
            handler.post { browser?.release(); browser = null }
            if (cont.isActive) cont.resume(result)
        }
        browser = MediaBrowser(libVLC, object : MediaBrowser.EventListener {
            override fun onMediaAdded(index: Int, media: IMedia) {
                val uri = media.uri ?: return
                val name = nameOf(uri)
                if (media.type == IMedia.Type.Directory) found += Entry(name, uri, isFolder = true)
                else if (Subtitles.isSubtitleName(name)) found += Entry(name, uri, isFolder = false)
            }

            override fun onMediaRemoved(index: Int, media: IMedia) {}

            override fun onBrowseEnd() = finish(found.sortedWith(compareBy(NaturalOrder) { it.name }))
        })
        // MediaBrowser は初めから字幕（srt・ass・sub・idx など）を一覧から外すので、画像などだけを外すように変える
        browser?.setIgnoreFileTypes(IGNORE_FILE_TYPES)
        val media = Media(libVLC, folder)
        options.forEach { media.addOption(it) }
        handler.postDelayed({
            PlaybackLog.add("字幕を探す NAS のフォルダから返事が無かった：${NetPathRules.decode(folder.toString())}")
            finish(null)
        }, LIST_TIMEOUT_MS)
        browser?.browse(media, MediaBrowser.Flag.Interact or MediaBrowser.Flag.NoSlavesAutodetect)
        media.release()
        cont.invokeOnCancellation { handler.post { finish(null) } }
    }

    /**
     * NAS の字幕 [entry] を端末のキャッシュに写す（VobSub の .idx なら、[siblings] にある同じ名前の .sub も一緒に）。
     * 文字の字幕は UTF-8 にしたものを返す。写せなければ null
     */
    suspend fun fetch(context: Context, folder: Uri, entry: Entry, siblings: List<Entry>, options: List<String>, charset: String? = null): File? {
        Subtitles.vobSubPartner(entry.name, siblings.map { it.name })?.let { sub ->
            siblings.firstOrNull { it.name == sub }?.let { cachedOrCopy(context, folder, it, options) }
        }
        val raw = cachedOrCopy(context, folder, entry, options) ?: return null
        // 文字コードの変換はファイルを読むので裏のスレッドで
        return withContext(Dispatchers.IO) { Subtitles.prepare(context, raw, charset) }
    }

    /** アプリを起動してから写した字幕（URL → 写した先）。開き直したとき（文字コードを選び直したなど）は写し直さない */
    private val copied = mutableMapOf<String, File>()

    /** 写したことがあればそれを、無ければ写す */
    private suspend fun cachedOrCopy(context: Context, folder: Uri, entry: Entry, options: List<String>): File? {
        val key = entry.uri.toString()
        copied[key]?.takeIf { it.isFile && it.length() > 0 }?.let { return it }
        val out = File(cacheDirFor(context, folder), safeName(entry.name))
        return copy(context, entry.uri, out, options)?.also { copied[key] = it }
    }

    /**
     * VLC の「そのまま書き出す」働き（demux dump。libVLC の Dumper と同じ）で [uri] を [out] に写す。
     * Dumper はログイン情報を渡せないので、同じことをここで行う。写すあいだだけ別の LibVLC を作る
     * （再生中の LibVLC の設定を変えないように）
     */
    private suspend fun copy(context: Context, uri: Uri, out: File, options: List<String>): File? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        out.parentFile?.mkdirs()
        out.delete()
        val lib: LibVLC
        val player: MediaPlayer
        try {
            lib = LibVLC(
                context.applicationContext,
                arrayListOf("--demux", "dump", "--demuxdump-file", out.path, "--no-video", "--no-audio", "--no-spu"),
            )
            val media = Media(lib, uri)
            options.forEach { media.addOption(it) }
            player = MediaPlayer(media)
            media.release()
        } catch (e: Exception) {
            PlaybackLog.add("NAS の字幕を写す準備ができなかった：${nameOf(uri)}（${e.javaClass.simpleName}: ${e.message}）")
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        var done = false
        fun finish(ok: Boolean, why: String?) {
            if (done) return
            done = true
            handler.removeCallbacksAndMessages(null)
            player.setEventListener(null)
            // 片付けは裏のスレッドで（止める処理で画面が止まらないように）
            Thread {
                runCatching { player.stop() }
                runCatching { player.release() }
                runCatching { lib.release() }
            }.start()
            val file = out.takeIf { ok && it.isFile && it.length() > 0 }
            if (file == null) PlaybackLog.add("NAS の字幕を写せなかった：${nameOf(uri)}（${why ?: "空のファイル"}）")
            if (cont.isActive) cont.resume(file)
        }
        player.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.EndReached -> finish(true, null)
                MediaPlayer.Event.EncounteredError -> finish(false, "VLC のエラー")
            }
        }
        handler.postDelayed({ finish(false, "時間切れ") }, COPY_TIMEOUT_MS)
        cont.invokeOnCancellation { handler.post { finish(false, "取りやめ") } }
        player.play()
    }

    /** 写す先（フォルダごとに分ける。字幕のキャッシュの下なので、しばらく使わなければ Subtitles が片付ける） */
    private fun cacheDirFor(context: Context, folder: Uri): File =
        File(File(context.cacheDir, "subtitles"), "net-" + folder.toString().hashCode().toUInt().toString(16))

    private fun safeName(name: String) = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
}

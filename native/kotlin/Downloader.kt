package com.carlospeter.ytdrive

import android.content.Context
import com.carlospeter.ytdrive.core.CodecException
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object Downloader {
    private const val ID = "ytdrive-download"

    fun isYouTube(url: String): Boolean {
        val u = android.net.Uri.parse(url)
        val host = u.host?.lowercase() ?: return false
        return u.scheme == "https" && (host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com"))
    }

    fun cancel() {
        try {
            YoutubeDL.getInstance().destroyProcessById(ID)
        } catch (_: Throwable) {
        }
    }

    /** YouTube changes often, so yt-dlp is refreshed at most once a day. */
    private fun update(c: Context, force: Boolean) {
        val prefs = Storage.prefs(c)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("ytdlpUpdated", 0) < 24 * 3600_000L) return
        Jobs.stage = "Updating the downloader"
        try {
            YoutubeDL.getInstance().updateYoutubeDL(
                c, if (force) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE)
            prefs.edit().putLong("ytdlpUpdated", now).apply()
        } catch (_: Exception) {
            // Offline or GitHub rate limit: keep the current version.
        }
    }

    private fun run(c: Context, url: String, dir: File, label: String): File {
        dir.deleteRecursively()
        dir.mkdirs()
        val request = YoutubeDLRequest(url)
        request.addOption("-f", "bv*[height<=2160]/b")
        request.addOption("-S", "res,fps,vcodec:vp9")
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("--remote-components", "ejs:github")
        request.addOption("-o", File(dir, "video.%(ext)s").absolutePath)
        Jobs.stage = "Downloading $label"
        Jobs.progress = 0f
        YoutubeDL.getInstance().execute(request, ID) { percent, _, _ ->
            if (percent >= 0) Jobs.progress = percent / 100f
        }
        return dir.listFiles()?.filter { it.extension in listOf("webm", "mp4", "mkv") }?.maxByOrNull { it.length() }
            ?: throw CodecException("The download produced no video")
    }

    fun download(c: Context, url: String, label: String): File {
        if (!isYouTube(url)) throw CodecException("Not a YouTube link: $url")
        Jobs.stage = "Preparing the downloader"
        YoutubeDL.getInstance().init(c.applicationContext)
        update(c, false)
        Jobs.check()
        val dir = File(c.cacheDir, "download")
        return try {
            run(c, url, dir, label)
        } catch (e: Exception) {
            Jobs.check()
            update(c, true)
            Jobs.check()
            try {
                run(c, url, dir, label)
            } catch (again: Exception) {
                Jobs.check()
                val reason = again.message.orEmpty().lines().lastOrNull { it.contains("ERROR") }
                    ?: again.message.orEmpty().takeLast(300)
                throw CodecException("Download failed. Check the link is Unlisted or Public. $reason")
            }
        }
    }
}

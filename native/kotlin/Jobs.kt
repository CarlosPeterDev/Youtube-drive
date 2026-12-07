package com.carlospeter.ytdrive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager

class Cancelled : Exception()

/** State of the single running job; the UI polls [snapshot]. */
object Jobs {
    @Volatile var running = false
        private set
    @Volatile var cancelled = false
    @Volatile var stage = ""
    @Volatile var progress = 0f
    @Volatile var message = ""
    @Volatile var error: String? = null
    @Volatile var needsPassword = false
    private val outputs = java.util.Collections.synchronizedList(ArrayList<Map<String, String>>())
    @Volatile private var task: ((Context) -> Unit)? = null

    fun snapshot(): Map<String, Any?> = mapOf(
        "running" to running, "stage" to stage, "progress" to progress.toDouble(), "message" to message,
        "error" to error, "needsPassword" to needsPassword, "outputs" to synchronized(outputs) { outputs.toList() })

    fun addOutput(o: Storage.Output, type: String) {
        outputs.add(mapOf("name" to o.name, "uri" to o.uri.toString(), "type" to type))
    }

    @Synchronized
    fun start(c: Context, work: (Context) -> Unit): Boolean {
        if (running) return false
        running = true
        cancelled = false
        stage = "Starting"
        progress = 0f
        message = ""
        error = null
        needsPassword = false
        outputs.clear()
        task = work
        try {
            c.startForegroundService(Intent(c, JobService::class.java))
        } catch (e: Exception) {
            running = false
            error = "Could not start: ${e.message}"
            return false
        }
        return true
    }

    fun run(c: Context) {
        val work = task ?: return
        task = null
        try {
            work(c)
            check()
            stage = "Done"
            progress = 1f
        } catch (e: Throwable) {
            if (cancelled || e is Cancelled) {
                stage = "Cancelled"
            } else {
                stage = "Failed"
                error = when (e) {
                    is OutOfMemoryError -> "Not enough memory. Close other apps and try again."
                    else -> e.message ?: e.toString()
                }
                if (error!!.contains("ENOSPC")) error = "Not enough free storage on the phone."
            }
        } finally {
            running = false
        }
    }

    fun check() {
        if (cancelled) throw Cancelled()
    }

    fun cancel() {
        cancelled = true
        Downloader.cancel()
    }

    /** Pauses between frames so a weak or hot phone stays usable. */
    fun breathe(c: Context, gentle: Boolean) {
        val power = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        val hot = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        if (hot) message = "Phone is hot, slowing down"
        val pause = if (hot) 150L else if (gentle) 25L else 0L
        if (pause > 0) Thread.sleep(pause)
    }

    fun uri(s: String): Uri = Uri.parse(s)
}

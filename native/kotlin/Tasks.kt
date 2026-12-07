package com.carlospeter.ytdrive

import android.content.Context
import android.net.Uri
import com.carlospeter.ytdrive.core.*
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

private fun readFully(input: InputStream, buf: ByteArray, len: Int) {
    var done = 0
    while (done < len) {
        val n = input.read(buf, done, len - done)
        if (n < 0) throw CodecException("The file changed or ended while it was being read")
        done += n
    }
}

private fun hash(input: InputStream, total: Long, label: String): Pair<ByteArray, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(1 shl 16)
    var size = 0L
    Jobs.stage = label
    while (true) {
        Jobs.check()
        val n = input.read(buf)
        if (n < 0) break
        digest.update(buf, 0, n)
        size += n
        if (total > 0) Jobs.progress = (size.toFloat() / total).coerceAtMost(1f)
    }
    return digest.digest() to size
}

private fun duration(seconds: Long) =
    if (seconds >= 3600) "${seconds / 3600} h ${seconds / 60 % 60} min"
    else if (seconds >= 60) "${seconds / 60} min" else "$seconds s"

private fun open(c: Context, uri: Uri) =
    c.contentResolver.openInputStream(uri) ?: throw CodecException("Cannot open the selected file")

// ---------------------------------------------------------------- file -> video

fun encodeTask(c: Context, uri: Uri, profile: Profile, longParts: Boolean, password: String, gentle: Boolean, verify: Boolean) {
    val (name, reported) = Storage.info(c, uri)
    val (sha, size) = open(c, uri).use { hash(it, reported, "Reading file") }
    val random = SecureRandom()
    val salt = ByteArray(16).also(random::nextBytes)
    val fileId = random.nextLong()
    val keys = if (password.isEmpty()) null else Keys.derive(password, salt)
    val encrypted = keys != null
    val parts = planParts(size, profile, encrypted, longParts)
    val headers = parts.mapIndexed { i, part ->
        Header(profile, encrypted, i, parts.size, fileId, size, part.offset, part.length,
            if (encrypted) ByteArray(32) else sha, salt, keys?.verifier ?: ByteArray(16), name)
    }
    val total = headers.sumOf { it.totalFrames.toLong() }
    val estimate = total / FPS * profile.bitrate / 8
    val free = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes
    if (estimate > free) throw CodecException(
        "Not enough free storage: the video needs about ${estimate / 1_000_000} MB, ${free / 1_000_000} MB is free.")

    var done = 0L
    val started = System.currentTimeMillis()
    open(c, uri).use { input ->
        for (h in headers) {
            val suffix = if (parts.size > 1) ".part${h.partIndex + 1}of${parts.size}" else ""
            val out = Storage.create(c, "$name$suffix.mp4")
            var ok = false
            try {
                out.open().use { pfd ->
                    val writer = VideoWriter(profile, pfd.fileDescriptor)
                    try {
                        Jobs.stage = if (parts.size > 1) "Creating video ${h.partIndex + 1} of ${parts.size}" else "Creating video"
                        fun frame(raw: ByteArray, cols: Int, rows: Int) {
                            Jobs.check()
                            writer.write(raw, cols, rows)
                            done++
                            Jobs.progress = done.toFloat() / total
                            if (done % 30 == 0L) {
                                val left = (System.currentTimeMillis() - started) * (total - done) / done / 1000
                                Jobs.message = "About ${duration(left)} left"
                            }
                            Jobs.breathe(c, gentle)
                        }
                        PartEncoder(h, keys).encode(
                            { buf, len -> readFully(input, buf, len) },
                            { raw, times -> repeat(times) { frame(raw, HEADER_COLS, HEADER_ROWS) } },
                            { raw -> frame(raw, profile.cols, profile.rows) })
                        writer.finish()
                    } finally {
                        writer.release()
                    }
                }
                out.publish()
                if (verify) {
                    Jobs.stage = "Checking video ${h.partIndex + 1} of ${parts.size}"
                    check(c, out.uri, h, keys)
                }
                ok = true
                Jobs.addOutput(out, "video/mp4")
            } finally {
                if (!ok) out.delete()
            }
        }
    }
    Jobs.message = "Upload as Unlisted, then add the link on the Drive page. Keep your original until a restore works."
}

/** Decodes a freshly made video to make sure this phone's encoder kept the data readable. */
private fun check(c: Context, uri: Uri, h: Header, keys: Keys?) {
    val decoder = PartDecoder(h, keys) { _, _, _ -> }
    var header = false
    readVideo(c, uri) { f, progress ->
        Jobs.check()
        Jobs.progress = progress
        if (!header) header = parseHeader(f) != null
        else decoder.feed(sampleCells(f.data, f.stride, f.left, f.top, f.width, f.height, h.profile.cols, h.profile.rows))
        !(header && decoder.complete)
    }
    if (!header || !decoder.complete) throw CodecException(
        "This phone's video encoder damaged the data (${decoder.missing} frames unreadable). " +
            "Try the other quality setting.")
}

private fun parseHeader(f: LumaFrame) =
    Header.parse(sampleCells(f.data, f.stride, f.left, f.top, f.width, f.height, HEADER_COLS, HEADER_ROWS))

// ---------------------------------------------------------------- video -> file

private class Restore(private val c: Context, private val password: String) {
    private var first: Header? = null
    private var keys: Keys? = null
    private var out: Storage.Output? = null
    private val done = HashSet<Int>()

    val finished get() = first?.let { done.size == it.partCount } ?: false

    private fun begin(h: Header) {
        if (h.encrypted) {
            if (password.isEmpty()) {
                Jobs.needsPassword = true
                throw CodecException("This file is password protected. Enter the password and try again.")
            }
            keys = Keys.derive(password, h.salt)
            if (!keys!!.verifier.contentEquals(h.verifier)) {
                Jobs.needsPassword = true
                throw CodecException("Wrong password")
            }
        }
        first = h
        out = Storage.create(c, h.name)
    }

    /** Returns the header of the part that was read. */
    fun consume(video: Uri): Header {
        var header: Header? = null
        var decoder: PartDecoder? = null
        var scanned = 0
        var height = 0
        var channel: java.nio.channels.FileChannel? = null
        var pfd: android.os.ParcelFileDescriptor? = null
        var stream: FileOutputStream? = null
        var skipped = false
        try {
            readVideo(c, video) { f, progress ->
                Jobs.check()
                height = f.height
                val d = decoder
                if (d == null) {
                    val h = parseHeader(f)
                    if (h == null) {
                        if (++scanned > 150) throw CodecException(
                            "This is not a YouTube Drive video, or its quality is too low (${height}p).")
                    } else {
                        header = h
                        val base = first
                        if (base == null) begin(h)
                        else if (h.fileId != base.fileId) throw CodecException("These videos belong to different files")
                        if (h.partIndex in done) {
                            skipped = true
                            return@readVideo false
                        }
                        pfd = out!!.open()
                        stream = FileOutputStream(pfd!!.fileDescriptor)
                        channel = stream!!.channel
                        decoder = PartDecoder(h, keys) { offset, bytes, n ->
                            val buf = ByteBuffer.wrap(bytes, 0, n)
                            var at = offset
                            while (buf.hasRemaining()) at += channel!!.write(buf, at)
                        }
                    }
                } else {
                    val p = d.h.profile
                    d.feed(sampleCells(f.data, f.stride, f.left, f.top, f.width, f.height, p.cols, p.rows))
                    Jobs.progress = progress
                    Jobs.breathe(c, false)
                }
                decoder?.complete != true
            }
        } finally {
            stream?.close()
            pfd?.close()
        }
        val h = header ?: throw CodecException("No YouTube Drive data found in this video")
        if (skipped) return h
        val d = decoder!!
        if (!d.complete) {
            val hint = if (height < h.profile.height)
                " Only ${height}p was available but it was made in ${h.profile.height}p. YouTube may still be processing it; try again later."
            else " The video is damaged or incomplete."
            throw CodecException("${d.missing} of ${h.dataFrames} frames could not be read.$hint")
        }
        done.add(h.partIndex)
        return h
    }

    fun finish() {
        val h = first ?: throw CodecException("Nothing to restore")
        val missing = (0 until h.partCount).filter { it !in done }.map { it + 1 }
        if (missing.isNotEmpty()) throw CodecException("Missing parts: ${missing.joinToString()} of ${h.partCount}")
        val result = out!!
        result.open("r").use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                if (h.encrypted) {
                    if (input.channel.size() != h.fileSize) throw CodecException("Restored size is wrong")
                } else {
                    val (sha, size) = hash(input, h.fileSize, "Verifying file")
                    if (size != h.fileSize || !sha.contentEquals(h.sha256)) throw CodecException("Checksum does not match")
                }
            }
        }
        result.publish()
        Jobs.addOutput(result, "*/*")
        out = null
        Jobs.message = "File restored and verified"
    }

    fun discard() {
        out?.delete()
        out = null
    }
}

fun restoreTask(c: Context, videos: List<Uri>, password: String) {
    val restore = Restore(c, password)
    try {
        for ((i, video) in videos.withIndex()) {
            Jobs.stage = "Reading video ${i + 1} of ${videos.size}"
            Jobs.progress = 0f
            restore.consume(video)
        }
        restore.finish()
    } finally {
        restore.discard()
    }
}

/** Downloads one link at a time so only one video needs temporary space. */
fun downloadTask(c: Context, files: List<Pair<String, List<String>>>, password: String, keepVideo: Boolean) {
    val failures = ArrayList<String>()
    for ((n, entry) in files.withIndex()) {
        val (title, links) = entry
        val label = if (files.size > 1) "$title (${n + 1}/${files.size})" else title
        val restore = Restore(c, password)
        try {
            for ((i, link) in links.withIndex()) {
                val part = if (links.size > 1) " part ${i + 1}/${links.size}" else ""
                val video = Downloader.download(c, link, "$label$part")
                try {
                    Jobs.stage = "Converting $label$part"
                    Jobs.progress = 0f
                    val h = restore.consume(Uri.fromFile(video))
                    if (keepVideo) keep(c, video, h)
                } finally {
                    video.delete()
                }
            }
            restore.finish()
        } catch (e: Exception) {
            if (Jobs.cancelled) throw Cancelled()
            failures.add("$title: ${e.message}")
        } finally {
            restore.discard()
        }
    }
    if (failures.isNotEmpty()) throw CodecException(failures.joinToString("\n"))
}

private fun keep(c: Context, video: File, h: Header) {
    Jobs.stage = "Saving the video"
    val suffix = if (h.partCount > 1) ".part${h.partIndex + 1}of${h.partCount}" else ""
    val out = Storage.create(c, "${h.name}$suffix.youtube.${video.extension}")
    var ok = false
    try {
        c.contentResolver.openOutputStream(out.uri, "w")!!.use { o -> video.inputStream().use { it.copyTo(o) } }
        out.publish()
        Jobs.addOutput(out, "video/*")
        ok = true
    } finally {
        if (!ok) out.delete()
    }
}

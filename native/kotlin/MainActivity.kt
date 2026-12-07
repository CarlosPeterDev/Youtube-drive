package com.carlospeter.ytdrive

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import com.carlospeter.ytdrive.core.Profile
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private var pending: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "ytdrive").setMethodCallHandler { call, result ->
            try {
                handle(call, result)
            } catch (e: Exception) {
                result.error("failed", e.message ?: e.toString(), null)
            }
        }
    }

    private fun pick(request: Int, intent: Intent, result: MethodChannel.Result) {
        pending?.success(null)
        pending = result
        startActivityForResult(intent, request)
    }

    private fun document(type: String) =
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type)

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val app = applicationContext
        fun text(key: String) = call.argument<String>(key) ?: ""
        fun flag(key: String) = call.argument<Boolean>(key) ?: false
        when (call.method) {
            "pickFile" -> pick(FILE, document("*/*"), result)
            "pickVideos" -> pick(VIDEOS, document("video/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), result)
            "pickFolder" -> pick(FOLDER, Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), result)
            "importIndex" -> pick(INDEX, document("*/*"), result)
            "useDownloads" -> {
                Storage.setFolder(app, null)
                result.success(Storage.folderLabel(app))
            }
            "folder" -> result.success(Storage.folderLabel(app))
            "supportsUhd" -> result.success(encoderFor(Profile.UHD) != null)
            "encode" -> {
                val uri = Uri.parse(text("uri"))
                val profile = if (flag("uhd")) Profile.UHD else Profile.FHD
                val long = flag("longParts")
                val password = text("password")
                val gentle = flag("gentle")
                val verify = flag("verify")
                result.success(Jobs.start(app) { encodeTask(it, uri, profile, long, password, gentle, verify) })
            }
            "restore" -> {
                val uris = call.argument<List<String>>("uris")!!.map(Uri::parse)
                val password = text("password")
                result.success(Jobs.start(app) { restoreTask(it, uris, password) })
            }
            "download" -> {
                val files = call.argument<List<Map<String, Any>>>("files")!!.map { file ->
                    (file["name"] as String) to (file["links"] as List<*>).map { it as String }
                }
                val password = text("password")
                val keep = flag("keepVideo")
                result.success(Jobs.start(app) { downloadTask(it, files, password, keep) })
            }
            "status" -> result.success(Jobs.snapshot())
            "cancel" -> {
                Jobs.cancel()
                result.success(null)
            }
            "loadIndex" -> result.success(Storage.prefs(app).getString("index", null))
            "saveIndex" -> {
                val json = text("json")
                Storage.prefs(app).edit().putString("index", json).apply()
                Storage.backupIndex(app, json)
                result.success(null)
            }
            "title" -> title(text("url"), result)
            "share" -> {
                val uri = Uri.parse(text("uri"))
                val send = Intent(Intent.ACTION_SEND).setType(text("type")).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = ClipData.newRawUri(null, uri)
                startActivity(Intent.createChooser(send, null))
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    /** YouTube's public oEmbed endpoint gives the title, which is the file name by default. */
    private fun title(url: String, result: MethodChannel.Result) {
        if (!Downloader.isYouTube(url)) return result.success(null)
        Thread {
            val title = try {
                val api = "https://www.youtube.com/oembed?format=json&url=" + Uri.encode(url)
                val connection = java.net.URL(api).openConnection()
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                val body = connection.getInputStream().bufferedReader().use { it.readText() }
                org.json.JSONObject(body).getString("title")
            } catch (_: Exception) {
                null
            }
            runOnUiThread { result.success(title) }
        }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode !in FILE..INDEX) return
        val result = pending ?: return
        pending = null
        if (resultCode != Activity.RESULT_OK || data == null) return result.success(null)
        try {
            val uris = data.clipData?.let { clip -> (0 until clip.itemCount).map { clip.getItemAt(it).uri } }
                ?: listOfNotNull(data.data)
            fun describe(uri: Uri): Map<String, Any> {
                val (name, size) = Storage.info(applicationContext, uri)
                return mapOf("uri" to uri.toString(), "name" to name, "size" to size)
            }
            when (requestCode) {
                FILE -> result.success(describe(uris.first()))
                VIDEOS -> result.success(uris.map(::describe))
                FOLDER -> {
                    Storage.setFolder(applicationContext, uris.first())
                    result.success(Storage.folderLabel(applicationContext))
                }
                INDEX -> result.success(contentResolver.openInputStream(uris.first())!!.use { input ->
                    val bytes = input.readNBytesCompat(5_000_000)
                    String(bytes)
                })
            }
        } catch (e: Exception) {
            result.error("failed", e.message, null)
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < limit) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        private const val FILE = 101
        private const val VIDEOS = 102
        private const val FOLDER = 103
        private const val INDEX = 104
    }
}

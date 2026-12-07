package com.carlospeter.ytdrive

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap

/** Output goes to Download/YouTubeDrive (MediaStore) or a folder the user picked. No storage permission. */
object Storage {
    private const val PREFS = "ytdrive"
    private const val TREE = "tree"
    private val relative = Environment.DIRECTORY_DOWNLOADS + "/YouTubeDrive"

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun tree(c: Context): Uri? = prefs(c).getString(TREE, null)?.let(Uri::parse)

    fun setFolder(c: Context, uri: Uri?) {
        if (uri != null) c.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs(c).edit().putString(TREE, uri?.toString()).apply()
    }

    fun folderLabel(c: Context): String =
        tree(c)?.let { DocumentsContract.getTreeDocumentId(it).replace("primary:", "Phone/") } ?: relative

    fun info(c: Context, uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = -1L
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(0) ?: name
                if (!it.isNull(1)) size = it.getLong(1)
            }
        }
        return name to size
    }

    private fun safeName(name: String) =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimStart('.').ifEmpty { "file" }

    private fun mime(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    class Output(private val c: Context, val uri: Uri, private val mediaStore: Boolean) {
        val name: String get() = info(c, uri).first

        fun open(mode: String = "rw"): ParcelFileDescriptor =
            c.contentResolver.openFileDescriptor(uri, mode) ?: throw java.io.IOException("Cannot open output file")

        fun publish() {
            if (mediaStore) c.contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
        }

        fun delete() {
            try {
                if (mediaStore) c.contentResolver.delete(uri, null, null)
                else DocumentsContract.deleteDocument(c.contentResolver, uri)
            } catch (_: Exception) {
            }
        }
    }

    fun create(c: Context, rawName: String): Output {
        val name = safeName(rawName)
        val tree = tree(c)
        if (tree != null) {
            val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val uri = try {
                DocumentsContract.createDocument(c.contentResolver, dir, mime(name), name)
            } catch (e: Exception) {
                null
            } ?: throw java.io.IOException("Cannot write to the chosen folder. Choose it again.")
            return Output(c, uri, false)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("Cannot create a file in Downloads")
        return Output(c, uri, true)
    }

    private const val INDEX = "youtube-drive-index.json"

    /** Keeps a copy of the Drive list outside the app so it survives an uninstall. */
    fun backupIndex(c: Context, json: String) {
        val saved = prefs(c).getString("indexUri:" + folderLabel(c), null)?.let(Uri::parse)
        fun write(uri: Uri) = c.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray()) }
        if (saved != null) {
            try {
                write(saved)
                return
            } catch (_: Exception) {
            }
        }
        val out = create(c, INDEX)
        write(out.uri)
        out.publish()
        prefs(c).edit().putString("indexUri:" + folderLabel(c), out.uri.toString()).apply()
    }
}

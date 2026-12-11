package com.keiranhaas.antrahoshiapp

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class FileSaver(private val context: Context) {

    class Target(
        val name: String,
        val mime: String,
        val stream: OutputStream,
        val uri: Uri?,
        val file: File?
    )

    fun open(name: String, mime: String): Target {
        val safeName = cleanName(name)
        val safeMime = mime.ifEmpty { "application/octet-stream" }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create file")
            val stream = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("Cannot open file")
            return Target(safeName, safeMime, stream, uri, null)
        }

        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create folder")
        val file = uniqueFile(dir, safeName)
        return Target(file.name, safeMime, FileOutputStream(file), null, file)
    }

    fun finish(target: Target) {
        target.stream.close()
        val uri = target.uri
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(uri, values, null, null)
        }
        target.file?.let {
            MediaScannerConnection.scanFile(context, arrayOf(it.absolutePath), null, null)
        }
    }

    fun abort(target: Target) {
        try {
            target.stream.close()
        } catch (_: IOException) {
        }
        target.uri?.let { context.contentResolver.delete(it, null, null) }
        target.file?.delete()
    }

    fun saveDataUrl(dataUrl: String, name: String): Target {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) throw IOException("Invalid data URL")
        val meta = dataUrl.substring(5, comma)
        val data = dataUrl.substring(comma + 1)
        val mime = meta.substringBefore(';')
        val bytes = if (meta.contains(";base64")) {
            Base64.decode(data, Base64.DEFAULT)
        } else {
            Uri.decode(data).toByteArray()
        }
        val target = open(name, mime)
        try {
            target.stream.write(bytes)
            finish(target)
        } catch (e: Exception) {
            abort(target)
            throw e
        }
        return target
    }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var index = 1
        while (file.exists()) {
            val suffix = if (ext.isEmpty()) "" else ".$ext"
            file = File(dir, "$base ($index)$suffix")
            index++
        }
        return file
    }

    companion object {
        const val FOLDER = "Antra Music"

        fun cleanName(name: String): String {
            return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "download" }
        }
    }
}

class BlobBridge(
    private val saver: FileSaver,
    private val notifier: DownloadNotifier
) {

    private class Session(
        val target: FileSaver.Target,
        val notificationId: Int,
        val total: Long
    ) {
        var written = 0L
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val hints = ConcurrentHashMap<String, String>()

    val isBusy: Boolean
        get() = sessions.isNotEmpty()

    fun takeHint(url: String): String? = hints.remove(url)

    @JavascriptInterface
    fun hint(url: String, name: String) {
        if (name.isNotBlank()) hints[url] = name
    }

    @JavascriptInterface
    fun begin(name: String, mime: String, total: Double): String {
        return try {
            val finalName = if (name.contains('.')) name else URLUtil.guessFileName("", null, mime)
            val target = saver.open(finalName, mime)
            val id = UUID.randomUUID().toString()
            val session = Session(target, notifier.newId(), total.toLong())
            sessions[id] = session
            notifier.show(
                session.notificationId,
                notifier.buildProgress(target.name, 0, session.total, 0, null)
            )
            id
        } catch (e: Exception) {
            notifier.failed(notifier.newId(), name.ifEmpty { null })
            ""
        }
    }

    @JavascriptInterface
    fun chunk(id: String, base64: String) {
        val session = sessions[id] ?: return
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            session.target.stream.write(bytes)
            session.written += bytes.size
            notifier.show(
                session.notificationId,
                notifier.buildProgress(session.target.name, session.written, session.total, 0, null)
            )
        } catch (e: Exception) {
            sessions.remove(id)
            saver.abort(session.target)
            notifier.failed(session.notificationId, session.target.name)
        }
    }

    @JavascriptInterface
    fun finish(id: String) {
        val session = sessions.remove(id) ?: return
        try {
            saver.finish(session.target)
            notifier.complete(
                session.notificationId,
                session.target.name,
                session.target.uri,
                session.target.mime
            )
        } catch (e: Exception) {
            saver.abort(session.target)
            notifier.failed(session.notificationId, session.target.name)
        }
    }

    @JavascriptInterface
    fun fail(id: String, message: String) {
        val session = sessions.remove(id)
        if (session != null) {
            saver.abort(session.target)
            notifier.failed(session.notificationId, session.target.name)
        } else {
            notifier.failed(notifier.newId(), null)
        }
    }
}
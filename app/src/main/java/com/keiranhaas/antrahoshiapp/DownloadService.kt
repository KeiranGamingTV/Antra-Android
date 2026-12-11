package com.keiranhaas.antrahoshiapp

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    private class Request(
        val url: String,
        val name: String,
        val mime: String,
        val userAgent: String?,
        val cookie: String?,
        val referer: String?
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private val cancelFlag = AtomicBoolean(false)
    private lateinit var notifier: DownloadNotifier
    private lateinit var saver: FileSaver
    private lateinit var cancelIntent: PendingIntent

    @Volatile
    private var current: Notification? = null

    @Volatile
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        notifier = DownloadNotifier(this)
        saver = FileSaver(this)
        cancelIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            cancelFlag.set(true)
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra(EXTRA_URL)
        if (intent == null || url == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val request = Request(
            url,
            intent.getStringExtra(EXTRA_NAME).orEmpty().ifEmpty { "download" },
            intent.getStringExtra(EXTRA_MIME).orEmpty(),
            intent.getStringExtra(EXTRA_USER_AGENT),
            intent.getStringExtra(EXTRA_COOKIE),
            intent.getStringExtra(EXTRA_REFERER)
        )
        pending.incrementAndGet()
        val notification = current ?: notifier.buildProgress(request.name, 0, 0, 0, cancelIntent)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, FOREGROUND_ID, notification, type)
        executor.execute { process(request) }
        return START_NOT_STICKY
    }

    private fun process(request: Request) {
        cancelFlag.set(false)
        val doneId = notifier.newId()
        var target: FileSaver.Target? = null
        try {
            val connection = (URL(request.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                request.userAgent?.let { setRequestProperty("User-Agent", it) }
                request.cookie?.let { setRequestProperty("Cookie", it) }
                request.referer?.let { setRequestProperty("Referer", it) }
            }
            if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
            val total = connection.contentLengthLong
            val mime = request.mime.ifEmpty {
                connection.contentType?.substringBefore(';').orEmpty()
            }
            val opened = saver.open(request.name, mime)
            target = opened
            publish(opened.name, 0, total)
            connection.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                var last = 0L
                while (true) {
                    if (cancelFlag.get()) throw CancellationException()
                    val read = input.read(buffer)
                    if (read < 0) break
                    opened.stream.write(buffer, 0, read)
                    done += read
                    val now = SystemClock.elapsedRealtime()
                    if (now - last > 500) {
                        last = now
                        publish(opened.name, done, total)
                    }
                }
            }
            saver.finish(opened)
            notifier.complete(doneId, opened.name, opened.uri, opened.mime)
        } catch (e: CancellationException) {
            target?.let { saver.abort(it) }
        } catch (e: Exception) {
            target?.let { saver.abort(it) }
            notifier.failed(doneId, request.name)
        } finally {
            if (pending.decrementAndGet() == 0) {
                current = null
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
    }

    private fun publish(name: String, done: Long, total: Long) {
        val notification = notifier.buildProgress(name, done, total, pending.get() - 1, cancelIntent)
        current = notification
        notifier.show(FOREGROUND_ID, notification)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val FOREGROUND_ID = 1
        private const val ACTION_CANCEL = "com.keiranhaas.antrahoshiapp.CANCEL_DOWNLOAD"
        private const val EXTRA_URL = "url"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_MIME = "mime"
        private const val EXTRA_USER_AGENT = "user_agent"
        private const val EXTRA_COOKIE = "cookie"
        private const val EXTRA_REFERER = "referer"

        fun start(
            context: Context,
            url: String,
            name: String,
            mime: String,
            userAgent: String?,
            cookie: String?,
            referer: String?
        ) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_MIME, mime)
                .putExtra(EXTRA_USER_AGENT, userAgent)
                .putExtra(EXTRA_COOKIE, cookie)
                .putExtra(EXTRA_REFERER, referer)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
package com.keiranhaas.antrahoshiapp

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

class DownloadNotifier(private val context: Context) {

    private val manager = NotificationManagerCompat.from(context)
    private val ids = AtomicInteger(1000)

    init {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_PROGRESS, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.channel_progress))
                .setShowBadge(false)
                .build()
        )
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_DONE, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.channel_done))
                .build()
        )
    }

    fun newId(): Int = ids.incrementAndGet()

    @SuppressLint("MissingPermission")
    fun show(id: Int, notification: Notification) {
        if (manager.areNotificationsEnabled()) manager.notify(id, notification)
    }

    fun buildProgress(
        name: String,
        done: Long,
        total: Long,
        queued: Int,
        cancel: PendingIntent?
    ): Notification {
        val percent = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
        var status = if (total > 0) {
            context.getString(
                R.string.notif_progress,
                Formatter.formatShortFileSize(context, done),
                Formatter.formatShortFileSize(context, total)
            )
        } else {
            Formatter.formatShortFileSize(context, done)
        }
        if (queued > 0) status += " · " + context.getString(R.string.notif_queued, queued)
        val smallTitle = if (total > 0) "$name · $percent%" else name
        val indeterminate = total <= 0

        val builder = base(
            CHANNEL_PROGRESS,
            name,
            status,
            view(name, status, percent, indeterminate, showBar = true, compact = false),
            view(smallTitle, status, percent, indeterminate, showBar = true, compact = true)
        )
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (cancel != null) {
            builder.addAction(0, context.getString(R.string.notif_cancel), cancel)
        }
        return builder.build()
    }

    fun complete(id: Int, name: String, uri: Uri?, mime: String) {
        val open = if (uri != null) {
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime.ifEmpty { "*/*" })
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pending = PendingIntent.getActivity(
            context,
            id,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val status = context.getString(R.string.notif_saved, FileSaver.FOLDER)
        val notification = base(
            CHANNEL_DONE,
            name,
            status,
            view(name, status, 100, false, showBar = true, compact = false),
            view(name, status, 100, false, showBar = false, compact = true)
        )
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOngoing(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        show(id, notification)
    }

    fun failed(id: Int, name: String?) {
        val title = name ?: context.getString(R.string.notif_failed_name)
        val status = context.getString(R.string.notif_failed)
        val notification = base(
            CHANNEL_DONE,
            title,
            status,
            view(title, status, 0, false, showBar = false, compact = false),
            view(title, status, 0, false, showBar = false, compact = true)
        )
            .setAutoCancel(true)
            .setOngoing(false)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        show(id, notification)
    }

    private fun base(
        channel: String,
        title: String,
        text: String,
        big: RemoteViews,
        small: RemoteViews
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_antra_mark)
            .setColor(ContextCompat.getColor(context, R.color.antra_cyan))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(small)
            .setCustomBigContentView(big)
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
    }

    private fun view(
        title: String,
        status: String,
        progress: Int,
        indeterminate: Boolean,
        showBar: Boolean,
        compact: Boolean
    ): RemoteViews {
        return RemoteViews(context.packageName, R.layout.notification_download).apply {
            setTextViewText(R.id.notifTitle, title)
            setTextViewText(R.id.notifStatus, status)
            setProgressBar(R.id.notifProgress, 100, progress, indeterminate)
            setViewVisibility(R.id.notifProgress, if (showBar) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.notifStatus, if (compact) View.GONE else View.VISIBLE)
        }
    }

    private fun openApp(): PendingIntent {
        return PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        private const val CHANNEL_PROGRESS = "antra_progress"
        private const val CHANNEL_DONE = "antra_done"
    }
}
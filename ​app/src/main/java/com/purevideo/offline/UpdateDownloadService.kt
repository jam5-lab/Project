package com.purevideo.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Downloads app updates in a foreground service so the transfer can continue
 * when MainActivity is no longer visible. Progress is shown in the notification.
 */
class UpdateDownloadService : Service() {
    @Volatile private var cancelled = false
    private var downloadThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            downloadThread?.interrupt()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val url = intent?.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        cancelled = false
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("جارٍ الاتصال بخادم التحديث...", 0, true))

        downloadThread?.interrupt()
        downloadThread = thread(name = "PureVideoUpdateDownload") {
            downloadAndPrepareInstaller(url, startId)
        }
        return START_NOT_STICKY
    }

    private fun downloadAndPrepareInstaller(url: String, startId: Int) {
        val updateDir = File(cacheDir, "updates").apply { mkdirs() }
        val partialFile = File(updateDir, "PureVideo.apk.part")
        val apkFile = File(updateDir, "PureVideo.apk")
        var connection: HttpURLConnection? = null

        try {
            partialFile.delete()
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PureVideo-Android")
                setRequestProperty("Accept", "application/octet-stream")
            }

            val response = connection.responseCode
            if (response !in 200..299) throw IOException("فشل الاتصال بخادم التحديث (HTTP $response)")

            val totalBytes = connection.contentLengthLong
            val startedAt = System.currentTimeMillis()
            var downloaded = 0L
            var lastUpdate = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partialFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("أُلغي تنزيل التحديث")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count

                        val now = System.currentTimeMillis()
                        if (now - lastUpdate >= 500) {
                            lastUpdate = now
                            val percent = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            } else -1
                            val seconds = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                            val speed = downloaded / seconds / (1024.0 * 1024.0)
                            val sizeText = if (totalBytes > 0) {
                                "${formatMb(downloaded)} / ${formatMb(totalBytes)} MB"
                            } else {
                                "${formatMb(downloaded)} MB"
                            }
                            val detail = if (percent >= 0) {
                                "$percent% • $sizeText • ${"%.2f".format(java.util.Locale.US, speed)} MB/s"
                            } else {
                                "$sizeText • ${"%.2f".format(java.util.Locale.US, speed)} MB/s"
                            }
                            updateNotification(detail, percent, totalBytes <= 0)
                        }
                    }
                    output.flush()
                }
            }

            if (!partialFile.exists() || partialFile.length() < 1_000_000L) {
                throw IOException("ملف التحديث غير مكتمل")
            }
            if (totalBytes > 0 && partialFile.length() != totalBytes) {
                throw IOException("اكتمل اتصال التنزيل بملف ناقص. أعيدي المحاولة.")
            }
            if (cancelled) throw InterruptedException("أُلغي تنزيل التحديث")

            if (apkFile.exists()) apkFile.delete()
            if (!partialFile.renameTo(apkFile)) throw IOException("تعذر حفظ ملف التحديث")

            val apkUri: Uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val installPendingIntent = PendingIntent.getActivity(
                this,
                142,
                installIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val complete = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("اكتمل تنزيل تحديث PureVideo")
                .setContentText("${formatMb(apkFile.length())} MB — اضغطي هنا لفتح التثبيت")
                .setContentIntent(installPendingIntent)
                .setAutoCancel(false)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, complete)
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        } catch (error: InterruptedException) {
            partialFile.delete()
            updateNotification("أُلغي تنزيل التحديث", 0, false, finished = true)
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        } catch (error: Exception) {
            partialFile.delete()
            updateNotification("تعذر تنزيل التحديث: ${error.message ?: "خطأ في الاتصال"}", 0, false, finished = true)
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        } finally {
            connection?.disconnect()
        }
    }

    private fun updateNotification(text: String, percent: Int, indeterminate: Boolean, finished: Boolean = false) {
        val cancelIntent = Intent(this, UpdateDownloadService::class.java).apply { action = ACTION_CANCEL }
        val cancelPendingIntent = PendingIntent.getService(
            this, 143, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (finished) "تحديث PureVideo" else "جارٍ تنزيل تحديث PureVideo")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setOngoing(!finished)
            .setAutoCancel(finished)

        if (percent >= 0 && !indeterminate) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        if (!finished) builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "إلغاء التنزيل",
            cancelPendingIntent
        )
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, builder.build())
    }

    private fun buildNotification(text: String, percent: Int, indeterminate: Boolean): Notification {
        val cancelIntent = Intent(this, UpdateDownloadService::class.java).apply { action = ACTION_CANCEL }
        val cancelPendingIntent = PendingIntent.getService(
            this, 143, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("جارٍ تنزيل تحديث PureVideo")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, indeterminate)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إلغاء التنزيل", cancelPendingIntent)
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "تحديثات PureVideo",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "نسبة وسرعة تنزيل تحديثات التطبيق" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(java.util.Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

    override fun onDestroy() {
        cancelled = true
        downloadThread?.interrupt()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.purevideo.offline.action.START_UPDATE_DOWNLOAD"
        const val ACTION_CANCEL = "com.purevideo.offline.action.CANCEL_UPDATE_DOWNLOAD"
        const val EXTRA_URL = "update_url"
        private const val CHANNEL_ID = "purevideo_updates"
        private const val NOTIFICATION_ID = 142
    }
}

package com.pavliha.camview

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.IBinder

class RecordingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val since = intent?.getLongExtra(EXTRA_SINCE, 0L)?.takeIf { it > 0 } ?: System.currentTimeMillis()
        startForeground(RECORDING_ID, recordingNotification(intent?.getStringExtra(EXTRA_CAMERA).orEmpty(), since), serviceType())
        return START_NOT_STICKY
    }

    private fun serviceType(): Int =
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }

    private fun recordingNotification(camera: String, since: Long): Notification =
        Notification.Builder(this, channel(this, CHANNEL_RECORDING, "Recording", NotificationManager.IMPORTANCE_LOW))
            .setSmallIcon(R.drawable.ic_videocam)
            .setColor(getColor(R.color.rec))
            .setContentTitle("Recording")
            .setContentText(camera)
            .setWhen(since)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stop),
                    "Stop recording",
                    PendingIntent.getBroadcast(this, 0, Intent(ACTION_STOP_RECORDING).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE),
                ).build(),
            )
            .build()

    companion object {
        const val ACTION_STOP_RECORDING = "com.pavliha.camview.STOP_RECORDING"
        private const val EXTRA_CAMERA = "camera"
        private const val EXTRA_SINCE = "since"
        private const val CHANNEL_RECORDING = "recording"
        private const val CHANNEL_SAVED = "saved"
        private const val RECORDING_ID = 1
        private const val SAVED_ID = 2

        fun start(context: Context, camera: String, since: Long) {
            context.startForegroundService(
                Intent(context, RecordingService::class.java).putExtra(EXTRA_CAMERA, camera).putExtra(EXTRA_SINCE, since),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecordingService::class.java))
        }

        fun notifySaved(context: Context, video: Uri, title: String) {
            val watch = Intent(Intent.ACTION_VIEW)
                .setDataAndType(video, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val notification = Notification.Builder(context, channel(context, CHANNEL_SAVED, "Saved recordings", NotificationManager.IMPORTANCE_DEFAULT))
                .setSmallIcon(R.drawable.ic_videocam)
                .setColor(context.getColor(R.color.accent))
                .setContentTitle(title)
                .setContentText("Tap to watch")
                .setContentIntent(PendingIntent.getActivity(context, 1, watch, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(SAVED_ID, notification)
        }

        private fun channel(context: Context, id: String, name: String, importance: Int): String {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(id, name, importance))
            return id
        }
    }
}

package de.baumann.browser.ai.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import de.baumann.browser.R
import de.baumann.browser.activity.BrowserActivity
import de.baumann.browser.ai.SkyBrowserApp

/**
 * Keeps SkyBrowser AI tasks alive in the background when the user switches apps,
 * displaying a live notification with Pause/Resume and Stop controls.
 */
class AgentForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel(this)
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runner = (application as? SkyBrowserApp)?.agentRunner
        when (intent?.action) {
            ACTION_PAUSE -> runner?.pauseTask()
            ACTION_RESUME -> runner?.resumeTask()
            ACTION_STOP -> {
                isRunning = false
                runner?.stopTask("Stopped from notification")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_HIDE -> {
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "SkyBrowser AI"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Agent task running…"
        val isPaused = intent?.getBooleanExtra(EXTRA_PAUSED, false) ?: false

        val notification = buildNotification(this, title, text, isPaused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "skybrowser_agent_tasks"
        const val NOTIFICATION_ID = 4201
        const val ACTION_UPDATE = "de.baumann.browser.ai.action.UPDATE"
        const val ACTION_PAUSE = "de.baumann.browser.ai.action.PAUSE"
        const val ACTION_RESUME = "de.baumann.browser.ai.action.RESUME"
        const val ACTION_STOP = "de.baumann.browser.ai.action.STOP"
        const val ACTION_HIDE = "de.baumann.browser.ai.action.HIDE"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PAUSED = "paused"
        const val EXTRA_OPEN_AGENT = "open_sky_agent"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.sky_agent_notif_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.sky_agent_notif_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            title: String,
            text: String,
            isPaused: Boolean
        ): Notification {
            val openIntent = Intent(context, BrowserActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_AGENT, true)
            }
            val openPending = PendingIntent.getActivity(
                context,
                100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val toggleIntent = Intent(context, AgentForegroundService::class.java).apply {
                action = if (isPaused) ACTION_RESUME else ACTION_PAUSE
            }
            val togglePending = PendingIntent.getService(
                context,
                101,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            val stopPending = PendingIntent.getService(
                context,
                102,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sky_agent)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .addAction(0, if (isPaused) "Resume" else "Pause", togglePending)
                .addAction(0, "Stop", stopPending)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }

        fun showOrUpdate(context: Context, title: String, text: String, isPaused: Boolean) {
            runCatching {
                ensureChannel(context)
                if (isRunning) {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    if (nm != null) {
                        nm.notify(NOTIFICATION_ID, buildNotification(context, title, text, isPaused))
                        return@runCatching
                    }
                }
                val intent = Intent(context, AgentForegroundService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_TEXT, text)
                    putExtra(EXTRA_PAUSED, isPaused)
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun hide(context: Context) {
            runCatching {
                isRunning = false
                context.stopService(Intent(context, AgentForegroundService::class.java))
            }
        }
    }
}

package ru.pairfiles.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/* Постоянное уведомление, пока крутится локальный сервер.
   Действия кнопок обрабатывает ServerActionsReceiver (броадкасты):
   getService из шторки на ряде прошивок не стартует фоновый сервис
   и откатывается к открытию приложения — этим и был вызван баг */
class ServerService : Service() {

    companion object {
        private const val CH_ID = "pairfiles_server"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "ru.pairfiles.app.action.STOP_SERVER"
        const val ACTION_COPY = "ru.pairfiles.app.action.COPY_URL"

        fun start(ctx: Context) {
            val i = Intent(ctx, ServerService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ServerService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "Локальный сервер", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Показывается, пока запущена локальная сессия"
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())
        return START_NOT_STICKY
    }

    /* действие кнопки уведомления → броадкаст приёмнику */
    private fun actionPending(action: String, reqCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this, reqCode,
            Intent(this, ServerActionsReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val url = MainActivity.activeServer?.primaryUrl() ?: ""

        val openPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_OPEN_LOCAL, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val copyPi = actionPending(ACTION_COPY, 3)
        val stopPi = actionPending(ACTION_STOP, 2)

        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ID)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PairFiles: локальный сервер запущен")
            .setContentText(if (url.isNotEmpty()) "Адрес: $url" else "Файлы передаются по Wi-Fi")
            .setOngoing(true)
            .setContentIntent(openPi)
        b.addAction(0, "Открыть", openPi)
        b.addAction(0, "Копировать", copyPi)
        b.addAction(0, "Отключить", stopPi)
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

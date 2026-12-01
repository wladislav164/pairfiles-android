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
   «Отключить» — броадкаст в ServerActionsReceiver (работает из шторки
   без запуска чего-либо в фоне). «Копировать» — открытие активности:
   буфер обмена на Android 10+ доступен только приложению в фокусе,
   запись из фонового приёмника молча не срабатывает */
class ServerService : Service() {

    companion object {
        private const val CH_ID = "pairfiles_server"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "ru.pairfiles.app.action.STOP_SERVER"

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

    /* действие «Отключить» уведомления → броадкаст приёмнику */
    private fun stopPending(): PendingIntent =
        PendingIntent.getBroadcast(
            this, 2,
            Intent(this, ServerActionsReceiver::class.java).setAction(ACTION_STOP),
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

        /* «Копировать» открывает приложение с флагом: активность в фокусе
           кладёт адрес в буфер и сразу показывает тост */
        val copyPi = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_URL_COPIED, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ID)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PairFiles: локальный сервер запущен")
            .setContentText(if (url.isNotEmpty()) "Адрес: $url" else "Файлы передаются по Wi-Fi")
            .setOngoing(true)
            .setContentIntent(openPi)
        b.addAction(0, "Открыть", openPi)
        b.addAction(0, "Копировать", copyPi)
        b.addAction(0, "Отключить", stopPending())
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

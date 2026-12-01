package ru.pairfiles.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/* Постоянное уведомление, пока крутится локальный сервер:
   «PairFiles: локальный сервер запущен» + адрес + кнопки
   «Открыть», «Копировать» и «Отключить». Сам сервер держится
   в статическом поле MainActivity.activeServer — его создаёт
   мост, а сервис только показывает уведомление, копирует адрес
   и умеет гасить сессию */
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

    /* FIX: копирование адреса вынесено в отдельное действие сервиса —
       кнопка «Копировать» в шторке кладёт URL сервера в буфер.
       Тост из сервиса показать нельзя (нет активности), поэтому
       при следующем открытии приложения MainActivity покажет
       «Адрес скопирован» по флагу EXTRA_URL_COPIED */
    private fun copyUrl() {
        val url = MainActivity.activeServer?.primaryUrl() ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("PairFiles", url))
        MainActivity.urlCopiedPending = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /* «Отключить» из шторки: гасим сервер и убираем уведомление */
        if (intent?.action == ACTION_STOP) {
            MainActivity.activeServer?.stop()
            MainActivity.activeServer = null
            stopSelf()
            return START_NOT_STICKY
        }
        /* «Копировать» из шторки: кладём адрес в буфер */
        if (intent?.action == ACTION_COPY) {
            copyUrl()
            /* перерисовываем уведомление, чтобы оно не «зависло» */
            startForeground(NOTIF_ID, buildNotification())
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification())
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val url = MainActivity.activeServer?.primaryUrl() ?: ""

        /* «Открыть»: не просто запускаем приложение, а просим его
           сразу открыть страницу сессии (флаг EXTRA_OPEN_LOCAL) */
        val openPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_OPEN_LOCAL, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        /* «Копировать»: сервис сам кладёт URL в буфер обмена */
        val copyPi = PendingIntent.getService(
            this, 3,
            Intent(this, ServerService::class.java).setAction(ACTION_COPY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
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
        b.addAction(0, "Отключить", stopPi)
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

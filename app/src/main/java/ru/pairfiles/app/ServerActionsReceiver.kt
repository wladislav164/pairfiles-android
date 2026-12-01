package ru.pairfiles.app

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent

/* Действия уведомления: «Отключить» и «Копировать».
   BroadcastReceiver не запускает сервис и не зависит от того,
   жив ли он — сработает даже если система убила ServerService */
class ServerActionsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ServerService.ACTION_STOP -> {
                MainActivity.activeServer?.stop()
                MainActivity.activeServer = null
                ServerService.stop(context)
            }
            ServerService.ACTION_COPY -> {
                val url = MainActivity.activeServer?.primaryUrl() ?: return
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PairFiles", url))
                MainActivity.urlCopiedPending = true
            }
        }
    }
}

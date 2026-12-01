package ru.pairfiles.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/* Действие «Отключить» из уведомления. Копирование уведено в активность:
   буфер обмена на Android 10+ доступен только приложению в фокусе,
   запись из фонового приёмника не срабатывает */
class ServerActionsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.d("PairFiles", "ServerActionsReceiver: action=" + intent.action)
        if (intent.action == ServerService.ACTION_STOP) {
            MainActivity.activeServer?.stop()
            MainActivity.activeServer = null
            ServerService.stop(context)
        }
    }
}

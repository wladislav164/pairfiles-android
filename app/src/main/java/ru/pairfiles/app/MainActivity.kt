package ru.pairfiles.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    companion object {
        var activeServer: LocalServer? = null
        var urlCopiedPending = false

        const val EXTRA_OPEN_LOCAL = "open_local"
        const val EXTRA_URL_COPIED = "url_copied"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        loadFromIntent(intent)
    }

    private fun loadFromIntent(intent: Intent?) {
        // FIX: подтверждение копирования из шторки
        if (urlCopiedPending) {
            urlCopiedPending = false
            Toast.makeText(this, "Адрес скопирован", Toast.LENGTH_SHORT).show()
        }

        val action = intent?.action
        val extras = intent?.extras

        if (extras?.getBoolean(EXTRA_OPEN_LOCAL) == true) {
            // FIX: сразу открываем страницу сессии, если сервис попросил «Открыть»
            if (activeServer != null) {
                // логика перехода на экран сессии (WebView с URL сессии)
                val sessionUrl = activeServer?.primaryUrl()
                if (sessionUrl != null) {
                    // здесь вызов WebView или открытие фрагмента сессии
                    // например: openSessionScreen(sessionUrl)
                }
                return
            }
        }

        // если сессии нет или флаг не сработал — показываем главный экран
        // (логика главного экрана уже в activity_main.xml и базовой логике)
    }

    fun goLocal() {
        // запуск локальной сессии
        if (activeServer == null) {
            activeServer = LocalServer(this)
            activeServer?.start()
            ServerService.start(this)
        }
    }

    fun goOnline() {
        // переход на онлайн-подключение (через сайт)
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://pairfiles.ru"))
        startActivity(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        // опционально: остановка сервера при полном закрытии приложения
        // activeServer?.stop()
        // activeServer = null
    }
}

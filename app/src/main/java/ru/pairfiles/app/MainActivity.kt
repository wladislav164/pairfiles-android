package ru.pairfiles.app

import android.Manifest
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    companion object {
        const val FILE_CHOOSER = 1001
        const val PICK_FILES = 102
        const val PICK_FOLDER = 103
        const val REQ_WRITE = 104
        const val REQ_NOTIF = 105
        val LOCAL_IP = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        const val API_URL = "https://pairfiles.ru/api.php"

        /* флаг из уведомления «Открыть» — активность должна
           сразу показать страницу сессии, а не главный экран */
        const val EXTRA_OPEN_LOCAL = "open_local"

        /* флаг «Копировать» из уведомления: активность открывается
           и сразу кладёт адрес в буфер — буфер на Android 10+
           доступен только приложению в фокусе */
        const val EXTRA_URL_COPIED = "url_copied"

        /* активный локальный сервер в статике: его видят и активность,
           и ServerService (уведомление в шторке) */
        var activeServer: LocalServer? = null

        /* вотчинг онлайн-сессии внутри WebView: как только сайт стёр
           pf-session (endLocal делает forgetSession) — возвращаемся
           на главный экран приложения */
        val HOME_WATCH_JS = """
            (function(){
              if (window.__pfHomeWatch) return;
              window.__pfHomeWatch = true;
              var seen = false;
              var t = setInterval(function(){
                try {
                  var v = localStorage.getItem('pf-session');
                  if (v) seen = true;
                  else if (seen) {
                    clearInterval(t);
                    if (window.PairFilesAndroid) PairFilesAndroid.goHome();
                  }
                } catch(e){}
              }, 400);
            })();
        """.trimIndent().replace("\n", " ")
    }

    /* потоковое сохранение из JS: страница отдаёт файл кусками base64,
       копим во временный файл, в конце переносим в «Загрузки/PairFiles».
       Прежний saveBlob получал весь файл одной base64-строкой — на файлах
       от ~50 МБ память переполнялась и приложение падало OOM */
    private class SaveJob(
        val file: File,
        val out: java.io.FileOutputStream,
        val name: String,
        val mime: String
    )
    private val saveJobs = java.util.Collections.synchronizedMap(HashMap<String, SaveJob>())
    private var saveSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)
        webView.setBackgroundColor(Color.parseColor("#0f1222"))

        /* targetSdk 35: edge-to-edge обязателен, statusBarColor игнорируется.
           Паддинг под системные бары кладём прямо на WebView */
        ViewCompat.setOnApplyWindowInsetsListener(webView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            /* useWideViewPort и loadWithOverviewMode убраны — они вызывали
               случайный масштаб и обрезание текста слева */
            textZoom = 100
        }

        CookieManager.getInstance().setAcceptCookie(true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host.endsWith("pairfiles.ru")) return false
                if (host == "127.0.0.1" || host == "localhost") return false
                if (LOCAL_IP.matches(host) && request.url.port in 8088..8299) return false
                openOutside(request.url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (url.contains("pairfiles.ru")) {
                    view.evaluateJavascript(HOME_WATCH_JS, null)
                }
            }

            /* сорвавшаяся загрузка — разбираем по адресату: локальная
               сессия мертва (сервер погашен, Wi-Fi отвалился) — своя
               карточка вместо системной «Не удалось открыть
               веб-страницу»; сайт pairfiles.ru недоступен — главный
               экран с тостом, как и раньше */
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                if (request.isForMainFrame &&
                    !request.url.toString().startsWith("file://")
                ) {
                    /* NEW: локальная сессия недоступна (/stop, сторож,
                       «Отключить» в шторке) — показываем свою заглушку */
                    val port = request.url.port
                    if (port in 8088..8299) {
                        runOnUiThread {
                            webView.loadUrl("file:///android_asset/local-offline.html")
                        }
                        return
                    }
                    if (request.url.host?.endsWith("pairfiles.ru") == true) {
                        runOnUiThread {
                            webView.loadUrl("file:///android_asset/home.html")
                            Toast.makeText(
                                this@MainActivity,
                                "Не удалось загрузить — проверьте интернет",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }

        webView.addJavascriptInterface(Bridge(), "PairFilesAndroid")

        webView.webChromeClient = object : WebChromeClient() {

            /* разрешения выдаём только на камеру/микрофон; буфер читаем
               напрямую в Bridge.readClipboard() */
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                runOnUiThread {
                    val grants = request.resources.filter {
                        it == android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE ||
                        it == android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE
                    }
                    if (grants.isNotEmpty()) request.grant(grants.toTypedArray())
                    else request.deny()
                }
            }

            override fun onShowFileChooser(
                view: WebView?, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params.createIntent()
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivityForResult(intent, FILE_CHOOSER)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            /* blob:- и data:-ссылки (файлы из P2P-сессии) DownloadManager
               не умеет — их обрабатывает JS-прослойка на странице через
               saveBlob. Раньше падали в catch и выдавали
               «Не удалось открыть ссылку» */
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                return@setDownloadListener
            }
            try {
                val uri = Uri.parse(url)
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(uri)
                    .setTitle(name)
                    .setMimeType(mimeType)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                /* DownloadManager не видит cookie WebView — для локального
                   сервера передаём код авторизации заголовком */
                val h = uri.host
                if (h != null && LOCAL_IP.matches(h) && uri.port in 8088..8299) {
                    activeServer?.let { req.addRequestHeader("Cookie", "pfk=" + it.authCode()) }
                }
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, "Загрузка: $name", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                openOutside(Uri.parse(url))
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })

        if (savedInstanceState == null) loadFromIntent(intent)
        else webView.restoreState(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        loadFromIntent(intent)
    }

    private fun loadFromIntent(intent: Intent?) {
        /* «Копировать» из шторки: активность в фокусе — буфер пишется
           гарантированно, тост сразу */
        if (intent?.getBooleanExtra(EXTRA_URL_COPIED, false) == true) {
            val url = activeServer?.primaryUrl()
            if (url != null) {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("PairFiles", url))
                    Toast.makeText(this, "Адрес скопирован", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "Не удалось скопировать", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Сессия уже завершена", Toast.LENGTH_SHORT).show()
            }
        }

        val action = intent?.action
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
            handleShare(intent)
            return
        }
        val uri = intent?.data
        if (uri != null && (uri.host?.endsWith("pairfiles.ru") == true)) {
            webView.loadUrl(uri.toString())
            return
        }
        /* «Открыть» из уведомления — сразу на страницу сессии */
        if (intent?.getBooleanExtra(EXTRA_OPEN_LOCAL, false) == true) {
            val s = activeServer
            if (s != null) {
                val url = s.primaryUrl()
                if (url != null) {
                    webView.loadUrl(url)
                    return
                }
            }
            /* сервера уже нет (сессию погасили) — просто главный экран */
            webView.loadUrl("file:///android_asset/home.html")
            return
        }
        if (webView.url.isNullOrBlank() || (webView.url ?: "").startsWith("file")) {
            webView.loadUrl("file:///android_asset/home.html")
        }
    }

    private fun handleShare(intent: Intent) {
        val uris = ArrayList<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val list: ArrayList<Uri>? =
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            list?.let { uris.addAll(it) }
        } else {
            val u: Uri? =
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            u?.let { uris.add(it) }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "Файл не найден в передаче", Toast.LENGTH_SHORT).show()
            webView.loadUrl("file:///android_asset/home.html")
            return
        }
        val s = ensureLocalServer()
        if (s == null) {
            Toast.makeText(this, "Не удалось запустить локальный сервер", Toast.LENGTH_SHORT).show()
            return
        }
        var added = 0
        for (u in uris) {
            var name = "файл"
            var size = -1L
            try {
                contentResolver.query(u, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
            } catch (e: Exception) {
            }
            s.addEntry(u, name, size)
            added++
        }
        Toast.makeText(this, "Файлов в сессии: $added — открой адрес на втором устройстве", Toast.LENGTH_LONG).show()
        val url = s.primaryUrl()
        if (url != null) webView.loadUrl(url) else webView.loadUrl("file:///android_asset/home.html")
    }

    /* единая точка запуска локального сервера: создаёт при необходимости
       и поднимает фоновый сервис с уведомлением в шторке */
    private fun ensureLocalServer(): LocalServer? {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF
            )
        }
        if (activeServer == null) {
            activeServer = try {
                LocalServer.start(applicationContext)
            } catch (e: Exception) {
                null
            }
        }
        val s = activeServer ?: return null
        /* сессия завершилась извне (/stop со второго устройства или таймаут
           неактивности в LocalServer): снимаем уведомление и сбрасываем
           активный сервер — onResume вернёт интерфейс на главный экран */
        s.onEnded = Runnable {
            activeServer = null
            ServerService.stop(applicationContext)
        }
        ServerService.start(this)
        return s
    }

    override fun onResume() {
        super.onResume()
        /* если сессию погасили извне (/stop из браузера, «Отключить»
           в шторке, таймаут) — возвращаем интерфейс на главный экран */
        if (activeServer == null) {
            val u = webView.url
            if (!u.isNullOrBlank() && !u.startsWith("file") && !u.contains("pairfiles.ru")) {
                webView.loadUrl("file:///android_asset/home.html")
            }
        }
    }

    private fun openOutside(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == FILE_CHOOSER) {
            val callback = filePathCallback
            filePathCallback = null
            if (resultCode == RESULT_OK && data != null) {
                val uris = ArrayList<Uri>()
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
                }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                callback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            } else {
                callback?.onReceiveValue(null)
            }
            return
        }
        if (requestCode == PICK_FILES && resultCode == RESULT_OK && data != null) {
            val s = activeServer ?: return
            val uris = ArrayList<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
            }
            if (uris.isEmpty()) data.data?.let { uris.add(it) }
            var added = 0
            for (u in uris) {
                var name = "файл"
                var size = -1L
                try {
                    contentResolver.query(u, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                            if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                        }
                    }
                } catch (e: Exception) {
                }
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                }
                s.addEntry(u, name, size)
                added++
            }
            if (added > 0) Toast.makeText(this, "Добавлено файлов: $added", Toast.LENGTH_SHORT).show()
            callJs("window.pfPicked && window.pfPicked()")
            return
        }
        if (requestCode == PICK_FOLDER && resultCode == RESULT_OK && data != null) {
            val tree = data.data ?: return
            val s = activeServer ?: return
            try {
                contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
            }
            val out = ArrayList<Pair<Uri, Pair<String, Long>>>()
            walkTree(tree, "", out)
            for ((u, meta) in out) {
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                }
                s.addEntry(u, meta.first, meta.second)
            }
            Toast.makeText(this, "Из папки добавлено файлов: ${out.size}", Toast.LENGTH_SHORT).show()
            callJs("window.pfPicked && window.pfPicked()")
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    /* обход дерева документов SAF: все файлы внутри выбранной папки,
       включая вложенные подпапки; имена — с относительным путём */
    private fun walkTree(tree: Uri, relPath: String, out: MutableList<Pair<Uri, Pair<String, Long>>>) {
        try {
            val docId = DocumentsContract.getDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            contentResolver.query(children, null, null, null, null)?.use { c ->
                val iId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val iMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val iSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (c.moveToNext()) {
                    val id = if (iId >= 0) c.getString(iId) else continue
                    val name = if (iName >= 0) c.getString(iName) ?: "файл" else "файл"
                    val mime = if (iMime >= 0) c.getString(iMime) else ""
                    val size = if (iSize >= 0 && !c.isNull(iSize)) c.getLong(iSize) else -1L
                    val child = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val rel = if (relPath.isEmpty()) name else "$relPath/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walkTree(child, rel, out)
                    } else {
                        out.add(child to (rel to size))
                    }
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun callJs(js: String) {
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        activeServer?.stop()
        activeServer = null
        ServerService.stop(this)
        super.onDestroy()
    }

    /* «фото (1).jpg» вместо перезаписи существующего файла — для Android ниже 10 */
    private fun uniqueName(dir: File, name: String): String {
        var f = File(dir, name)
        if (!f.exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) { f = File(dir, "$base ($i)$ext"); i++ }
        return f.name
    }

    /* ---------- JS-мост ---------- */

    inner class Bridge {

        @JavascriptInterface
        fun netType(): String {
            return try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
                    else -> "none"
                }
            } catch (e: Exception) {
                "none"
            }
        }

        /* стабильный идентификатор устройства для «устройств в одной сети»
           (сервер ждёт 16..64 hex-символов) */
        @JavascriptInterface
        fun deviceId(): String {
            val p = getSharedPreferences("pairfiles", Context.MODE_PRIVATE)
            var did = p.getString("did", null)
            if (did == null) {
                did = java.util.UUID.randomUUID().toString().replace("-", "")
                p.edit().putString("did", did).apply()
            }
            return did
        }

        @JavascriptInterface
        fun label(): String {
            val m = Build.MODEL ?: "Android"
            return if (m.length > 60) m.substring(0, 60) else m
        }

        /* чтение буфера через мост — navigator.clipboard.readText()
           в WebView ненадёжен. Сайт сначала пробует мост, потом API */
        @JavascriptInterface
        fun readClipboard(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
            } catch (e: Exception) {
                ""
            }
        }

        /* универсальный POST к api.php: JS передаёт action и параметры JSON-ом.
           Ответ — сырой JSON сервера. JavaBridge-поток не main, сеть тут разрешена */
        @JavascriptInterface
        fun apiPost(action: String, paramsJson: String): String {
            return try {
                val params = JSONObject(paramsJson)
                val sb = StringBuilder()
                sb.append("action=").append(URLEncoder.encode(action, "UTF-8"))
                val keys = params.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    sb.append("&").append(URLEncoder.encode(k, "UTF-8"))
                        .append("=").append(URLEncoder.encode(params.optString(k), "UTF-8"))
                }
                val body = sb.toString().toByteArray(Charsets.UTF_8)
                val conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    connectTimeout = 10000
                    readTimeout = 10000
                }
                conn.outputStream.use { it.write(body) }
                conn.inputStream.bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                /* вместо заглушки — реальная причина ошибки */
                val detail = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                "{\"ok\":false,\"error\":" + JSONObject.quote("Сеть: " + detail.take(120)) + "}"
            }
        }

        /* возврат на главный экран приложения (вызывается вотчером после
           завершения онлайн-сессии и кнопкой «Завершить» в локальном режиме) */
        @JavascriptInterface
        fun goHome() {
            runOnUiThread { webView.loadUrl("file:///android_asset/home.html") }
        }

        @JavascriptInterface
        fun startLocal(): String {
            val s = ensureLocalServer() ?: return "ERR"
            return s.primaryUrl() ?: "ERR"
        }

        @JavascriptInterface
        fun stopLocal(): String {
            activeServer?.stop()
            activeServer = null
            ServerService.stop(this@MainActivity)
            return "ok"
        }

        @JavascriptInterface
        fun localUrl(): String {
            return activeServer?.urlsJson() ?: "[]"
        }

        @JavascriptInterface
        fun pickFiles(): String {
            if (activeServer == null) return "ERR"
            runOnUiThread {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                startActivityForResult(picker, PICK_FILES)
            }
            return "ok"
        }

        @JavascriptInterface
        fun pickFolder(): String {
            if (activeServer == null) return "ERR"
            runOnUiThread {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER)
            }
            return "ok"
        }

        /* сохранение файла, полученного по P2P. Страница отдаёт
           содержимое base64-строкой (data-URL или чистый base64) из
           blob-ссылки, мы расшифровываем и пишем в «Загрузки/PairFiles» —
           тем же путём, что и локальный режим.
           ВНИМАНИЕ: для больших файлов (>~40 МБ) не использовать —
           вся строка держится в памяти. Страница должна идти через
           saveBegin/saveChunk/saveEnd */
        @JavascriptInterface
        fun saveBlob(name: String, base64Data: String): String {
            if (base64Data.isEmpty()) return "ERR"

            if (Build.VERSION.SDK_INT < 29 &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE
                )
                return "PERM"
            }

            Thread {
                var status = "ok"
                try {
                    /* JS может прислать полный data-URL вида
                       "data:image/png;base64,iVBORw..." — отрезаем префикс */
                    var clean = base64Data
                    val comma = clean.indexOf(',')
                    if (clean.startsWith("data:") && comma >= 0) clean = clean.substring(comma + 1)

                    val data = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)

                    val safeName = name.ifBlank { "файл" }
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues()
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                        values.put(MediaStore.MediaColumns.MIME_TYPE, LocalServer.mimeFor(safeName))
                        values.put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/PairFiles"
                        )
                        val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw Exception("insert failed")
                        contentResolver.openOutputStream(dest)?.use { it.write(data) }
                            ?: throw Exception("no stream")
                    } else {
                        val dir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "PairFiles"
                        )
                        dir.mkdirs()
                        File(dir, safeName).writeBytes(data)
                    }
                } catch (e: Exception) {
                    status = "ERR"
                }
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        if (status == "ok") "Сохранено: Загрузки/PairFiles" else "Ошибка сохранения",
                        Toast.LENGTH_SHORT
                    ).show()
                    webView.evaluateJavascript(
                        "window.onPairFilesSaved && window.onPairFilesSaved(" +
                            JSONObject.quote(name) + ",'$status')", null
                    )
                }
            }.start()
            return "started"
        }

        /* сохранение в «Загрузки/PairFiles» идёт в фоне: JavaBridge не
           блокируется, прогресс страницы сообщает onPairFilesProgress,
           результат — onPairFilesSaved */
        @JavascriptInterface
        fun saveIncoming(id: String): String {
            val s = activeServer ?: return "ERR"
            val name = s.entryName(id) ?: return "ERR"
            val size = s.entrySize(id)

            if (Build.VERSION.SDK_INT < 29 &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE
                )
                return "PERM"
            }

            Thread {
                var status = "ok"
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues()
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        values.put(MediaStore.MediaColumns.MIME_TYPE, LocalServer.mimeFor(name))
                        values.put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/PairFiles"
                        )
                        val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw Exception("insert failed")
                        contentResolver.openOutputStream(dest)?.use { o ->
                            copyWithProgress(s.openStream(id), o, id, size)
                        } ?: throw Exception("no stream")
                    } else {
                        val dir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "PairFiles"
                        )
                        dir.mkdirs()
                        val f = File(dir, name)
                        f.outputStream().use { o ->
                            copyWithProgress(s.openStream(id), o, id, size)
                        }
                    }
                } catch (e: Exception) {
                    status = "ERR"
                }
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        if (status == "ok") "Сохранено: Загрузки/PairFiles" else "Ошибка сохранения",
                        Toast.LENGTH_SHORT
                    ).show()
                    webView.evaluateJavascript(
                        "window.onPairFilesSaved && window.onPairFilesSaved(" +
                            JSONObject.quote(id) + ",'$status')", null
                    )
                }
            }.start()
            return "started"
        }

        /* ---------- потоковое сохранение (файл по кускам) ---------- */

        /* открываем временный файл в кэше приложения, отдаём странице
           дескриптор. Куски дописываются на диск, в saveEnd переносим
           готовый файл в «Загрузки/PairFiles». Память расходуется
           константно, размер файла роли не играет */
        @JavascriptInterface
        fun saveBegin(name: String, mime: String): String {
            if (Build.VERSION.SDK_INT < 29 &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE
                )
                return "PERM"
            }
            val safeName = name.ifBlank { "файл" }.replace(Regex("[/\\\\?%*:|\"<>]"), "_")
            return try {
                val tmp = File(cacheDir, "pf_save_" + System.nanoTime() + ".part")
                tmp.createNewFile()
                val h = "s" + (++saveSeq)
                synchronized(saveJobs) {
                    saveJobs[h] = SaveJob(
                        tmp,
                        java.io.FileOutputStream(tmp),
                        safeName,
                        if (mime.isBlank()) LocalServer.mimeFor(safeName) else mime
                    )
                }
                h
            } catch (e: Exception) {
                "ERR"
            }
        }

        /* один кусок base64 — декодируем и дописываем в конец */
        @JavascriptInterface
        fun saveChunk(handle: String, base64Chunk: String): String {
            if (handle.isBlank() || base64Chunk.isBlank()) return "ERR"
            return try {
                val job = synchronized(saveJobs) { saveJobs[handle] } ?: return "ERR"
                val data = android.util.Base64.decode(base64Chunk, android.util.Base64.NO_WRAP)
                job.out.write(data)
                "ok"
            } catch (e: Exception) {
                "ERR"
            }
        }

        /* файл принят полностью: закрываем и переносим в «Загрузки/PairFiles» */
        @JavascriptInterface
        fun saveEnd(handle: String): String {
            val job = synchronized(saveJobs) { saveJobs.remove(handle) } ?: return "ERR"
            var status = "ok"
            try {
                job.out.flush()
                job.out.close()
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues()
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, job.name)
                    values.put(MediaStore.MediaColumns.MIME_TYPE, job.mime)
                    values.put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/PairFiles"
                    )
                    val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception("insert failed")
                    contentResolver.openOutputStream(dest)?.use { o ->
                        job.file.inputStream().use { it.copyTo(o, 65536) }
                    } ?: throw Exception("no stream")
                    job.file.delete()
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "PairFiles"
                    )
                    dir.mkdirs()
                    job.file.copyTo(File(dir, uniqueName(dir, job.name)), overwrite = false)
                    job.file.delete()
                }
            } catch (e: Exception) {
                status = "ERR"
                try { job.file.delete() } catch (e2: Exception) {}
            }
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (status == "ok") "Сохранено: Загрузки/PairFiles" else "Ошибка сохранения",
                    Toast.LENGTH_SHORT
                ).show()
                webView.evaluateJavascript(
                    "window.onPairFilesSaved && window.onPairFilesSaved(" +
                        JSONObject.quote(job.name) + ",'$status')", null
                )
            }
            return status
        }

        /* передача не дошла до конца — временный файл подчищаем */
        @JavascriptInterface
        fun saveAbort(handle: String): String {
            val job = synchronized(saveJobs) { saveJobs.remove(handle) } ?: return "ERR"
            try { job.out.close() } catch (e: Exception) {}
            job.file.delete()
            return "ok"
        }
    }

    private fun copyWithProgress(i: InputStream, o: OutputStream, id: String, total: Long) {
        val buf = ByteArray(65536)
        var done = 0L
        var nextReport = 2L * 1024 * 1024
        var n: Int
        while (i.read(buf).also { n = it } > 0) {
            o.write(buf, 0, n)
            done += n
            if (total > 0 && done >= nextReport) {
                nextReport += 2L * 1024 * 1024
                val pct = ((done * 100) / total).toInt()
                callJs("window.onPairFilesProgress && window.onPairFilesProgress(" +
                        JSONObject.quote(id) + ",$pct)")
            }
        }
        o.flush()
    }
}

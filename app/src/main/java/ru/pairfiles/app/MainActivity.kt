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
import java.io.File
import java.io.InputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var server: LocalServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)
        webView.setBackgroundColor(Color.parseColor("#0f1222"))
        window.statusBarColor = Color.parseColor("#0f1222")

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        CookieManager.getInstance().setAcceptCookie(true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host.endsWith("pairfiles.ru")) return false
                if (host == "127.0.0.1" || host == "localhost") return false
                // локальные адреса нашей же сессии открываем внутри приложения
                if (LOCAL_IP.matches(host)) {
                    if (request.url.port in 8088..8299) return false
                }
                openOutside(request.url)
                return true
            }
        }

        webView.addJavascriptInterface(Bridge(), "PairFilesAndroid")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params.createIntent()
                    // мульти-выбор: без этого флага системный диалог позволяет выбрать только один файл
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
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setMimeType(mimeType)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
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
        val uri = intent?.data
        if (uri != null && (uri.host?.endsWith("pairfiles.ru") == true)) {
            webView.loadUrl(uri.toString())
        } else if (webView.url.isNullOrBlank() || (webView.url ?: "").startsWith("file")) {
            webView.loadUrl("file:///android_asset/home.html")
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
                // несколько файлов приходят через ClipData, один — через data.data
                val uris = ArrayList<Uri>()
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                callback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            } else {
                callback?.onReceiveValue(null)
            }
            return
        }
        if (requestCode == PICK_FILES) {
            if (resultCode == RESULT_OK && data != null) {
                val s = server
                if (s != null) {
                    val uris = ArrayList<Uri>()
                    data.clipData?.let { clip ->
                        for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                    }
                    if (uris.isEmpty()) data.data?.let { uris.add(it) }
                    var added = 0
                    for (u in uris) {
                        var name = "file"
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
                        s.addPicked(u, name, size)
                        added++
                    }
                    Toast.makeText(this, "Добавлено файлов: $added", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        super.onDestroy()
    }

    private fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, "$base ($i)$ext").exists()) i++
        return "$base ($i)$ext"
    }

    private fun guessMime(name: String): String {
        val n = name.lowercase()
        val map = mapOf(
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
            "webp" to "image/webp", "svg" to "image/svg+xml", "mp3" to "audio/mpeg", "wav" to "audio/wav",
            "ogg" to "audio/ogg", "mp4" to "video/mp4", "webm" to "video/webm", "mkv" to "video/x-matroska",
            "pdf" to "application/pdf", "zip" to "application/zip", "txt" to "text/plain",
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "apk" to "application/vnd.android.package-archive"
        )
        val dot = n.lastIndexOf('.')
        if (dot < 0) return "application/octet-stream"
        return map[n.substring(dot + 1)] ?: "application/octet-stream"
    }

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

        @JavascriptInterface
        fun startLocal(): String {
            if (server == null) {
                if (Build.VERSION.SDK_INT < 29 &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread {
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 103
                        )
                    }
                    return "PERM"
                }
                server = LocalServer.start(applicationContext)
            }
            val s = server ?: return "ERR"
            return s.primaryUrl() ?: "ERR"
        }

        @JavascriptInterface
        fun stopLocal(): String {
            server?.stop()
            server = null
            return "ok"
        }

        @JavascriptInterface
        fun localUrl(): String {
            return server?.urlsJson() ?: "[]"
        }

        @JavascriptInterface
        fun pickFiles(): String {
            if (server == null) return "ERR"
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
        fun saveIncoming(id: String): String {
            val s = server ?: return "ERR"
            val name = s.entryName(id) ?: return "ERR"
            val mime = guessMime(name)
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues()
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    values.put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/PairFiles"
                    )
                    val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return "ERR"
                    val out = contentResolver.openOutputStream(dest) ?: return "ERR"
                    out.use { o ->
                        s.openStream(id).use { i: InputStream -> i.copyTo(o) }
                    }
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "PairFiles"
                    )
                    dir.mkdirs()
                    val f = File(dir, uniqueName(dir, name))
                    f.outputStream().use { o ->
                        s.openStream(id).use { i: InputStream -> i.copyTo(o) }
                    }
                }
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity, "Сохранено: Загрузки/PairFiles", Toast.LENGTH_SHORT
                    ).show()
                }
                "ok"
            } catch (e: Exception) {
                "ERR"
            }
        }
    }

    private companion object {
        const val FILE_CHOOSER = 1001
        const val PICK_FILES = 102
        val LOCAL_IP = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    }
}

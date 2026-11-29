package ru.pairfiles.app

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import android.os.Handler
import android.os.Looper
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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var server: LocalServer? = null
    private var discoverySocket: DatagramSocket? = null
    private var discoveryThread: Thread? = null
    private var announceThread: Thread? = null
    @Volatile private var discoveryRunning = false
    @Volatile private var announceRunning = false
    private var ownService: String? = null
    private val foundDevices = LinkedHashMap<String, FoundDevice>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private class FoundDevice(var name: String, var host: String?, var port: Int, var code: String?) {
        var seen: Long = System.currentTimeMillis()
    }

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

    // ---------------- выбор файлов и папок ----------------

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
                val uris = ArrayList<Uri>()
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                registerUris(uris)
            }
            return
        }
        if (requestCode == PICK_FOLDER) {
            if (resultCode == RESULT_OK && data != null) {
                val tree = data.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(
                        tree, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                }
                Thread {
                    val out = ArrayList<DocumentFile>()
                    walkFolder(DocumentFile.fromTreeUri(this, tree) ?: return@Thread, "", out)
                    for (f in out) {
                        val rel = f.relPath
                        server?.addPicked(f.uri, rel, f.length())
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "Добавлено файлов из папки: ${out.size}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }.start()
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun registerUris(uris: List<Uri>) {
        val s = server ?: return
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

    private fun walkFolder(dir: DocumentFile, prefix: String, out: MutableList<DocumentFile>) {
        if (out.size > 1000) return
        for (f in dir.listFiles()) {
            if (f.isDirectory) {
                walkFolder(f, prefix + (f.name ?: "?") + "/", out)
            } else if (f.isFile) {
                out.add(f)
                f.relPath = prefix + (f.name ?: "file")
            }
        }
    }

    private var DocumentFile.relPath: String
        get() = getUserData(this) ?: (name ?: "file")
        set(value) { putUserData(this, value) }

    private val userData = ConcurrentHashMap<String, String>()

    private fun getUserData(f: DocumentFile): String? = userData[f.uri.toString()]
    private fun putUserData(f: DocumentFile, value: String) { userData[f.uri.toString()] = value }

    // ---------------- обнаружение устройств: UDP-объявления ----------------

    private fun startDiscovery() {
        if (discoveryRunning) return
        discoveryRunning = true
        discoveryThread = Thread {
            while (discoveryRunning) {
                var sock: DatagramSocket? = null
                try {
                    // SO_REUSEADDR ставим ДО bind: иначе, если в сети два телефона,
                    // у второго привязка к порту падает и он никого не видит
                    sock = DatagramSocket(null as InetSocketAddress?)
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.bind(InetSocketAddress(DISCOVERY_PORT))
                    discoverySocket = sock
                    val buf = ByteArray(2048)
                    while (discoveryRunning) {
                        val p = DatagramPacket(buf, buf.size)
                        sock.receive(p)
                        val msg = String(p.data, 0, p.length, Charsets.UTF_8).trim()
                        val from = p.address?.hostAddress ?: continue
                        if (!msg.startsWith("PF1|")) continue
                        val parts = msg.split("|")
                        if (parts.size < 4) continue
                        val code = parts[1]
                        val port = parts[2].toIntOrNull() ?: continue
                        addFoundDevice(from, port, code, parts[3])
                    }
                } catch (ignored: Exception) {
                    // порт занят или сеть моргнула — подождём и попробуем снова
                    try { sock?.close() } catch (ignored2: Exception) {}
                    try { Thread.sleep(2000) } catch (ignored3: Exception) {}
                }
            }
        }
        discoveryThread?.start()
        startAnnounce()
    }

    private fun addFoundDevice(host: String, port: Int, code: String, name: String) {
        val own = server
        if (own != null && own.isRunning && own.port == port && own.code == code) return // себя не показываем
        val key = host + ":" + port
        synchronized(foundDevices) {
            val ex = foundDevices[key]
            if (ex != null) { ex.seen = System.currentTimeMillis(); return }
            foundDevices[key] = FoundDevice(name, host, port, code)
        }
    }

    private fun startAnnounce() {
        if (announceRunning) return
        announceRunning = true
        announceThread = Thread {
            try {
                val sock = DatagramSocket()
                sock.broadcast = true
                while (announceRunning) {
                    val own = ownService
                    if (own != null) {
                        val bytes = own.toByteArray(Charsets.UTF_8)
                        // направленный broadcast в каждую подсеть (это проходит даже там,
                        // где 255.255.255.255 режется роутером) плюс общий
                        for (t in broadcastTargets()) {
                            try {
                                sock.send(DatagramPacket(bytes, bytes.size, t, DISCOVERY_PORT))
                            } catch (ignored: Exception) {
                            }
                        }
                    }
                    // не отвечающие устройства убираем
                    val now = System.currentTimeMillis()
                    synchronized(foundDevices) {
                        val en = foundDevices.entries.iterator()
                        while (en.hasNext()) {
                            if (now - en.next().value.seen > 8000) en.remove()
                        }
                    }
                    Thread.sleep(1000)
                }
            } catch (ignored: Exception) {
            }
        }
        announceThread?.start()
    }

    private fun stopDiscovery() {
        discoveryRunning = false
        announceRunning = false
        try { discoverySocket?.close() } catch (ignored: Exception) {}
        discoverySocket = null
        synchronized(foundDevices) { foundDevices.clear() }
    }

    fun registerLocalService(port: Int, code: String) {
        ownService = "PF1|" + code + "|" + port + "|" + (Build.MODEL ?: "устройство")
    }

    fun unregisterLocalService() {
        ownService = null
    }

    /** broadcast-адреса всех IPv4-сетей + 255.255.255.255 */
    private fun broadcastTargets(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en != null && en.hasMoreElements()) {
                val ni = en.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val prefix = ia.networkPrefixLength
                    if (prefix < 8 || prefix > 31) continue
                    val bc = subnetBroadcast(a, prefix.toInt()) ?: continue
                    if (!out.contains(bc)) out.add(bc)
                }
            }
        } catch (ignored: Exception) {
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
        } catch (ignored: Exception) {
        }
        return out
    }

    private fun subnetBroadcast(ip: InetAddress, prefix: Int): InetAddress? {
        val b = ip.address
        val v = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        val mask = if (prefix <= 0) 0 else (0xFFFFFFFF.toInt() shl (32 - prefix))
        val bc = v or (mask.inv())
        return try {
            InetAddress.getByAddress(
                byteArrayOf((bc ushr 24).toByte(), (bc ushr 16).toByte(), (bc ushr 8).toByte(), bc.toByte())
            )
        } catch (e: Exception) {
            null
        }
    }

    // ---------------- уведомления ----------------

    private fun pushNotify(title: String, body: String): String {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERM_NOTIF
            )
            return "PERM"
        }
        try {
            val nmgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(
                    "pairfiles", "PairFiles", NotificationManager.IMPORTANCE_DEFAULT
                )
                nmgr.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(this, "pairfiles")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nmgr.notify((System.currentTimeMillis() / 1000).toInt(), n)
            return "ok"
        } catch (e: Exception) {
            return "ERR"
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        stopDiscovery()
        unregisterLocalService()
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

    // ---------------- мост для страниц ----------------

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
            if (netType() != "wifi") return "NONET"
            if (server == null) {
                if (Build.VERSION.SDK_INT < 29 &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), PERM_WRITE
                    )
                    return "PERM"
                }
                server = LocalServer.start(applicationContext)
            }
            val s = server ?: return "ERR"
            registerLocalService(s.port, s.code)
            return s.primaryUrl() ?: "ERR"
        }

        @JavascriptInterface
        fun stopLocal(): String {
            val s = server
            server = null
            unregisterLocalService()
            if (s != null) {
                Thread { s.stop() }.start()
            }
            // возврат на главный экран делаем из приложения: навигация http → file://
            // из веб-контекста блокируется защитой WebView
            runOnUiThread {
                webView.loadUrl("file:///android_asset/home.html")
            }
            return "ok"
        }

        @JavascriptInterface
        fun localUrl(): String {
            return server?.urlsJson() ?: "[]"
        }

        @JavascriptInterface
        fun localUiUrl(): String {
            val s = server ?: return ""
            return s.localUiUrl()
        }

        /** есть ли в сети устройство с этим кодом — возвращает url или пустую строку */
        @JavascriptInterface
        fun findLocal(code: String): String {
            synchronized(foundDevices) {
                for ((_, d) in foundDevices) {
                    if (d.code == code && d.host != null) {
                        return "http://" + d.host + ":" + d.port + "/?k=" + code
                    }
                }
            }
            return ""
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
        fun pickFolder(): String {
            if (server == null) return "ERR"
            runOnUiThread {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivityForResult(picker, PICK_FOLDER)
            }
            return "ok"
        }

        @JavascriptInterface
        fun nsdStart(): String {
            if (netType() != "wifi") return "NONET"
            startDiscovery()
            return "ok"
        }

        @JavascriptInterface
        fun nsdStop(): String {
            stopDiscovery()
            return "ok"
        }

        @JavascriptInterface
        fun nsdList(): String {
            val arr = StringBuilder("[")
            synchronized(foundDevices) {
                var first = true
                for ((_, d) in foundDevices) {
                    val host = d.host ?: continue
                    val code = d.code ?: continue
                    if (!first) arr.append(",")
                    arr.append("{\"name\":\"").append(jsonEsc(d.name))
                        .append("\",\"url\":\"http://").append(host).append(":").append(d.port)
                        .append("/?k=").append(code).append("\"}")
                    first = false
                }
            }
            return arr.append("]").toString()
        }

        @JavascriptInterface
        fun notify(title: String, body: String): String {
            return pushNotify(title, body)
        }

        @JavascriptInterface
        fun saveIncoming(id: String): String {
            val s = server ?: return "ERR"
            val name = s.entryName(id) ?: return "ERR"
            val mime = guessMime(baseName(name))
            Thread {
                try {
                    val total = s.entrySize(id)
                    s.markSave(id, 0, total)
                    if (Build.VERSION.SDK_INT >= 29) {
                        val dirPart = parentDir(name)
                        val values = ContentValues()
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueMediaName(name))
                        values.put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        values.put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/PairFiles" +
                                if (dirPart.isEmpty()) "" else "/" + dirPart
                        )
                        val dest = contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                        ) ?: throw Exception("insert failed")
                        contentResolver.openOutputStream(dest)!!.use { o ->
                            copyWithProgress(s, id, o)
                        }
                    } else {
                        val dir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "PairFiles" + if (parentDir(name).isEmpty()) "" else "/" + parentDir(name)
                        )
                        dir.mkdirs()
                        val f = File(dir, uniqueName(dir, baseName(name)))
                        f.outputStream().use { o ->
                            copyWithProgress(s, id, o)
                        }
                    }
                    s.markSave(id, -1, -1) // done
                    s.markDownloaded(id) // сохранён на этом устройстве — помечаем как скачанный
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "Сохранено: Загрузки/PairFiles", Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (e: Exception) {
                    s.markSave(id, -2, -1) // error
                }
            }.start()
            return "ok"
        }

        @JavascriptInterface
        fun saveStatus(id: String): String {
            val s = server ?: return "none"
            return s.saveStatus(id)
        }

        private fun copyWithProgress(s: LocalServer, id: String, out: java.io.OutputStream) {
            val src = s.openStream(id)
            src.use { i ->
                val buf = ByteArray(65536)
                var done = 0L
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    s.markSave(id, done, s.entrySize(id))
                }
            }
        }

        private fun uniqueMediaName(name: String): String {
            // MediaStore сам разрулит дубли, просто убираем директорию из имени
            return baseName(name)
        }

        private fun jsonEsc(s: String): String {
            val sb = StringBuilder()
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    else -> if (c < ' ') sb.append(' ') else sb.append(c)
                }
            }
            return sb.toString()
        }
    }

    private fun baseName(path: String): String {
        val i = path.lastIndexOf('/')
        return if (i >= 0) path.substring(i + 1) else path
    }

    private fun parentDir(path: String): String {
        val i = path.lastIndexOf('/')
        return if (i > 0) path.substring(0, i) else ""
    }

    private companion object {
        const val FILE_CHOOSER = 1001
        const val PICK_FILES = 102
        const val PICK_FOLDER = 104
        const val PERM_WRITE = 103
        const val PERM_NOTIF = 105
        const val DISCOVERY_PORT = 47808
        val LOCAL_IP = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    }
}

package ru.pairfiles.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Локальный HTTP-сервер для передачи файлов внутри одной Wi-Fi-сети.
 * Поднимается на первом свободном порту из диапазона 8088..8299,
 * доступ защищён 4-значным кодом (?k=CODE и cookie pfk).
 *
 * Правки:
 *  - /file/<id> требует авторизации (cookie pfk);
 *  - Range-запросы: видео перематывается, докачка работает;
 *  - перебор кода ограничен паузой после 5 ошибок подряд;
 *    счётчик ошибок сбрасывается при верном коде;
 *  - имена поддерживают вложенность (передача папок);
 *  - уведомление при получении файла;
 *  - sendText/sendBytes принимают метод запроса: HEAD без тела;
 *  - NEW: колбэк onEnded — приложение узнаёт о завершении сессии
 *    извне (/stop со второго устройства) и снимает уведомление;
 *  - NEW: сторож — сессия без обращений дольше 2 часов гасится
 *    сама (второй участник закрыл вкладку, не нажав «Завершить»);
 *  - NEW: из списка адресов исключены мобильные интерфейсы
 *    (rmnet/ccmni) — их IP невидим извне и давал нерабочие ссылки.
 */
public class LocalServer {

    private static final String CHANNEL_ID = "pairfiles_local";
    private static final Map<String, String> MIME = buildMime();

    private static Map<String, String> buildMime() {
        Map<String, String> m = new HashMap<>();
        m.put("jpg", "image/jpeg"); m.put("jpeg", "image/jpeg"); m.put("png", "image/png");
        m.put("gif", "image/gif"); m.put("webp", "image/webp"); m.put("bmp", "image/bmp");
        m.put("svg", "image/svg+xml");
        m.put("mp3", "audio/mpeg"); m.put("wav", "audio/wav"); m.put("ogg", "audio/ogg");
        m.put("flac", "audio/flac"); m.put("m4a", "audio/mp4");
        m.put("mp4", "video/mp4"); m.put("webm", "video/webm"); m.put("mkv", "video/x-matroska");
        m.put("mov", "video/quicktime"); m.put("avi", "video/x-msvideo");
        m.put("pdf", "application/pdf"); m.put("zip", "application/zip");
        m.put("rar", "application/vnd.rar"); m.put("7z", "application/x-7z-compressed");
        m.put("apk", "application/vnd.android.package-archive");
        m.put("txt", "text/plain"); m.put("csv", "text/csv"); m.put("json", "application/json");
        m.put("doc", "application/msword");
        m.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        m.put("xls", "application/vnd.ms-excel");
        m.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        return m;
    }

    public static String mimeFor(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String ext = n.substring(dot + 1);
        String v = MIME.get(ext);
        return v != null ? v : "application/octet-stream";
    }

    private static class Entry {
        String id;
        String name;
        long size;
        Uri uri;   // файл, выбранный через SAF на этом устройстве
        File file; // файл, загруженный с другого устройства
    }

    private final Context ctx;
    private final ServerSocket socket;
    private final String code;
    private final int port;
    private final File storeDir;
    private volatile boolean running;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private int failCount = 0;
    private long lastFailAt = 0;

    /* NEW: время последнего обращения — для сторожа неактивности */
    private volatile long lastActivity = System.currentTimeMillis();

    /** NEW: вызывается (в потоке сервера), когда сессия завершена извне:
        команда /stop от второго устройства или таймаут неактивности.
        Приложение снимает уведомление и сбрасывает activeServer */
    public volatile Runnable onEnded;

    private LocalServer(Context ctx, ServerSocket socket, String code) {
        this.ctx = ctx;
        this.socket = socket;
        this.code = code;
        this.port = socket.getLocalPort();
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        storeDir = new File(base, "local");
        //noinspection ResultOfMethodCallIgnored
        storeDir.mkdirs();
    }

    public static LocalServer start(Context ctx) {
        for (int p = 8088; p <= 8299; p++) {
            try {
                ServerSocket ss = new ServerSocket(p, 64, InetAddress.getByName("0.0.0.0"));
                String code = String.format(Locale.US, "%04d", new SecureRandom().nextInt(10000));
                LocalServer s = new LocalServer(ctx, ss, code);
                s.running = true;
                Thread t = new Thread(s::acceptLoop, "pairfiles-local-server");
                t.setDaemon(true);
                t.start();

                /* NEW: сторож — нет обращений 2 часа, сессия считается
                   забытой: гасим сервер и сообщаем приложению через
                   onEnded (уведомление исчезнет вместе с сессией) */
                Thread w = new Thread(() -> {
                    while (s.running) {
                        try { Thread.sleep(60000); } catch (InterruptedException e) { return; }
                        if (System.currentTimeMillis() - s.lastActivity > 2 * 60 * 60 * 1000L) {
                            s.running = false;
                            try { s.socket.close(); } catch (Exception ignored) {}
                            Runnable cb = s.onEnded;
                            if (cb != null) cb.run();
                            return;
                        }
                    }
                }, "pairfiles-timeout");
                w.setDaemon(true);
                w.start();

                return s;
            } catch (Exception ignored) {
                // порт занят — пробуем следующий
            }
        }
        return null;
    }

    public boolean isRunning() { return running; }

    public void stop() {
        running = false;
        try { socket.close(); } catch (Exception ignored) {}
        synchronized (entries) {
            for (Entry e : entries.values()) if (e.file != null) e.file.delete();
            entries.clear();
        }
    }

    public void addEntry(Uri uri, String name, long size) {
        Entry e = new Entry();
        e.id = newId();
        e.name = sanitize(name);
        e.size = size;
        e.uri = uri;
        synchronized (entries) { entries.put(e.id, e); }
    }

    public String primaryUrl() {
        List<String> urls = urls();
        return urls.isEmpty() ? null : urls.get(0);
    }

    public String authCode() { return code; }

    public String urlsJson() {
        StringBuilder sb = new StringBuilder("[");
        List<String> urls = urls();
        for (int i = 0; i < urls.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append('"').append(urls.get(i)).append('"');
        }
        return sb.append("]").toString();
    }

    private List<String> urls() {
        List<String> out = new ArrayList<>();
        for (String ip : localIps()) out.add("http://" + ip + ":" + port + "/?k=" + code);
        return out;
    }

    private static List<String> localIps() {
        List<String> wifi = new ArrayList<>();
        List<String> other = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress()) continue;
                    if (a.getAddress().length != 4) continue;
                    String ip = a.getHostAddress();
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (name.contains("wlan") || name.contains("wifi") || name.contains("swlan")) wifi.add(ip);
                    /* FIX: мобильные интерфейсы исключаем — их IP за NAT
                       оператора и невидим из сети, в списке адресов он
                       давал нерабочие ссылки */
                    else if (!name.contains("rmnet") && !name.contains("ccmni")) other.add(ip);
                }
            }
        } catch (Exception ignored) {}
        wifi.addAll(other);
        return wifi;
    }

    public String entryName(String id) {
        synchronized (entries) {
            Entry e = entries.get(id);
            return e == null ? null : e.name;
        }
    }

    public long entrySize(String id) {
        synchronized (entries) {
            Entry e = entries.get(id);
            if (e == null) return -1;
            if (e.size >= 0) return e.size;
            if (e.file != null) return e.file.length();
            return -1;
        }
    }

    public InputStream openStream(String id) throws Exception {
        Entry e;
        synchronized (entries) { e = entries.get(id); }
        if (e == null) throw new FileNotFoundException("no such entry");
        if (e.file != null) return new FileInputStream(e.file);
        return ctx.getContentResolver().openInputStream(e.uri);
    }

    private void notifyIncoming(String fileName) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "Локальная передача", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            /* маленькая иконка уведомления — белый силуэт документа
               (ic_notification), а не иконка приложения: системе нужен
               белый вектор, цветную иконку она превращает в квадрат */
            Notification n = b.setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("PairFiles: получен файл")
                    .setContentText(fileName)
                    .setAutoCancel(true)
                    .build();
            nm.notify((int) (System.currentTimeMillis() & 0x7fffffff), n);
        } catch (Exception ignored) {}
    }

    // ---------------- HTTP ----------------

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = socket.accept();
                Thread t = new Thread(() -> {
                    try { handle(sock); } catch (Throwable ignored) {
                    } finally {
                        try { sock.close(); } catch (Exception ignored) {}
                    }
                });
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    private void handle(Socket sock) {
        /* NEW: любое обращение оживляет счётчик неактивности — открытая
           вкладка (дёргает /list раз в 2 секунды) держит сессию живой */
        lastActivity = System.currentTimeMillis();
        try {
            sock.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            String header = readHeader(in);
            if (header == null || header.isEmpty()) return;
            if (header.length() > 65536) { sendText(sock, 400, "text/plain", "Bad request", null, "GET"); return; }
            String[] lines = header.split("\r\n");
            String[] rl = lines[0].split(" ");
            if (rl.length < 2) { sendText(sock, 400, "text/plain", "Bad request", null, "GET"); return; }
            String method = rl[0];
            String target = rl[1];
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
            Map<String, String> params = parseQuery(query);
            Map<String, String> headers = parseHeaders(lines);
            String cookie = cookieValue(headers.get("cookie"));

            if ("GET".equals(method) || "HEAD".equals(method)) {
                if ("/".equals(path)) {
                    String k = params.get("k");
                    if (k != null && k.length() == 4 && k.equals(code)) {
                        /* FIX: верный код сбрасывает счётчик неудачных
                           попыток — перебор не маскируется под нормальный
                           вход, а после него пауза не накапливается */
                        synchronized (this) { failCount = 0; }
                        byte[] ui = readAsset("local-ui.html");
                        sendBytes(sock, 200, "text/html; charset=utf-8", substitute(ui),
                                "pfk=" + code + "; Path=/; Max-Age=86400", method);
                        return;
                    }
                    if (code.equals(cookie)) {
                        byte[] ui = readAsset("local-ui.html");
                        sendBytes(sock, 200, "text/html; charset=utf-8", substitute(ui), null, method);
                        return;
                    }
                    /* троттлинг: перебор 4-значного кода из общей Wi-Fi не должен
                       быть быстрым — после 5 ошибок подряд держим паузу */
                    synchronized (this) {
                        long now = System.currentTimeMillis();
                        if (now - lastFailAt > 60000) failCount = 0;
                        failCount++; lastFailAt = now;
                        if (failCount > 5) {
                            try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                        }
                    }
                    byte[] login = readAsset("local-login.html");
                    String msg = (k != null) ? "Неверный код" : "";
                    String html = new String(login, StandardCharsets.UTF_8).replace("__MSG__", msg);
                    sendBytes(sock, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null, method);
                    return;
                }
                boolean authed = code.equals(cookie);
                if ("/list".equals(path)) {
                    if (!authed) { sendText(sock, 401, "application/json", "{\"ok\":false,\"error\":\"unauthorized\"}", null, method); return; }
                    sendText(sock, 200, "application/json; charset=utf-8", listJson(), null, method);
                    return;
                }
                if ("/stop".equals(path)) {
                    if (!authed) { sendText(sock, 401, "application/json", "{\"ok\":false,\"error\":\"unauthorized\"}", null, method); return; }
                    sendText(sock, 200, "application/json", "{\"ok\":true}", null, method);
                    running = false;
                    try { socket.close(); } catch (Exception ignored) {}
                    /* NEW: сообщаем приложению — оно снимет уведомление
                       и сбросит activeServer (дыра: раньше уведомление
                       «сервер запущен» висело после /stop из браузера) */
                    Runnable cb = onEnded;
                    if (cb != null) cb.run();
                    return;
                }
                if (path.startsWith("/file/")) {
                    /* файл доступен только авторизованным (cookie pfk) */
                    if (!authed) { sendText(sock, 401, "application/json", "{\"ok\":false,\"error\":\"unauthorized\"}", null, method); return; }
                    serveFile(sock, headers, path.substring("/file/".length()));
                    return;
                }
                sendText(sock, 404, "text/plain", "Not found", null, method);
                return;
            }

            if ("POST".equals(method)) {
                if ("/upload".equals(path)) {
                    if (!code.equals(cookie)) { sendText(sock, 401, "application/json", "{\"ok\":false,\"error\":\"unauthorized\"}", null, method); return; }
                    handleUpload(sock, params, headers, in);
                    return;
                }
                if ("/remove".equals(path)) {
                    if (!code.equals(cookie)) { sendText(sock, 401, "application/json", "{\"ok\":false,\"error\":\"unauthorized\"}", null, method); return; }
                    String id = params.get("id");
                    Entry e;
                    synchronized (entries) { e = entries.remove(id); }
                    if (e != null && e.file != null) e.file.delete();
                    sendText(sock, 200, "application/json", "{\"ok\":true}", null, method);
                    return;
                }
                sendText(sock, 404, "text/plain", "Not found", null, method);
                return;
            }
            sendText(sock, 400, "text/plain", "Bad method", null, method);
        } catch (Exception ignored) {
        }
    }

    private void handleUpload(Socket sock, Map<String, String> params,
                              Map<String, String> headers, BufferedInputStream in) {
        long len;
        try { len = Long.parseLong(headers.get("content-length")); } catch (Exception e) { len = -1; }
        if (len < 0 || len > 20L * 1024 * 1024 * 1024) {
        sendText(sock, 400, "application/json", "{\"ok\":false,\"error\":\"bad size\"}", null, "POST");
        return;
      }
         /* проверка свободного места: если файл не поместится на диск
           телефона, отказываем сразу, а не после минуты тишины с «io» */
        long free = storeDir.getFreeSpace();
        if (len > free - 100L * 1024 * 1024) {
            sendText(sock, 507, "application/json", "{\"ok\":false,\"error\":\"no space\"}", null, "POST");
            return;
        }
        String name = sanitize(params.get("name"));
        String id = newId();
        File f = new File(storeDir, id);
        try {
            OutputStream out = new FileOutputStream(f);
            byte[] buf = new byte[65536];
            long remaining = len;
            int n;
            while (remaining > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, remaining))) > 0) {
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.close();
            if (remaining > 0) {
                f.delete();
                sendText(sock, 400, "application/json", "{\"ok\":false,\"error\":\"incomplete\"}", null, "POST");
                return;
            }
        } catch (Exception e) {
            f.delete();
            sendText(sock, 500, "application/json", "{\"ok\":false,\"error\":\"io\"}", null, "POST");
            return;
        }
        Entry e = new Entry();
        e.id = id;
        e.name = name;
        e.size = f.length();
        e.file = f;
        synchronized (entries) { entries.put(id, e); }
        notifyIncoming(name); // приложение в фоне — уведомление в шторке
        sendText(sock, 200, "application/json",
                "{\"ok\":true,\"id\":\"" + id + "\",\"size\":" + f.length() + "}", null, "POST");
    }

    private void serveFile(Socket sock, Map<String, String> headers, String id) {
        Entry e;
        synchronized (entries) { e = entries.get(id); }
        if (e == null) { sendText(sock, 404, "text/plain", "Not found", null, "GET"); return; }
        long size = e.size;
        if (size < 0 && e.file != null) size = e.file.length();
        if (size < 0) {
            try { size = querySize(e.uri); } catch (Exception ignored) {}
        }
        if (size < 0) { sendText(sock, 500, "text/plain", "Unknown size", null, "GET"); return; }

        long start = 0, end = size - 1;
        boolean partial = false;
        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=") && size > 0) {
            String[] p = range.substring(6).split("-");
            try {
                start = Long.parseLong(p[0].trim());
                if (p.length > 1 && !p[1].trim().isEmpty()) end = Long.parseLong(p[1].trim());
            } catch (NumberFormatException ignored) { start = 0; end = size - 1; }
            if (start < 0) start = 0;
            if (end >= size) end = size - 1;
            if (start > end || start >= size) {
                try {
                    sock.getOutputStream().write(("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */" + size + "\r\nContent-Length: 0\r\n" +
                            "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                } catch (Exception ignored) {}
                return;
            }
            partial = true;
        }

        InputStream src;
        try { src = openStream(id); }
        catch (Exception ex) { sendText(sock, 500, "text/plain", "Cannot open", null, "GET"); return; }
        try {
            OutputStream os = sock.getOutputStream();
            String enc = URLEncoder.encode(e.name, "UTF-8").replace("+", "%20");
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
            h.append("Content-Type: ").append(mimeFor(e.name)).append("\r\n");
            h.append("Content-Disposition: attachment; filename*=UTF-8''").append(enc).append("\r\n");
            if (partial)
                h.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(size).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Content-Length: ").append(end - start + 1).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            long toSkip = start;
            while (toSkip > 0) {
                long s = src.skip(toSkip);
                if (s <= 0) { if (src.read() == -1) break; toSkip--; }
                else toSkip -= s;
            }
            byte[] buf = new byte[65536];
            long remain = end - start + 1;
            int n;
            while (remain > 0 && (n = src.read(buf, 0, (int) Math.min(buf.length, remain))) > 0) {
                os.write(buf, 0, n);
                remain -= n;
            }
        } catch (Exception ignored) {
        } finally {
            try { src.close(); } catch (Exception ignored) {}
        }
    }

    private long querySize(Uri uri) {
        try {
            android.database.Cursor c = ctx.getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int si = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                        if (si >= 0 && !c.isNull(si)) return c.getLong(si);
                    }
                } finally { c.close(); }
            }
        } catch (Exception ignored) {}
        return -1;
    }

    private String listJson() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        synchronized (entries) {
            for (Entry e : entries.values()) {
                if (!first) sb.append(",");
                sb.append("{\"id\":\"").append(e.id)
                        .append("\",\"name\":\"").append(jsonEscape(e.name))
                        .append("\",\"size\":").append(e.size).append("}");
                first = false;
            }
        }
        return sb.append("]").toString();
    }

    private byte[] substitute(byte[] ui) {
        StringBuilder ips = new StringBuilder();
        for (String url : urls()) ips.append("<div>").append(url).append("</div>");
        String s = new String(ui, StandardCharsets.UTF_8)
                .replace("__CODE__", code)
                .replace("__PORT__", String.valueOf(port))
                .replace("__IPS__", ips.toString());
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] readAsset(String name) throws Exception {
        InputStream in = ctx.getAssets().open(name);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private void sendText(Socket sock, int status, String type, String body,
                          String setCookie, String method) {
        sendBytes(sock, status, type, body.getBytes(StandardCharsets.UTF_8), setCookie, method);
    }

    private void sendBytes(Socket sock, int status, String type, byte[] body,
                           String setCookie, String method) {
        try {
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(status).append(status == 200 ? " OK"
                    : status == 401 ? " Unauthorized" : status == 404 ? " Not Found"
                    : status == 400 ? " Bad Request" : status == 500 ? " Internal Server Error" : "").append("\r\n");
            h.append("Content-Type: ").append(type).append("\r\n");
            h.append("Cache-Control: no-store\r\n");   
            h.append("Content-Length: ").append(body.length).append("\r\n");
            if (setCookie != null) h.append("Set-Cookie: ").append(setCookie).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (!"HEAD".equals(method)) os.write(body);
        } catch (Exception ignored) {}
    }

    private String readHeader(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] win = new byte[4];
        int c;
        while ((c = in.read()) != -1) {
            buf.write(c);
            win[0] = win[1]; win[1] = win[2]; win[2] = win[3]; win[3] = (byte) c;
            if (win[0] == '\r' && win[1] == '\n' && win[2] == '\r' && win[3] == '\n') break;
            if (buf.size() > 65536) return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String part : query.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String val = eq < 0 ? "" : part.substring(eq + 1);
            try {
                key = URLDecoder.decode(key, "UTF-8");
                val = URLDecoder.decode(val, "UTF-8");
            } catch (Exception ignored) {}
            map.put(key, val);
        }
        return map;
    }

    private static Map<String, String> parseHeaders(String[] lines) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c <= 0) continue;
            map.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                    lines[i].substring(c + 1).trim());
        }
        return map;
    }

    private static String cookieValue(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            String p = part.trim();
            if (p.startsWith("pfk=")) return p.substring(4);
        }
        return null;
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /* имена поддерживают вложенность (передача папок): каждый сегмент
       чистится отдельно, сегменты соединяются «/». Для физического
       хранения это безопасно — файл лежит по id, имя только в метаданных */
    private static String sanitize(String name) {
        if (name == null || name.trim().isEmpty()) return "файл";
        String[] parts = name.trim().split("/");
        List<String> segs = new ArrayList<>();
        for (String p : parts) {
            String s = p.replaceAll("[\\\\:*?\"<>|\\x00-\\x1f]", "_").trim();
            if (s.isEmpty() || s.equals(".") || s.equals("..")) continue;
            if (s.length() > 200) s = s.substring(0, 200);
            segs.add(s);
        }
        if (segs.isEmpty()) return "файл";
        return String.join("/", segs);
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }
}

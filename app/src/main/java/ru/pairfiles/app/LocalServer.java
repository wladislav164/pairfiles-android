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
 * Никаких библиотек — чистые сокеты. Поднимается на первом свободном
 * порту из диапазона 8088..8299, доступ защищён 4-значным кодом
 * (?k=CODE и cookie pfk).
 *
 * Правки:
 *  - /file/<id> теперь требует авторизации (раньше был открыт всем в сети);
 *  - Range-запросы: видео перематывается, докачка работает;
 *  - перебор кода ограничен паузой после 5 ошибок подряд;
 *  - имена поддерживают вложенность (передача папок) — сегменты чистятся,
 *    соединяются «/»;
 *  - уведомление при получении файла (если серверу выдано разрешение);
 *  - sendText/sendBytes принимают метод запроса (HEAD без тела, статусы
 *    с корректными текстами).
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
                Enumeration<InetAddress> addrs = addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress()) continue;
                    if (a.getAddress().length != 4) continue;
                    String ip = a.getHostAddress();
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (name.contains("wlan") || name.contains("wifi") || name.contains("swlan")) wifi.add(ip);
                    else other.add(ip);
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
            int icon = ctx.getApplicationInfo().icon;
            Notification n = b.setSmallIcon(icon > 0 ? icon : android.R.mipmap.sym_def_app_icon)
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
        try {
            sock.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            String header = readHeader(in);
            if (header == null || header.isEmpty()) return;
            if (header.length() > 65536) { sendText(sock, 400, "text/plain", "Bad request", null, method); return; }
            ...

package ru.pairfiles.app;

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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Локальный HTTP-сервер для передачи файлов внутри одной Wi-Fi-сети.
 * Никаких библиотек — чистые сокеты. Поднимается на первом свободном
 * порту из диапазона 8088..8299, доступ защищён 4-значным кодом
 * (?k=CODE и cookie pfk). Поддерживает файлы и папки (пути внутри имени),
 * ZIP-выгрузку всего списка и прогресс сохранения на телефоне.
 */
public class LocalServer {

    private static class Entry {
        String id;
        String name;   // относительный путь (для папок — с «/»)
        long size;
        Uri uri;       // файл, выбранный через SAF на этом устройстве
        File file;     // файл, загруженный с другого устройства
        String origin; // "phone" — добавлен на этом телефоне, "remote" — загружен вторым устройством
        boolean downloaded; // вторая сторона уже забрала файл
    }

    private final Context ctx;
    private final ServerSocket socket;
    private final String code;
    private final int port;
    private final File storeDir;
    private volatile boolean running;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    // прогресс сохранения: id -> [done, total, state], state: 0=идёт 1=готово 2=ошибка
    private final Map<String, long[]> saveProgress = new HashMap<>();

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

    public boolean isRunning() {
        return running;
    }

    public String getCode() {
        return code;
    }

    public int getPort() {
        return port;
    }

    public void stop() {
        running = false;
        try {
            socket.close();
        } catch (Exception ignored) {
        }
        synchronized (entries) {
            for (Entry e : entries.values()) {
                if (e.file != null) {
                    //noinspection ResultOfMethodCallIgnored
                    e.file.delete();
                }
            }
            entries.clear();
        }
        synchronized (saveProgress) {
            saveProgress.clear();
        }
    }

    public void addPicked(Uri uri, String path, long size) {
        Entry e = new Entry();
        e.id = newId();
        e.name = sanitizePath(path);
        e.size = size;
        e.uri = uri;
        e.origin = "phone";
        synchronized (entries) {
            entries.put(e.id, e);
        }
    }

    /** отметить файл как полученный второй стороной (вызывается из MainActivity после сохранения) */
    public void markDownloaded(String id) {
        synchronized (entries) {
            Entry e = entries.get(id);
            if (e != null) e.downloaded = true;
        }
    }

    public String primaryUrl() {
        List<String> urls = urls();
        return urls.isEmpty() ? null : urls.get(0);
    }

    /** адрес для открытия внутри самого приложения (loopback) */
    public String localUiUrl() {
        return "http://127.0.0.1:" + port + "/?k=" + code;
    }

    /** JSON-массив всех адресов вида http://ip:port/?k=CODE */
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
        for (String ip : localIps()) {
            out.add("http://" + ip + ":" + port + "/?k=" + code);
        }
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
                    if (a.getAddress().length != 4) continue; // только IPv4
                    String ip = a.getHostAddress();
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (name.contains("wlan") || name.contains("wifi") || name.contains("swlan")) {
                        wifi.add(ip);
                    } else {
                        other.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (!wifi.isEmpty()) return wifi;
        return other;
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
            return e.file != null ? e.file.length() : -1;
        }
    }

    public InputStream openStream(String id) throws Exception {
        Entry e;
        synchronized (entries) {
            e = entries.get(id);
        }
        if (e == null) throw new FileNotFoundException("no such entry");
        if (e.file != null) return new FileInputStream(e.file);
        return ctx.getContentResolver().openInputStream(e.uri);
    }

    // прогресс сохранения на телефоне (вызывается из MainActivity)

    public void markSave(String id, long done, long total) {
        synchronized (saveProgress) {
            if (done == -1) {
                saveProgress.put(id, new long[]{0, 0, 1}); // готово
            } else if (done == -2) {
                saveProgress.put(id, new long[]{0, 0, 2}); // ошибка
            } else {
                saveProgress.put(id, new long[]{done, total, 0});
            }
        }
    }

    /** "none" | "done" | "err" | процент числом */
    public String saveStatus(String id) {
        synchronized (saveProgress) {
            long[] p = saveProgress.get(id);
            if (p == null) return "none";
            if (p[2] == 1) return "done";
            if (p[2] == 2) return "err";
            if (p[1] <= 0) return "50";
            return String.valueOf((int) Math.min(99, p[0] * 100 / p[1]));
        }
    }

    // ---------------- HTTP ----------------

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = socket.accept();
                Thread t = new Thread(() -> {
                    try {
                        handle(sock);
                    } catch (Throwable ignored) {
                    } finally {
                        try {
                            sock.close();
                        } catch (Exception ignored) {
                        }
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
            if (header.length() > 65536) {
                sendText(sock, 400, "text/plain", "Bad request", null);
                return;
            }
            String[] lines = header.split("\r\n");
            String[] rl = lines[0].split(" ");
            if (rl.length < 2) {
                sendText(sock, 400, "text/plain", "Bad request", null);
                return;
            }
            String method = rl[0];
            String target = rl[1];
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Map<String, String> params = parseQuery(query);
            Map<String, String> headers = parseHeaders(lines);
            String cookie = cookieValue(headers.get("cookie"));

            if ("GET".equals(method)) {
                if ("/".equals(path)) {
                    String k = params.get("k");
                    if (k != null && k.length() == 4 && k.equals(code)) {
                        byte[] ui = readAsset("local-ui.html");
                        sendBytes(sock, 200, "text/html; charset=utf-8", substitute(ui),
                                "pfk=" + code + "; Path=/; Max-Age=86400");
                        return;
                    }
                    if (code.equals(cookie)) {
                        byte[] ui = readAsset("local-ui.html");
                        sendBytes(sock, 200, "text/html; charset=utf-8", substitute(ui), null);
                        return;
                    }
                    byte[] login = readAsset("local-login.html");
                    String msg = (k != null) ? "Неверный код" : "";
                    String html = new String(login, StandardCharsets.UTF_8).replace("__MSG__", msg);
                    sendBytes(sock, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null);
                    return;
                }
                boolean authed = code.equals(cookie) || code.equals(params.get("k"));
                if ("/list".equals(path) || "/zip".equals(path) || "/stop".equals(path)
                        || path.startsWith("/file/")) {
                    if (!authed) {
                        sendText(sock, 401, "application/json",
                                "{\"ok\":false,\"error\":\"unauthorized\"}", null);
                        return;
                    }
                }
                if ("/list".equals(path)) {
                    sendText(sock, 200, "application/json; charset=utf-8", listJson(), null);
                    return;
                }
                if ("/zip".equals(path)) {
                    serveZip(sock);
                    return;
                }
                if ("/stop".equals(path)) {
                    sendText(sock, 200, "application/json", "{\"ok\":true}", null);
                    running = false;
                    try {
                        socket.close();
                    } catch (Exception ignored) {
                    }
                    return;
                }
                if (path.startsWith("/file/")) {
                    serveFile(sock, path.substring("/file/".length()));
                    return;
                }
                sendText(sock, 404, "text/plain", "Not found", null);
                return;
            }

            if ("POST".equals(method)) {
                if (!code.equals(cookie) && !code.equals(params.get("k"))) {
                    sendText(sock, 401, "application/json",
                            "{\"ok\":false,\"error\":\"unauthorized\"}", null);
                    return;
                }
                if ("/upload".equals(path)) {
                    handleUpload(sock, params, headers, in);
                    return;
                }
                if ("/remove".equals(path)) {
                    String id = params.get("id");
                    Entry e;
                    synchronized (entries) {
                        e = entries.remove(id);
                    }
                    if (e != null && e.file != null) {
                        //noinspection ResultOfMethodCallIgnored
                        e.file.delete();
                    }
                    synchronized (saveProgress) {
                        saveProgress.remove(id);
                    }
                    sendText(sock, 200, "application/json", "{\"ok\":true}", null);
                    return;
                }
                if ("/clear".equals(path)) {
                    synchronized (entries) {
                        for (Entry e : entries.values()) {
                            if (e.file != null) {
                                //noinspection ResultOfMethodCallIgnored
                                e.file.delete();
                            }
                        }
                        entries.clear();
                    }
                    synchronized (saveProgress) {
                        saveProgress.clear();
                    }
                    sendText(sock, 200, "application/json", "{\"ok\":true}", null);
                    return;
                }
                sendText(sock, 404, "text/plain", "Not found", null);
                return;
            }
            sendText(sock, 400, "text/plain", "Bad method", null);
        } catch (Exception ignored) {
        }
    }

    private void handleUpload(Socket sock, Map<String, String> params,
                              Map<String, String> headers, BufferedInputStream in) {
        long len;
        try {
            len = Long.parseLong(headers.get("content-length"));
        } catch (Exception e) {
            len = -1;
        }
        if (len < 0 || len > 2_000_000_000L) {
            sendText(sock, 400, "application/json", "{\"ok\":false,\"error\":\"bad size\"}", null);
            return;
        }
        String name = sanitizePath(params.get("name"));
        String id = newId();
        File f = new File(storeDir, id);
        try {
            OutputStream out = new FileOutputStream(f);
            byte[] buf = new byte[65536];
            long remaining = len;
            int n;
            while (remaining > 0
                    && (n = in.read(buf, 0, (int) Math.min(buf.length, remaining))) > 0) {
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.close();
            if (remaining > 0) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                sendText(sock, 400, "application/json", "{\"ok\":false,\"error\":\"incomplete\"}", null);
                return;
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            sendText(sock, 500, "application/json", "{\"ok\":false,\"error\":\"io\"}", null);
            return;
        }
        Entry e = new Entry();
        e.id = id;
        e.name = name;
        e.size = f.length();
        e.file = f;
        e.origin = "remote";
        synchronized (entries) {
            entries.put(id, e);
        }
        sendText(sock, 200, "application/json",
                "{\"ok\":true,\"id\":\"" + id + "\",\"size\":" + f.length() + "}", null);
    }

    private void serveFile(Socket sock, String id) {
        Entry e;
        synchronized (entries) {
            e = entries.get(id);
        }
        if (e == null) {
            sendText(sock, 404, "text/plain", "Not found", null);
            return;
        }
        InputStream src;
        try {
            src = openStream(id);
        } catch (Exception ex) {
            sendText(sock, 500, "text/plain", "Cannot open", null);
            return;
        }
        try {
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: application/octet-stream\r\n");
            // в имени файла не может быть «/» — отдаём только базовое имя
            String enc = URLEncoder.encode(baseName(e.name), "UTF-8").replace("+", "%20");
            h.append("Content-Disposition: attachment; filename*=UTF-8''").append(enc).append("\r\n");
            long size = e.size;
            if (size < 0 && e.file != null) size = e.file.length();
            if (size >= 0) h.append("Content-Length: ").append(size).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            byte[] buf = new byte[65536];
            int n;
            while ((n = src.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            // файл доехал целиком — помечаем как скачанный (для карточки «✓ скачан»)
            synchronized (entries) {
                e.downloaded = true;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                src.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** ZIP со всеми файлами сессии — для кнопки «Скачать всё» на ПК */
    private void serveZip(Socket sock) {
        // ZIP — только файлы, которых у запрашивающего нет: на ПК это файлы, добавленные на телефоне
        List<Entry> snapshot;
        synchronized (entries) {
            snapshot = new ArrayList<>();
            for (Entry e : entries.values()) {
                if ("phone".equals(e.origin)) snapshot.add(e);
            }
        }
        if (snapshot.isEmpty()) {
            sendText(sock, 200, "application/json", "{\"ok\":true,\"empty\":true}", null);
            return;
        }
        try {
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: application/zip\r\n");
            h.append("Content-Disposition: attachment; filename=\"pairfiles.zip\"\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            ZipOutputStream zip = new ZipOutputStream(os);
            java.util.Set<String> used = new java.util.HashSet<>();
            for (Entry e : snapshot) {
                String entryName = baseName(e.name);
                int k = 1;
                while (!used.add(entryName)) {
                    int dot = entryName.lastIndexOf('.');
                    entryName = (dot > 0 ? entryName.substring(0, dot) : entryName)
                            + " (" + (k++) + ")" + (dot > 0 ? entryName.substring(dot) : "");
                }
                InputStream src;
                try {
                    src = openStream(e.id);
                } catch (Exception ex) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(entryName));
                byte[] buf = new byte[65536];
                int n;
                while ((n = src.read(buf)) > 0) {
                    zip.write(buf, 0, n);
                }
                zip.closeEntry();
                src.close();
            }
            zip.finish();
            zip.flush();
            // ZIP доехал целиком — всё, что в него попало, считаем скачанным
            synchronized (entries) {
                for (Entry e : snapshot) e.downloaded = true;
            }
        } catch (Exception ignored) {
        }
    }

    private String listJson() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        synchronized (entries) {
            for (Entry e : entries.values()) {
                if (!first) sb.append(",");
                sb.append("{\"id\":\"").append(e.id)
                        .append("\",\"name\":\"").append(jsonEscape(e.name))
                        .append("\",\"base\":\"").append(jsonEscape(baseName(e.name)))
                        .append("\",\"size\":").append(e.size)
                        .append(",\"origin\":\"").append(e.origin == null ? "phone" : e.origin)
                        .append(\",\"downloaded\":").append(e.downloaded).append("}");
                first = false;
            }
        }
        return sb.append("]").toString();
    }

    private byte[] substitute(byte[] ui) {
        StringBuilder ips = new StringBuilder();
        for (String url : urls()) {
            ips.append("<div>").append(url).append("</div>");
        }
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

    private void sendText(Socket sock, int status, String type, String body, String setCookie) {
        sendBytes(sock, status, type, body.getBytes(StandardCharsets.UTF_8), setCookie);
    }

    private void sendBytes(Socket sock, int status, String type, byte[] body, String setCookie) {
        try {
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n");
            h.append("Content-Type: ").append(type).append("\r\n");
            h.append("Content-Length: ").append(body.length).append("\r\n");
            if (setCookie != null) h.append("Set-Cookie: ").append(setCookie).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            os.write(body);
        } catch (Exception ignored) {
        }
    }

    private static String statusText(int s) {
        switch (s) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    private String readHeader(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] win = new byte[4];
        int c;
        while ((c = in.read()) != -1) {
            buf.write(c);
            win[0] = win[1];
            win[1] = win[2];
            win[2] = win[3];
            win[3] = (byte) c;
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
            } catch (Exception ignored) {
            }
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

    /** путь может содержать «/» (папки), но не выходить за корень */
    private static String sanitizePath(String path) {
        if (path == null || path.trim().isEmpty()) return "file";
        String n = path.trim().replace('\\', '/');
        StringBuilder sb = new StringBuilder();
        for (String seg : n.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) continue;
            String clean = seg.replaceAll("[\\\\:*?\"<>|\\x00-\\x1f]", "_");
            if (clean.length() > 120) clean = clean.substring(0, 120);
            if (sb.length() > 0) sb.append('/');
            sb.append(clean);
        }
        if (sb.length() == 0) return "file";
        if (sb.length() > 240) sb.setLength(240);
        return sb.toString();
    }

    private static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return (i >= 0) ? path.substring(i + 1) : path;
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

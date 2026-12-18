// Jar 启动工具：本地上传 jar、启动/停止服务、查看实时日志。
// 零依赖，JDK 17+：java JarLauncher.java [--port 17890] [--data-dir ./jar-launcher-data]
// 只监听 127.0.0.1，仅供本机使用。

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.jar.JarFile;

public class JarLauncher {
    static Path dataDir;
    static Path jarsDir, logsDir, workDir, configFile;
    static final Map<String, Service> services = new LinkedHashMap<>();
    static final Object lock = new Object();
    static String globalJdkPath = ""; // 全局手动指定的 JDK 路径，留空则自动发现
    static final Map<String, String> javaVersionCache = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));
        int port = 17890;
        dataDir = Paths.get("jar-launcher-data").toAbsolutePath().normalize();
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("--port")) port = Integer.parseInt(args[i + 1]);
            if (args[i].equals("--data-dir")) dataDir = Paths.get(args[i + 1]).toAbsolutePath().normalize();
        }
        jarsDir = dataDir.resolve("jars");
        logsDir = dataDir.resolve("logs");
        workDir = dataDir.resolve("work");
        configFile = dataDir.resolve("config.json");
        Files.createDirectories(jarsDir);
        Files.createDirectories(logsDir);
        Files.createDirectories(workDir);
        loadConfig();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", JarLauncher::handle);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "http"); t.setDaemon(true); return t;
        }));
        server.start();
        String url = "http://localhost:" + port;
        System.out.println("Jar 启动工具已启动：" + url);
        System.out.println("数据目录：" + dataDir);
        System.out.println("按 Ctrl+C 退出（退出时将停止所有子服务）");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (lock) { for (Service s : services.values()) stopProcess(s, true); }
        }));
        try { if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop().browse(URI.create(url)); }
        catch (Exception ignored) { /* 无桌面环境时忽略，用户手动打开上面的地址 */ }
        Thread.currentThread().join();
    }

    // ---------- HTTP 路由 ----------

    static void handle(HttpExchange ex) {
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.equals("/") && method.equals("GET")) {
                send(ex, 200, "text/html; charset=utf-8", INDEX_HTML.getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/api/info") && method.equals("GET")) {
                sendJson(ex, 200, infoJson());
            } else if (path.equals("/api/settings") && method.equals("GET")) {
                synchronized (lock) { sendJson(ex, 200, settingsJson()); }
            } else if (path.equals("/api/settings") && method.equals("POST")) {
                Map<String, String> body = Json.parseFlat(readBody(ex, 64 * 1024));
                synchronized (lock) {
                    if (body.containsKey("globalJdkPath")) {
                        String v = body.get("globalJdkPath").trim();
                        if (!v.isBlank()) normalizeManualJava(v); // 无效路径直接拒绝保存
                        globalJdkPath = v;
                        saveConfig();
                    }
                    sendJson(ex, 200, settingsJson());
                }
            } else if (path.equals("/api/jdk/detect") && method.equals("POST")) {
                Map<String, String> body = Json.parseFlat(readBody(ex, 64 * 1024));
                String v = body.getOrDefault("path", "").trim();
                ResolvedJava r;
                if (!v.isBlank()) {
                    r = new ResolvedJava(normalizeManualJava(v), "手动指定");
                } else {
                    synchronized (lock) { r = resolveJava(""); }
                }
                sendJson(ex, 200, resolvedJson(r));
            } else if (path.equals("/api/services") && method.equals("GET")) {
                synchronized (lock) {
                    StringBuilder sb = new StringBuilder("[");
                    boolean first = true;
                    for (Service s : services.values()) {
                        if (!first) sb.append(',');
                        first = false;
                        sb.append(s.toJson());
                    }
                    sendJson(ex, 200, sb.append(']').toString());
                }
            } else if (path.equals("/api/upload") && method.equals("POST")) {
                handleUpload(ex);
            } else if (path.startsWith("/api/services/")) {
                handleService(ex, path.substring("/api/services/".length()), method);
            } else {
                sendJson(ex, 404, err("not found"));
            }
        } catch (ApiException e) {
            try { sendJson(ex, e.code, err(e.getMessage())); } catch (Exception ignored) {}
        } catch (Exception e) {
            e.printStackTrace();
            try { sendJson(ex, 500, err("服务器内部错误：" + e.getMessage())); } catch (Exception ignored) {}
        }
    }

    static void handleService(HttpExchange ex, String rest, String method) throws Exception {
        String[] parts = rest.split("/");
        String id = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
        String action = parts.length > 1 ? parts[1] : "";
        Service s;
        synchronized (lock) { s = services.get(id); }
        if (s == null) throw new ApiException(404, "服务不存在");

        if (action.equals("start") && method.equals("POST")) {
            synchronized (lock) { startService(s); saveConfig(); }
            sendJson(ex, 200, s.toJson());
        } else if (action.equals("stop") && method.equals("POST")) {
            synchronized (lock) { stopProcess(s, false); }
            sendJson(ex, 200, s.toJson());
        } else if (action.equals("restart") && method.equals("POST")) {
            synchronized (lock) { stopProcess(s, false); startService(s); }
            sendJson(ex, 200, s.toJson());
        } else if (action.equals("config") && method.equals("POST")) {
            Map<String, String> body = Json.parseFlat(readBody(ex, 64 * 1024));
            synchronized (lock) {
                if (s.isAlive()) throw new ApiException(409, "服务运行中，请先停止再修改参数");
                if (body.containsKey("jdkPath")) {
                    String v = body.get("jdkPath").trim();
                    if (!v.isBlank()) normalizeManualJava(v); // 无效路径直接拒绝保存
                    s.jdkPath = v;
                }
                if (body.containsKey("name") && !body.get("name").isBlank()) s.name = body.get("name").trim();
                if (body.containsKey("port")) s.port = parsePort(body.get("port"));
                if (body.containsKey("profile")) s.profile = body.get("profile").trim();
                if (body.containsKey("jvmArgs")) s.jvmArgs = body.get("jvmArgs").trim();
                if (body.containsKey("appArgs")) s.appArgs = body.get("appArgs").trim();
                saveConfig();
            }
            sendJson(ex, 200, s.toJson());
        } else if (action.equals("logs") && method.equals("GET")) {
            long after = queryLong(ex, "after", 0);
            StringBuilder sb = new StringBuilder("{\"next\":");
            List<String> lines;
            long next;
            synchronized (s.logLock) {
                lines = new ArrayList<>();
                for (LogLine l : s.logs) if (l.seq > after) lines.add(l.text);
                next = s.logSeq;
            }
            sb.append(next).append(",\"lines\":[");
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(esc(lines.get(i))).append('"');
            }
            sendJson(ex, 200, sb.append("]}").toString());
        } else if (action.isEmpty() && method.equals("DELETE")) {
            synchronized (lock) {
                stopProcess(s, true);
                services.remove(id);
                Files.deleteIfExists(jarsDir.resolve(s.jarFile));
                saveConfig();
            }
            sendJson(ex, 200, "{\"ok\":true}");
        } else {
            sendJson(ex, 404, err("not found"));
        }
    }

    // ---------- 上传（multipart，流式写盘） ----------

    static void handleUpload(HttpExchange ex) throws Exception {
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        String boundary = null;
        if (ct != null) {
            for (String p : ct.split(";")) {
                p = p.trim();
                if (p.startsWith("boundary=")) boundary = p.substring(9).replaceAll("^\"|\"$", "");
            }
        }
        if (boundary == null || boundary.isEmpty()) throw new ApiException(400, "缺少 multipart boundary");

        Path tmp = Files.createTempFile(jarsDir, "upload-", ".part");
        String fileName = null;
        long size = 0;
        try {
            Multipart mp = new Multipart(ex.getRequestBody(), boundary);
            Multipart.Part part;
            boolean gotFile = false;
            while ((part = mp.nextPart()) != null) {
                if (part.filename != null && !part.filename.isBlank()) {
                    fileName = sanitizeFileName(part.filename);
                    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                        size = part.copyTo(out);
                    }
                    gotFile = true;
                } else {
                    part.copyTo(OutputStream.nullOutputStream());
                }
            }
            if (!gotFile || fileName == null) throw new ApiException(400, "没有收到 jar 文件");
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar"))
                throw new ApiException(400, "只接受 .jar 文件");
            if (size == 0) throw new ApiException(400, "文件为空");
            String mainClass = readMainClass(tmp);
            if (mainClass == null)
                throw new ApiException(400, "无法读取 jar 或缺少 Main-Class，不是可执行 jar");

            String id = UUID.randomUUID().toString().substring(0, 8);
            String stored = id + "-" + fileName;
            Files.move(tmp, jarsDir.resolve(stored), StandardCopyOption.REPLACE_EXISTING);
            Service s = new Service();
            s.id = id;
            s.name = fileName.replaceAll("(?i)\\.jar$", "").replaceAll("[-_]\\d.*$", "");
            if (s.name.isBlank()) s.name = fileName.replaceAll("(?i)\\.jar$", "");
            s.jarFile = stored;
            s.jarName = fileName;
            s.jarSize = size;
            s.port = nextFreePort();
            s.profile = "dev";
            s.jvmArgs = "-Xmx512m";
            s.appArgs = "";
            synchronized (lock) {
                services.put(id, s);
                saveConfig();
            }
            s.addLog("[工具] 已上传 " + fileName + "（" + humanSize(size) + "），Main-Class: " + mainClass);
            sendJson(ex, 200, s.toJson());
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static String sanitizeFileName(String name) {
        // 只取文件名部分，防路径穿越；去掉危险字符
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        base = base.replaceAll("[^\\p{L}\\p{N}._\\- ]", "_").trim();
        if (base.isBlank() || base.equals(".") || base.equals(".."))
            throw new ApiException(400, "文件名不合法");
        return base;
    }

    static String readMainClass(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            if (jf.getManifest() == null) return null;
            return jf.getManifest().getMainAttributes().getValue("Main-Class");
        } catch (Exception e) {
            return null;
        }
    }

    static int nextFreePort() {
        synchronized (lock) {
            Set<Integer> used = new HashSet<>();
            for (Service s : services.values()) used.add(s.port);
            for (int p = 8080; p < 8200; p++) if (!used.contains(p)) return p;
            return 8080;
        }
    }

    // ---------- 进程管理 ----------

    static void startService(Service s) {
        if (s.isAlive()) throw new ApiException(409, "服务已经在运行");
        Path jar = jarsDir.resolve(s.jarFile);
        if (!Files.exists(jar)) throw new ApiException(400, "jar 文件不存在：" + s.jarName);
        if (s.port > 0 && portInUse(s.port))
            throw new ApiException(409, "端口 " + s.port + " 已被占用，请更换端口或先释放占用");
        // 启动前解析并校验 JDK，路径无效时在此报错，不等进程启动失败
        ResolvedJava java = resolveJava(s.jdkPath);

        List<String> cmd = new ArrayList<>();
        cmd.add(java.path);
        cmd.addAll(splitArgs(s.jvmArgs));
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-jar");
        cmd.add(jar.toAbsolutePath().toString());
        if (s.port > 0) cmd.add("--server.port=" + s.port);
        if (s.profile != null && !s.profile.isBlank())
            cmd.add("--spring.profiles.active=" + s.profile);
        cmd.addAll(splitArgs(s.appArgs));

        try {
            Path svcWork = workDir.resolve(s.id);
            Files.createDirectories(svcWork);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(svcWork.toFile());
            pb.redirectErrorStream(true);
            s.addLog("[工具] 使用 JDK：" + java.path + "（" + java.source
                    + "，版本 " + javaVersion(java.path) + "）");
            s.addLog("[工具] 启动命令：" + String.join(" ", cmd));
            Process p = pb.start();
            s.process = p;
            s.pid = p.pid();
            s.startedAt = System.currentTimeMillis();
            s.status = "starting";
            s.exitCode = null;
            Thread reader = new Thread(() -> readLogs(s, p), "log-" + s.id);
            reader.setDaemon(true);
            reader.start();
            Thread watcher = new Thread(() -> watchProcess(s, p), "watch-" + s.id);
            watcher.setDaemon(true);
            watcher.start();
        } catch (IOException e) {
            s.status = "stopped";
            throw new ApiException(500, "启动失败：" + e.getMessage());
        }
    }

    static void readLogs(Service s, Process p) {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) s.addLog(line);
        } catch (IOException ignored) {
            // 进程结束时流关闭，属正常情况
        }
    }

    static void watchProcess(Service s, Process p) {
        // 端口可连通视为启动完成；无端口配置则进程存活即视为运行中
        long deadline = System.currentTimeMillis() + 90_000;
        while (p.isAlive() && System.currentTimeMillis() < deadline) {
            if (s.port <= 0 || canConnect(s.port)) {
                if (s.process == p && p.isAlive()) {
                    s.status = "running";
                    s.addLog("[工具] 服务已就绪" + (s.port > 0 ? "，端口 " + s.port + " 可连通" : ""));
                }
                break;
            }
            sleep(500);
        }
        if (p.isAlive() && s.process == p && s.status.equals("starting")) {
            s.status = "running";
            s.addLog("[工具] 进程存活但端口暂未连通，请查看日志确认");
        }
        try {
            int code = p.waitFor();
            if (s.process == p) {
                s.exitCode = code;
                s.status = "stopped";
                s.pid = 0;
                s.addLog("[工具] 进程已退出，退出码 " + code);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    static void stopProcess(Service s, boolean force) {
        Process p = s.process;
        if (p == null || !p.isAlive()) {
            s.status = "stopped"; s.pid = 0;
            return;
        }
        s.addLog("[工具] 正在停止服务…");
        try {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
            if (!p.waitFor(force ? 2 : 8, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
        s.status = "stopped";
        s.pid = 0;
    }

    static boolean portInUse(int port) {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(port));
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    static boolean canConnect(int port) {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------- JDK 路径解析 ----------
    // 优先级：服务级手动指定 > 全局手动指定 > JAVA_HOME > PATH。
    // 手动指定可填 JDK 根目录或 java 可执行文件完整路径。

    static class ResolvedJava {
        final String path, source;
        ResolvedJava(String path, String source) { this.path = path; this.source = source; }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static String javaExeName() { return isWindows() ? "java.exe" : "java"; }

    static ResolvedJava resolveJava(String serviceJdkPath) {
        if (serviceJdkPath != null && !serviceJdkPath.isBlank())
            return new ResolvedJava(normalizeManualJava(serviceJdkPath), "服务指定");
        if (globalJdkPath != null && !globalJdkPath.isBlank())
            return new ResolvedJava(normalizeManualJava(globalJdkPath), "全局指定");
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            Path exe = Paths.get(javaHome.trim()).resolve("bin").resolve(javaExeName());
            if (Files.isRegularFile(exe))
                return new ResolvedJava(exe.toAbsolutePath().normalize().toString(), "JAVA_HOME");
            // JAVA_HOME 指向无效目录时继续尝试 PATH，不直接报错
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                String d = dir.trim().replaceAll("^\"|\"$", "");
                if (d.isEmpty()) continue;
                Path exe = Paths.get(d).resolve(javaExeName());
                if (Files.isRegularFile(exe) && (isWindows() || Files.isExecutable(exe)))
                    return new ResolvedJava(exe.toAbsolutePath().normalize().toString(), "PATH");
            }
        }
        // PATH 中也找不到时，退回工具自身运行环境（工具能跑说明至少有一份 Java）
        Path own = Paths.get(System.getProperty("java.home"), "bin", javaExeName());
        if (Files.isRegularFile(own))
            return new ResolvedJava(own.toAbsolutePath().normalize().toString(), "工具运行环境");
        throw new ApiException(400,
                "未找到可用的 Java：PATH 和 JAVA_HOME 中都没有，请在设置页手动指定 JDK 路径");
    }

    /** 把手动填写的路径规范化为 java 可执行文件路径，无效时抛 ApiException 说明原因。 */
    static String normalizeManualJava(String input) {
        String v = input.trim().replaceAll("^\"|\"$", "");
        if (v.equals("~") || v.startsWith("~/") || v.startsWith("~\\"))
            v = System.getProperty("user.home") + v.substring(1);
        Path p = Paths.get(v);
        if (Files.isDirectory(p)) {
            Path exe = p.resolve("bin").resolve(javaExeName());
            if (!Files.isRegularFile(exe)) exe = p.resolve(javaExeName()); // 直接填了 bin 目录
            if (Files.isRegularFile(exe)) return checkExecutable(exe, input);
            throw new ApiException(400, "JDK 路径无效：" + input
                    + " 下未找到 bin/" + javaExeName() + "，请填写 JDK 根目录或 java 可执行文件完整路径");
        }
        if (Files.isRegularFile(p)) {
            String name = p.getFileName().toString();
            if (!name.equalsIgnoreCase("java") && !name.equalsIgnoreCase("java.exe"))
                throw new ApiException(400, "JDK 路径无效：" + input
                        + " 不是 java 可执行文件，请填写 JDK 根目录或 java 可执行文件完整路径");
            return checkExecutable(p, input);
        }
        throw new ApiException(400, "JDK 路径不存在：" + input
                + "，请填写 JDK 根目录或 java 可执行文件完整路径");
    }

    static String checkExecutable(Path exe, String input) {
        if (!isWindows() && !Files.isExecutable(exe))
            throw new ApiException(400, "JDK 路径无效：" + exe + " 没有执行权限");
        return exe.toAbsolutePath().normalize().toString();
    }

    /** 运行 java -version 解析版本号，结果按路径缓存，避免反复执行。 */
    static String javaVersion(String exePath) {
        return javaVersionCache.computeIfAbsent(exePath, path -> {
            try {
                Process p = new ProcessBuilder(path, "-version")
                        .redirectErrorStream(true).start();
                String out;
                try (InputStream in = p.getInputStream()) {
                    out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); return "未知"; }
                java.util.regex.Matcher m =
                        java.util.regex.Pattern.compile("version \"([^\"]+)\"").matcher(out);
                if (m.find()) return m.group(1);
                String first = out.lines().findFirst().orElse("").trim();
                return first.isEmpty() ? "未知" : first;
            } catch (Exception e) {
                return "未知";
            }
        });
    }

    static String resolvedJson(ResolvedJava r) {
        return "{\"ok\":true,\"path\":\"" + esc(r.path) + "\",\"source\":\"" + esc(r.source)
                + "\",\"version\":\"" + esc(javaVersion(r.path)) + "\"}";
    }

    static String settingsJson() {
        StringBuilder sb = new StringBuilder("{");
        Service.field(sb, "globalJdkPath", globalJdkPath);
        try {
            ResolvedJava r = resolveJava("");
            sb.append(",\"resolvedPath\":\"").append(esc(r.path))
              .append("\",\"resolvedSource\":\"").append(esc(r.source))
              .append("\",\"resolvedVersion\":\"").append(esc(javaVersion(r.path)))
              .append("\",\"resolvedError\":\"\"");
        } catch (ApiException e) {
            sb.append(",\"resolvedPath\":\"\",\"resolvedSource\":\"\",\"resolvedVersion\":\"\"")
              .append(",\"resolvedError\":\"").append(esc(e.getMessage())).append('"');
        }
        return sb.append('}').toString();
    }

    static String infoJson() {
        StringBuilder sb = new StringBuilder("{");
        Service.field(sb, "javaVersion", System.getProperty("java.version")); sb.append(',');
        Service.field(sb, "dataDir", dataDir.toString());
        synchronized (lock) {
            sb.append(','); Service.field(sb, "globalJdkPath", globalJdkPath);
            try {
                ResolvedJava r = resolveJava("");
                sb.append(",\"resolvedJavaPath\":\"").append(esc(r.path))
                  .append("\",\"resolvedJavaSource\":\"").append(esc(r.source))
                  .append("\",\"resolvedJavaVersion\":\"").append(esc(javaVersion(r.path)))
                  .append("\",\"resolvedJavaError\":\"\"");
            } catch (ApiException e) {
                sb.append(",\"resolvedJavaPath\":\"\",\"resolvedJavaSource\":\"\"")
                  .append(",\"resolvedJavaVersion\":\"\",\"resolvedJavaError\":\"")
                  .append(esc(e.getMessage())).append('"');
            }
        }
        return sb.append('}').toString();
    }

    /** 按空白切分参数，支持双引号包裹。 */
    static List<String> splitArgs(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') inQuote = !inQuote;
            else if (Character.isWhitespace(c) && !inQuote) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    static int parsePort(String v) {
        try {
            int p = Integer.parseInt(v.trim());
            if (p < 0 || p > 65535) throw new NumberFormatException();
            return p;
        } catch (Exception e) {
            throw new ApiException(400, "端口不合法：" + v);
        }
    }

    // ---------- 服务模型 ----------

    static class LogLine { long seq; String text; }

    static class Service {
        String id, name, jarFile, jarName, profile = "", jvmArgs = "", appArgs = "", jdkPath = "";
        long jarSize;
        int port;
        volatile String status = "stopped"; // starting / running / stopped
        volatile Process process;
        volatile long pid, startedAt;
        volatile Integer exitCode;
        final Deque<LogLine> logs = new ArrayDeque<>();
        final Object logLock = new Object();
        long logSeq = 0;
        BufferedWriter logWriter;

        boolean isAlive() { return process != null && process.isAlive(); }

        void addLog(String text) {
            String ts = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            String line = ts + " " + text;
            synchronized (logLock) {
                LogLine l = new LogLine();
                l.seq = ++logSeq;
                l.text = line;
                logs.addLast(l);
                while (logs.size() > 2000) logs.removeFirst();
                try {
                    if (logWriter == null) {
                        logWriter = Files.newBufferedWriter(logsDir.resolve(id + ".log"),
                                StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                    logWriter.write(line);
                    logWriter.newLine();
                    logWriter.flush();
                } catch (IOException ignored) {}
            }
        }

        String toJson() {
            StringBuilder sb = new StringBuilder("{");
            field(sb, "id", id); sb.append(',');
            field(sb, "name", name); sb.append(',');
            field(sb, "jarName", jarName); sb.append(',');
            sb.append("\"jarSize\":").append(jarSize).append(',');
            sb.append("\"port\":").append(port).append(',');
            field(sb, "profile", profile); sb.append(',');
            field(sb, "jvmArgs", jvmArgs); sb.append(',');
            field(sb, "appArgs", appArgs); sb.append(',');
            field(sb, "jdkPath", jdkPath); sb.append(',');
            try {
                ResolvedJava r = resolveJava(jdkPath);
                field(sb, "javaPath", r.path); sb.append(',');
                field(sb, "javaSource", r.source); sb.append(',');
                field(sb, "javaVersion", javaVersion(r.path)); sb.append(',');
                field(sb, "javaError", ""); sb.append(',');
            } catch (ApiException e) {
                field(sb, "javaPath", ""); sb.append(',');
                field(sb, "javaSource", ""); sb.append(',');
                field(sb, "javaVersion", ""); sb.append(',');
                field(sb, "javaError", e.getMessage()); sb.append(',');
            }
            field(sb, "status", isAlive() ? status : "stopped"); sb.append(',');
            sb.append("\"pid\":").append(isAlive() ? pid : 0).append(',');
            sb.append("\"startedAt\":").append(isAlive() ? startedAt : 0).append(',');
            sb.append("\"exitCode\":").append(exitCode == null ? "null" : exitCode);
            return sb.append('}').toString();
        }

        static void field(StringBuilder sb, String k, String v) {
            sb.append('"').append(k).append("\":\"").append(esc(v == null ? "" : v)).append('"');
        }
    }

    // ---------- 配置持久化 ----------

    static void saveConfig() {
        StringBuilder sb = new StringBuilder("{\n  ");
        Service.field(sb, "globalJdkPath", globalJdkPath);
        sb.append(",\n  \"services\": [\n");
        boolean first = true;
        for (Service s : services.values()) {
            if (!first) sb.append(",\n");
            first = false;
            sb.append("    {");
            Service.field(sb, "id", s.id); sb.append(", ");
            Service.field(sb, "name", s.name); sb.append(", ");
            Service.field(sb, "jarFile", s.jarFile); sb.append(", ");
            Service.field(sb, "jarName", s.jarName); sb.append(", ");
            sb.append("\"jarSize\": ").append(s.jarSize).append(", ");
            sb.append("\"port\": ").append(s.port).append(", ");
            Service.field(sb, "profile", s.profile); sb.append(", ");
            Service.field(sb, "jvmArgs", s.jvmArgs); sb.append(", ");
            Service.field(sb, "appArgs", s.appArgs); sb.append(", ");
            Service.field(sb, "jdkPath", s.jdkPath);
            sb.append('}');
        }
        sb.append("\n  ]\n}\n");
        try {
            Path tmp = configFile.resolveSibling("config.json.tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("保存配置失败：" + e.getMessage());
        }
    }

    static void loadConfig() {
        if (!Files.exists(configFile)) return;
        try {
            String text = Files.readString(configFile, StandardCharsets.UTF_8);
            // 新格式为对象（globalJdkPath + services 数组），旧格式为纯服务数组，两者都兼容
            String servicesText = text;
            if (text.stripLeading().startsWith("{")) {
                globalJdkPath = Json.extractStringField(text, "globalJdkPath");
                int idx = text.indexOf("\"services\"");
                int bracket = idx >= 0 ? text.indexOf('[', idx) : -1;
                servicesText = bracket >= 0 ? text.substring(bracket) : "[]";
            }
            for (Map<String, String> m : Json.parseArrayOfFlat(servicesText)) {
                Service s = new Service();
                s.id = m.getOrDefault("id", UUID.randomUUID().toString().substring(0, 8));
                s.name = m.getOrDefault("name", "service");
                s.jarFile = m.getOrDefault("jarFile", "");
                s.jarName = m.getOrDefault("jarName", s.jarFile);
                s.jarSize = parseLong(m.get("jarSize"));
                s.port = (int) parseLong(m.getOrDefault("port", "8080"));
                s.profile = m.getOrDefault("profile", "");
                s.jvmArgs = m.getOrDefault("jvmArgs", "");
                s.appArgs = m.getOrDefault("appArgs", "");
                s.jdkPath = m.getOrDefault("jdkPath", "");
                if (!s.jarFile.isBlank() && Files.exists(jarsDir.resolve(s.jarFile)))
                    services.put(s.id, s);
            }
        } catch (Exception e) {
            System.err.println("读取配置失败，已忽略：" + e.getMessage());
        }
    }

    static long parseLong(String v) {
        try { return Long.parseLong(v.trim()); } catch (Exception e) { return 0; }
    }

    // ---------- multipart 流式解析 ----------

    static class Multipart {
        private final InputStream in;
        private final byte[] boundary;          // "--" + boundary
        private final byte[] endMark;           // "\r\n--" + boundary
        private byte[] buf = new byte[64 * 1024];
        private int start = 0, end = 0;
        private boolean eof = false, finished = false, first = true;

        Multipart(InputStream in, String boundary) {
            this.in = new BufferedInputStream(in, 64 * 1024);
            this.boundary = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
            this.endMark = ("\r\n--" + boundary).getBytes(StandardCharsets.UTF_8);
        }

        class Part {
            String name, filename;
            long copyTo(OutputStream out) throws IOException {
                return copyUntilEndMark(out);
            }
        }

        Part nextPart() throws IOException {
            if (finished) return null;
            if (first) {
                first = false;
                String line;
                do { line = readLine(); } while (line != null && !line.startsWith(new String(boundary, StandardCharsets.UTF_8)));
                if (line == null) { finished = true; return null; }
                if (line.endsWith("--")) { finished = true; return null; }
            }
            Part part = new Part();
            String line;
            while ((line = readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-disposition:")) {
                    part.name = headerParam(line, "name");
                    part.filename = headerParam(line, "filename");
                }
            }
            if (line == null) { finished = true; return null; }
            return part;
        }

        private String headerParam(String line, String key) {
            String needle = key + "=\"";
            int i = line.indexOf(needle);
            if (i < 0) return null;
            int j = line.indexOf('"', i + needle.length());
            if (j < 0) return null;
            String raw = line.substring(i + needle.length(), j);
            // 部分浏览器按 UTF-8 发送文件名，这里做一次还原尝试
            try {
                return new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return raw;
            }
        }

        /** 把当前 part 的内容流式写到 out，直到遇到结束标记。 */
        private long copyUntilEndMark(OutputStream out) throws IOException {
            long total = 0;
            while (true) {
                int idx = indexOf(endMark, start, end);
                if (idx >= 0) {
                    out.write(buf, start, idx - start);
                    total += idx - start;
                    start = idx + endMark.length;
                    String rest = readLine(); // "" 表示还有下一 part，"--" 表示结束
                    if (rest == null || rest.startsWith("--")) finished = true;
                    out.flush();
                    return total;
                }
                int safe = (end - start) - (endMark.length - 1);
                if (safe > 0) {
                    out.write(buf, start, safe);
                    total += safe;
                    start += safe;
                }
                if (!fill()) throw new IOException("multipart 数据不完整");
            }
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                for (int i = start; i < end; i++) {
                    if (buf[i] == '\n') {
                        int len = i - start;
                        if (len > 0 && buf[i - 1] == '\r') len--;
                        line.write(buf, start, len);
                        start = i + 1;
                        return line.toString(StandardCharsets.UTF_8);
                    }
                }
                if (end > start) {
                    line.write(buf, start, end - start);
                    start = end;
                }
                if (!fill()) {
                    return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
                }
            }
        }

        private boolean fill() throws IOException {
            if (eof) return false;
            if (start > 0) {
                System.arraycopy(buf, start, buf, 0, end - start);
                end -= start;
                start = 0;
            }
            if (end == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
            int n = in.read(buf, end, buf.length - end);
            if (n < 0) { eof = true; return false; }
            end += n;
            return true;
        }

        private int indexOf(byte[] pat, int from, int to) {
            outer:
            for (int i = from; i + pat.length <= to; i++) {
                for (int j = 0; j < pat.length; j++)
                    if (buf[i + j] != pat[j]) continue outer;
                return i;
            }
            return -1;
        }
    }

    // ---------- 极简 JSON（扁平对象） ----------

    static class Json {
        static Map<String, String> parseFlat(String text) {
            List<Map<String, String>> list = parseArrayOfFlat("[" + text + "]");
            return list.isEmpty() ? Map.of() : list.get(0);
        }

        static List<Map<String, String>> parseArrayOfFlat(String text) {
            List<Map<String, String>> out = new ArrayList<>();
            int[] pos = {0};
            skipWs(text, pos);
            if (peek(text, pos) == '[') pos[0]++;
            while (true) {
                skipWs(text, pos);
                char c = peek(text, pos);
                if (c == ']' || c == 0) break;
                if (c == ',') { pos[0]++; continue; }
                if (c == '{') out.add(parseObject(text, pos));
                else break;
            }
            return out;
        }

        private static Map<String, String> parseObject(String text, int[] pos) {
            Map<String, String> map = new LinkedHashMap<>();
            pos[0]++; // {
            while (true) {
                skipWs(text, pos);
                char c = peek(text, pos);
                if (c == '}' || c == 0) { pos[0]++; break; }
                if (c == ',') { pos[0]++; continue; }
                String key = parseString(text, pos);
                skipWs(text, pos);
                if (peek(text, pos) == ':') pos[0]++;
                skipWs(text, pos);
                String value;
                if (peek(text, pos) == '"') value = parseString(text, pos);
                else {
                    int s = pos[0];
                    while (pos[0] < text.length() && ",}] \t\r\n".indexOf(text.charAt(pos[0])) < 0) pos[0]++;
                    value = text.substring(s, pos[0]);
                    if (value.equals("null")) value = "";
                }
                map.put(key, value);
            }
            return map;
        }

        /** 从 JSON 文本中提取某个字符串字段的值，找不到返回空串。 */
        static String extractStringField(String text, String key) {
            int i = text.indexOf("\"" + key + "\"");
            if (i < 0) return "";
            int colon = text.indexOf(':', i + key.length() + 2);
            if (colon < 0) return "";
            int[] pos = {colon + 1};
            skipWs(text, pos);
            return peek(text, pos) == '"' ? parseString(text, pos) : "";
        }

        private static String parseString(String text, int[] pos) {
            StringBuilder sb = new StringBuilder();
            if (peek(text, pos) == '"') pos[0]++;
            while (pos[0] < text.length()) {
                char c = text.charAt(pos[0]++);
                if (c == '"') break;
                if (c == '\\' && pos[0] < text.length()) {
                    char e = text.charAt(pos[0]++);
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos[0] + 4 <= text.length()) {
                                sb.append((char) Integer.parseInt(text.substring(pos[0], pos[0] + 4), 16));
                                pos[0] += 4;
                            }
                        }
                        default -> sb.append(e);
                    }
                } else sb.append(c);
            }
            return sb.toString();
        }

        private static void skipWs(String text, int[] pos) {
            while (pos[0] < text.length() && Character.isWhitespace(text.charAt(pos[0]))) pos[0]++;
        }

        private static char peek(String text, int[] pos) {
            return pos[0] < text.length() ? text.charAt(pos[0]) : 0;
        }
    }

    // ---------- 通用 ----------

    static class ApiException extends RuntimeException {
        final int code;
        ApiException(int code, String msg) { super(msg); this.code = code; }
    }

    static String err(String msg) { return "{\"error\":\"" + esc(msg) + "\"}"; }

    static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / 1048576.0);
    }

    static String readBody(HttpExchange ex, int max) throws IOException {
        byte[] data = ex.getRequestBody().readNBytes(max);
        return new String(data, StandardCharsets.UTF_8);
    }

    static long queryLong(HttpExchange ex, String key, long def) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return def;
        for (String p : q.split("&")) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) {
                try { return Long.parseLong(kv[1]); } catch (Exception e) { return def; }
            }
        }
        return def;
    }

    static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        send(ex, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(body); }
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ---------- 前端页面（Material Design 3 风格） ----------

    static final String INDEX_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Jar 启动工具</title>
<style>
  :root{
    --primary:#6750a4; --on-primary:#fff; --primary-container:#eaddff; --on-primary-container:#21005d;
    --surface:#fef7ff; --surface-1:#f7f2fa; --surface-2:#f3edf7; --surface-3:#ece6f0;
    --on-surface:#1d1b20; --on-surface-variant:#49454f; --outline:#cac4d0;
    --green:#1e7d46; --green-container:#c8f2d8; --red:#b3261e; --red-container:#f9dedc;
    --amber:#8a6100; --amber-container:#ffe9b8;
    --radius:24px; --shadow:0 1px 3px rgba(0,0,0,.08),0 4px 16px rgba(0,0,0,.06);
  }
  body.dark{
    --primary:#d0bcff; --on-primary:#381e72; --primary-container:#4f378b; --on-primary-container:#eaddff;
    --surface:#141218; --surface-1:#1d1b20; --surface-2:#211f26; --surface-3:#2b2930;
    --on-surface:#e6e0e9; --on-surface-variant:#cac4d0; --outline:#49454f;
    --green:#7bdba4; --green-container:#0f3d24; --red:#f2b8b5; --red-container:#601410;
    --amber:#ffd97a; --amber-container:#4a3800;
    --shadow:0 1px 3px rgba(0,0,0,.4),0 4px 16px rgba(0,0,0,.3);
  }
  *{box-sizing:border-box;margin:0;padding:0}
  body{font-family:"PingFang SC","Microsoft YaHei",system-ui,sans-serif;background:var(--surface);color:var(--on-surface);transition:background .3s,color .3s}
  .app{display:flex;min-height:100vh}
  nav{width:96px;background:var(--surface-1);display:flex;flex-direction:column;align-items:center;padding:20px 0;gap:8px;position:sticky;top:0;height:100vh}
  .logo{width:52px;height:52px;border-radius:16px;background:var(--primary);color:var(--on-primary);display:flex;align-items:center;justify-content:center;font-size:24px;margin-bottom:20px}
  .nav-item{width:72px;padding:8px 0 6px;border-radius:16px;text-align:center;cursor:pointer;color:var(--on-surface-variant);font-size:12px;transition:background .2s}
  .nav-item .icon{font-size:22px;display:block;margin-bottom:2px}
  .nav-item.active{background:var(--primary-container);color:var(--on-primary-container);font-weight:600}
  .nav-spacer{flex:1}
  .theme-btn{width:48px;height:48px;border-radius:50%;border:1px solid var(--outline);background:transparent;color:var(--on-surface);font-size:20px;cursor:pointer}
  main{flex:1;padding:32px 40px;max-width:980px;margin:0 auto;width:100%}
  header{display:flex;align-items:center;justify-content:space-between;margin-bottom:8px}
  h1{font-size:28px;font-weight:600}
  .subtitle{color:var(--on-surface-variant);font-size:14px;margin-bottom:28px}
  .overview{display:grid;grid-template-columns:repeat(3,1fr);gap:16px;margin-bottom:24px}
  .stat{background:var(--surface-2);border-radius:var(--radius);padding:20px}
  .stat .num{font-size:32px;font-weight:600}
  .stat .label{color:var(--on-surface-variant);font-size:13px;margin-top:4px}
  .drop{border:2px dashed var(--outline);border-radius:var(--radius);padding:32px;text-align:center;color:var(--on-surface-variant);margin-bottom:24px;cursor:pointer;transition:all .2s}
  .drop:hover,.drop.over{border-color:var(--primary);background:var(--primary-container);color:var(--on-primary-container)}
  .drop .big{font-size:36px;margin-bottom:8px}
  .progress{height:6px;background:var(--surface-3);border-radius:999px;margin-top:16px;overflow:hidden;display:none}
  .progress div{height:100%;background:var(--primary);width:0;transition:width .2s}
  .card{background:var(--surface-1);border-radius:var(--radius);padding:22px 24px;margin-bottom:16px;box-shadow:var(--shadow)}
  .card-top{display:flex;align-items:center;gap:16px}
  .avatar{width:52px;height:52px;border-radius:16px;background:var(--primary-container);color:var(--on-primary-container);display:flex;align-items:center;justify-content:center;font-size:24px;flex-shrink:0}
  .card-title{font-size:17px;font-weight:600}
  .card-sub{color:var(--on-surface-variant);font-size:13px;margin-top:2px;word-break:break-all}
  .spacer{flex:1}
  .chip{font-size:12px;font-weight:600;padding:5px 12px;border-radius:999px;white-space:nowrap}
  .chip.running{background:var(--green-container);color:var(--green)}
  .chip.stopped{background:var(--surface-3);color:var(--on-surface-variant)}
  .chip.starting{background:var(--amber-container);color:var(--amber)}
  .meta{display:flex;gap:24px;flex-wrap:wrap;margin-top:16px;color:var(--on-surface-variant);font-size:13px}
  .meta b{color:var(--on-surface);font-weight:600}
  .actions{display:flex;gap:12px;margin-top:18px;flex-wrap:wrap;align-items:center}
  button{font-family:inherit;font-size:14px;font-weight:600;border:none;border-radius:999px;padding:10px 24px;cursor:pointer;transition:opacity .2s}
  button:hover{opacity:.85}
  button:disabled{opacity:.4;cursor:not-allowed}
  .btn-filled{background:var(--primary);color:var(--on-primary)}
  .btn-tonal{background:var(--primary-container);color:var(--on-primary-container)}
  .btn-outline{background:transparent;border:1px solid var(--outline);color:var(--primary)}
  .btn-danger{background:var(--red-container);color:var(--red)}
  .empty{color:var(--on-surface-variant);text-align:center;padding:40px 0;font-size:14px}
  .log-box{background:#16131c;color:#d6d0e4;border-radius:var(--radius);padding:20px 24px;font-family:"SF Mono",Consolas,monospace;font-size:12.5px;line-height:1.7;height:420px;overflow-y:auto;white-space:pre-wrap;word-break:break-all}
  .section{display:none}.section.active{display:block}
  .setting-row{display:flex;align-items:center;justify-content:space-between;gap:20px;background:var(--surface-1);border-radius:var(--radius);padding:18px 24px;margin-bottom:12px}
  .setting-row .desc{color:var(--on-surface-variant);font-size:13px;margin-top:2px}
  .switch{width:52px;height:32px;border-radius:999px;background:var(--surface-3);border:2px solid var(--outline);position:relative;cursor:pointer;flex-shrink:0;transition:background .2s}
  .switch::after{content:"";position:absolute;top:50%;left:6px;transform:translateY(-50%);width:16px;height:16px;border-radius:50%;background:var(--on-surface-variant);transition:all .2s}
  .switch.on{background:var(--primary);border-color:var(--primary)}
  .switch.on::after{left:26px;width:22px;height:22px;background:var(--on-primary)}
  input[type=text],input[type=number],select{font-family:inherit;font-size:14px;padding:10px 16px;border-radius:12px;border:1px solid var(--outline);background:var(--surface);color:var(--on-surface)}
  .toast{position:fixed;bottom:28px;left:50%;transform:translateX(-50%) translateY(80px);background:#322f35;color:#f5eff7;padding:14px 24px;border-radius:14px;font-size:14px;box-shadow:var(--shadow);transition:transform .35s;z-index:20;max-width:90vw}
  .toast.show{transform:translateX(-50%) translateY(0)}
  dialog{border:none;border-radius:28px;background:var(--surface-1);color:var(--on-surface);padding:28px;width:min(480px,92vw);box-shadow:var(--shadow)}
  dialog::backdrop{background:rgba(0,0,0,.4)}
  dialog h2{font-size:20px;margin-bottom:20px}
  .form-row{margin-bottom:16px}
  .form-row label{display:block;font-size:13px;color:var(--on-surface-variant);margin-bottom:6px}
  .form-row input{width:100%}
  .form-actions{display:flex;justify-content:flex-end;gap:12px;margin-top:24px}
  .jdk-box{background:var(--surface-1);border-radius:var(--radius);padding:18px 24px;margin-bottom:12px}
  .jdk-controls{display:flex;gap:12px;margin-top:14px;flex-wrap:wrap}
  .jdk-controls input{flex:1;min-width:260px}
  .jdk-result{font-size:13px;color:var(--on-surface-variant);margin-top:12px;word-break:break-all;line-height:1.6}
  .jdk-result b{color:var(--on-surface)}
  .jdk-result.error{color:var(--red)}
  .meta .jdk-error{color:var(--red);font-weight:600}
  @media(max-width:640px){main{padding:20px 16px}.overview{grid-template-columns:1fr}nav{width:72px}}
</style>
</head>
<body>
<div class="app">
  <nav>
    <div class="logo">☕</div>
    <div class="nav-item active" data-page="services"><span class="icon">▦</span>服务</div>
    <div class="nav-item" data-page="logs"><span class="icon">≣</span>日志</div>
    <div class="nav-item" data-page="settings"><span class="icon">⚙</span>设置</div>
    <div class="nav-spacer"></div>
    <button class="theme-btn" id="themeBtn" title="深浅模式">🌙</button>
  </nav>
  <main>
    <section class="section active" id="page-services">
      <header><h1>服务</h1></header>
      <p class="subtitle">上传网关 jar，在本地启动和管理服务</p>
      <div class="overview">
        <div class="stat"><div class="num" id="statRunning">0</div><div class="label">运行中</div></div>
        <div class="stat"><div class="num" id="statTotal">0</div><div class="label">全部服务</div></div>
        <div class="stat"><div class="num" id="statJdk">—</div><div class="label">JDK 版本</div></div>
      </div>
      <div class="drop" id="drop">
        <div class="big">⬆</div>
        <div><b>拖拽 jar 包到这里</b>，或点击选择文件</div>
        <div style="font-size:12px;margin-top:6px">校验 Main-Class 后保存到本地数据目录</div>
        <div class="progress" id="uploadProgress"><div></div></div>
        <input type="file" id="fileInput" accept=".jar" hidden>
      </div>
      <div id="cards"></div>
    </section>
    <section class="section" id="page-logs">
      <header><h1>日志</h1></header>
      <p class="subtitle">实时输出，启动失败先看这里</p>
      <div class="actions" style="margin:0 0 16px">
        <select id="logSelect"></select>
        <label style="font-size:13px;color:var(--on-surface-variant)"><input type="checkbox" id="logPause"> 暂停滚动</label>
      </div>
      <div class="log-box" id="logBox"></div>
      <div class="actions">
        <button class="btn-outline" id="clearLogBtn">清空显示</button>
        <button class="btn-tonal" id="downloadLogBtn">导出当前日志</button>
      </div>
    </section>
    <section class="section" id="page-settings">
      <header><h1>设置</h1></header>
      <p class="subtitle">工具自身的偏好，与单个服务的启动参数分开</p>
      <div class="jdk-box">
        <b>JDK 路径</b>
        <div class="desc" style="color:var(--on-surface-variant);font-size:13px;margin-top:2px">留空时自动发现：先找 JAVA_HOME，再找 PATH。可填 JDK 根目录或 java 可执行文件完整路径；单个服务可在「启动参数」中单独指定，优先级更高。</div>
        <div class="jdk-controls">
          <input type="text" id="globalJdkPath" placeholder="如 C:\\Program Files\\Java\\jdk-17 或 /usr/lib/jvm/java-17-openjdk">
          <button class="btn-tonal" id="detectJdkBtn">检测</button>
          <button class="btn-filled" id="saveJdkBtn">保存</button>
        </div>
        <div class="jdk-result" id="jdkResult">正在检测当前 JDK…</div>
      </div>
      <div class="setting-row">
        <div><b>深色模式</b><div class="desc">Material Design 3 色调分层</div></div>
        <div class="switch" id="darkSwitch"></div>
      </div>
      <div class="setting-row">
        <div><b>默认 JVM 参数</b><div class="desc">新上传服务时预填，可在服务卡片中单独修改</div></div>
        <input type="text" id="defaultJvm" value="-Xmx512m" style="width:200px">
      </div>
      <div class="setting-row">
        <div><b>数据目录</b><div class="desc">jar、日志与 config.json 的存放位置</div></div>
        <span id="dataDir" style="font-size:13px;color:var(--on-surface-variant);word-break:break-all;text-align:right"></span>
      </div>
    </section>
  </main>
</div>
<dialog id="configDialog">
  <h2>启动参数</h2>
  <div class="form-row"><label>服务名称</label><input type="text" id="cfgName"></div>
  <div class="form-row"><label>端口（0 表示不传 --server.port）</label><input type="number" id="cfgPort" min="0" max="65535"></div>
  <div class="form-row"><label>Spring Profile（留空不传）</label><input type="text" id="cfgProfile" placeholder="dev"></div>
  <div class="form-row"><label>JVM 参数</label><input type="text" id="cfgJvm" placeholder="-Xmx512m"></div>
  <div class="form-row"><label>应用参数（追加在 jar 之后）</label><input type="text" id="cfgApp" placeholder="--spring.config.location=file:./application.yml"></div>
  <div class="form-row"><label>JDK 路径（留空用全局设置；可填根目录或 java 可执行文件路径）</label><input type="text" id="cfgJdk" placeholder="留空则按全局设置 / JAVA_HOME / PATH 自动发现"></div>
  <div class="form-actions">
    <button class="btn-outline" id="cfgCancel">取消</button>
    <button class="btn-filled" id="cfgSave">保存</button>
  </div>
</dialog>
<div class="toast" id="toast"></div>
<script>
let services=[], logServiceId=null, logAfter=0, logLines=[], cfgId=null;
const statusText={running:"● 运行中",stopped:"○ 已停止",starting:"◐ 启动中"};
function esc(s){return String(s==null?"":s).replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]))}
function humanSize(b){if(b<1024)return b+" B";if(b<1048576)return (b/1024).toFixed(1)+" KB";return (b/1048576).toFixed(1)+" MB"}
function uptime(s){
  if(!s.startedAt)return "—";
  let sec=Math.max(0,Math.floor((Date.now()-s.startedAt)/1000));
  const h=String(Math.floor(sec/3600)).padStart(2,"0"),m=String(Math.floor(sec%3600/60)).padStart(2,"0"),x=String(sec%60).padStart(2,"0");
  return h+":"+m+":"+x;
}
async function api(path,opts){
  const r=await fetch(path,opts);
  const data=await r.json().catch(()=>({}));
  if(!r.ok)throw new Error(data.error||("请求失败 "+r.status));
  return data;
}
async function refresh(){
  try{
    services=await api("/api/services");
    render();
  }catch(e){/* 工具退出后轮询失败，静默 */ }
}
function render(){
  const box=document.getElementById("cards");
  if(!services.length){
    box.innerHTML='<div class="empty">还没有服务，先上传一个 jar 包</div>';
  }else{
    box.innerHTML=services.map(s=>`
    <div class="card">
      <div class="card-top">
        <div class="avatar">☕</div>
        <div><div class="card-title">${esc(s.name)}</div><div class="card-sub">${esc(s.jarName)} · ${humanSize(s.jarSize)}</div></div>
        <div class="spacer"></div>
        <span class="chip ${s.status}">${statusText[s.status]||s.status}</span>
      </div>
      <div class="meta">
        <span>端口 <b>${s.port||"—"}</b></span>
        <span>Profile <b>${esc(s.profile||"—")}</b></span>
        <span>PID <b>${s.pid||"—"}</b></span>
        <span>运行时长 <b>${uptime(s)}</b></span>
        ${s.javaError?`<span class="jdk-error" title="${esc(s.javaError)}">JDK 路径无效</span>`
          :`<span title="${esc(s.javaPath||"")}">JDK <b>${esc(s.javaVersion||"—")}</b>（${esc(s.javaSource||"")}）</span>`}
        ${s.exitCode!=null&&s.status==="stopped"?`<span>退出码 <b>${s.exitCode}</b></span>`:""}
      </div>
      <div class="actions">
        ${s.status==="running"||s.status==="starting"
          ?`<button class="btn-danger" onclick="act('${s.id}','stop')">停止</button>
            <button class="btn-tonal" onclick="act('${s.id}','restart')">重启</button>`
          :`<button class="btn-filled" onclick="act('${s.id}','start')">启动</button>`}
        <button class="btn-outline" onclick="viewLog('${s.id}')">查看日志</button>
        <button class="btn-outline" onclick="openConfig('${s.id}')" ${s.status!=="stopped"?"disabled title='运行中不可修改'":""}>启动参数</button>
        <button class="btn-outline" onclick="delSvc('${s.id}')">删除</button>
      </div>
    </div>`).join("");
  }
  document.getElementById("statRunning").textContent=services.filter(s=>s.status==="running").length;
  document.getElementById("statTotal").textContent=services.length;
  const sel=document.getElementById("logSelect");
  const cur=sel.value;
  sel.innerHTML=services.map(s=>`<option value="${s.id}">${esc(s.name)}</option>`).join("");
  if(services.some(s=>s.id===cur))sel.value=cur;
  else if(services.length&&!logServiceId){sel.value=services[0].id;switchLog(services[0].id)}
}
async function act(id,action){
  try{
    await api("/api/services/"+id+"/"+action,{method:"POST"});
    toast(action==="start"?"正在启动…":action==="stop"?"已停止":"正在重启…");
    if(action!=="stop")viewLog(id);
  }catch(e){toast(e.message)}
  refresh();
}
async function delSvc(id){
  const s=services.find(x=>x.id===id);
  if(!confirm("删除服务「"+(s?s.name:id)+"」？jar 文件会一并删除，日志保留。"))return;
  try{await api("/api/services/"+id,{method:"DELETE"});toast("已删除")}catch(e){toast(e.message)}
  if(logServiceId===id){logServiceId=null;logAfter=0;logLines=[];document.getElementById("logBox").textContent=""}
  refresh();
}
function openConfig(id){
  const s=services.find(x=>x.id===id);if(!s)return;
  cfgId=id;
  document.getElementById("cfgName").value=s.name;
  document.getElementById("cfgPort").value=s.port;
  document.getElementById("cfgProfile").value=s.profile||"";
  document.getElementById("cfgJvm").value=s.jvmArgs||"";
  document.getElementById("cfgApp").value=s.appArgs||"";
  document.getElementById("cfgJdk").value=s.jdkPath||"";
  document.getElementById("configDialog").showModal();
}
document.getElementById("cfgCancel").onclick=()=>document.getElementById("configDialog").close();
document.getElementById("cfgSave").onclick=async()=>{
  try{
    await api("/api/services/"+cfgId+"/config",{method:"POST",headers:{"Content-Type":"application/json"},
      body:JSON.stringify({
        name:document.getElementById("cfgName").value,
        port:Number(document.getElementById("cfgPort").value),
        profile:document.getElementById("cfgProfile").value,
        jvmArgs:document.getElementById("cfgJvm").value,
        appArgs:document.getElementById("cfgApp").value,
        jdkPath:document.getElementById("cfgJdk").value
      })});
    document.getElementById("configDialog").close();
    toast("参数已保存");
  }catch(e){toast(e.message)}
  refresh();
};
/* 日志 */
function switchLog(id){
  logServiceId=id;logAfter=0;logLines=[];
  document.getElementById("logBox").textContent="";
  pollLogs();
}
function viewLog(id){
  document.querySelectorAll(".nav-item").forEach(n=>n.classList.toggle("active",n.dataset.page==="logs"));
  document.querySelectorAll(".section").forEach(sec=>sec.classList.toggle("active",sec.id==="page-logs"));
  document.getElementById("logSelect").value=id;
  if(logServiceId!==id)switchLog(id);
}
document.getElementById("logSelect").onchange=e=>switchLog(e.target.value);
async function pollLogs(){
  if(!logServiceId)return;
  try{
    const data=await api("/api/services/"+logServiceId+"/logs?after="+logAfter);
    if(data.lines.length){
      logLines.push(...data.lines);
      const box=document.getElementById("logBox");
      box.textContent+=data.lines.join("\n")+"\n";
      if(!document.getElementById("logPause").checked)box.scrollTop=box.scrollHeight;
    }
    logAfter=data.next;
  }catch(e){}
}
document.getElementById("clearLogBtn").onclick=()=>{
  document.getElementById("logBox").textContent="";logLines=[];
};
document.getElementById("downloadLogBtn").onclick=()=>{
  const s=services.find(x=>x.id===logServiceId);
  const blob=new Blob([logLines.join("\n")],{type:"text/plain;charset=utf-8"});
  const a=document.createElement("a");
  a.href=URL.createObjectURL(blob);
  a.download=(s?s.name:"service")+".log";
  a.click();
  URL.revokeObjectURL(a.href);
};
/* 上传 */
const drop=document.getElementById("drop"),fileInput=document.getElementById("fileInput");
drop.onclick=()=>fileInput.click();
drop.ondragover=e=>{e.preventDefault();drop.classList.add("over")};
drop.ondragleave=()=>drop.classList.remove("over");
drop.ondrop=e=>{e.preventDefault();drop.classList.remove("over");upload(e.dataTransfer.files[0])};
fileInput.onchange=()=>{upload(fileInput.files[0]);fileInput.value=""};
function upload(f){
  if(!f)return;
  if(!f.name.toLowerCase().endsWith(".jar")){toast("请选择 .jar 文件");return}
  const fd=new FormData();
  fd.append("file",f);
  const xhr=new XMLHttpRequest();
  const bar=document.getElementById("uploadProgress");
  bar.style.display="block";
  xhr.upload.onprogress=e=>{
    if(e.lengthComputable)bar.firstElementChild.style.width=Math.round(e.loaded/e.total*100)+"%";
  };
  xhr.onload=async()=>{
    bar.style.display="none";bar.firstElementChild.style.width="0";
    let data={};try{data=JSON.parse(xhr.responseText)}catch(e){}
    if(xhr.status>=200&&xhr.status<300){
      toast("已添加 "+f.name);
      const defJvm=document.getElementById("defaultJvm").value.trim();
      if(defJvm&&data.id&&defJvm!==data.jvmArgs){
        try{await api("/api/services/"+data.id+"/config",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({jvmArgs:defJvm})})}catch(e){}
      }
    }else toast(data.error||"上传失败");
    refresh();
  };
  xhr.onerror=()=>{bar.style.display="none";toast("上传失败，请确认工具仍在运行")};
  xhr.open("POST","/api/upload");
  xhr.send(fd);
}
/* 导航与主题 */
document.querySelectorAll(".nav-item").forEach(n=>n.onclick=()=>{
  document.querySelectorAll(".nav-item").forEach(x=>x.classList.toggle("active",x===n));
  document.querySelectorAll(".section").forEach(sec=>sec.classList.toggle("active",sec.id==="page-"+n.dataset.page));
});
const themeBtn=document.getElementById("themeBtn"),darkSwitch=document.getElementById("darkSwitch");
function setDark(d){
  document.body.classList.toggle("dark",d);
  themeBtn.textContent=d?"☀️":"🌙";
  darkSwitch.classList.toggle("on",d);
  localStorage.setItem("jar-launcher-dark",d?"1":"0");
}
themeBtn.onclick=()=>setDark(!document.body.classList.contains("dark"));
darkSwitch.onclick=()=>setDark(!document.body.classList.contains("dark"));
setDark(localStorage.getItem("jar-launcher-dark")==="1");
const defJvmInput=document.getElementById("defaultJvm");
defJvmInput.value=localStorage.getItem("jar-launcher-default-jvm")||"-Xmx512m";
defJvmInput.onchange=()=>localStorage.setItem("jar-launcher-default-jvm",defJvmInput.value);
let toastTimer;
function toast(msg){
  const t=document.getElementById("toast");t.textContent=msg;t.classList.add("show");
  clearTimeout(toastTimer);toastTimer=setTimeout(()=>t.classList.remove("show"),3200);
}
/* JDK 设置 */
function showJdkResult(data){
  const el=document.getElementById("jdkResult");
  if(data.resolvedError){
    el.className="jdk-result error";
    el.textContent=data.resolvedError;
  }else{
    el.className="jdk-result";
    el.innerHTML="当前实际使用：<b>"+esc(data.resolvedPath)+"</b>（来源："+esc(data.resolvedSource)
      +"，版本 "+esc(data.resolvedVersion)+"）";
    document.getElementById("statJdk").textContent=String(data.resolvedVersion||"—").split(".")[0];
  }
}
async function loadSettings(){
  try{
    const data=await api("/api/settings");
    document.getElementById("globalJdkPath").value=data.globalJdkPath||"";
    showJdkResult(data);
  }catch(e){}
}
document.getElementById("detectJdkBtn").onclick=async()=>{
  const el=document.getElementById("jdkResult");
  el.className="jdk-result";el.textContent="检测中…";
  try{
    const data=await api("/api/jdk/detect",{method:"POST",headers:{"Content-Type":"application/json"},
      body:JSON.stringify({path:document.getElementById("globalJdkPath").value})});
    el.innerHTML="检测通过：<b>"+esc(data.path)+"</b>（来源："+esc(data.source)+"，版本 "+esc(data.version)+"）";
  }catch(e){
    el.className="jdk-result error";el.textContent=e.message;
  }
};
document.getElementById("saveJdkBtn").onclick=async()=>{
  try{
    const data=await api("/api/settings",{method:"POST",headers:{"Content-Type":"application/json"},
      body:JSON.stringify({globalJdkPath:document.getElementById("globalJdkPath").value})});
    showJdkResult(data);
    toast("JDK 路径已保存");
    refresh();
  }catch(e){
    const el=document.getElementById("jdkResult");
    el.className="jdk-result error";el.textContent=e.message;
    toast(e.message);
  }
};
api("/api/info").then(info=>{
  document.getElementById("statJdk").textContent=String(info.resolvedJavaVersion||info.javaVersion).split(".")[0];
  document.getElementById("dataDir").textContent=info.dataDir;
}).catch(()=>{});
loadSettings();
refresh();
setInterval(()=>{if(!document.getElementById("configDialog").open)refresh()},2000);
setInterval(pollLogs,1000);
</script>
</body>
</html>
""";
}

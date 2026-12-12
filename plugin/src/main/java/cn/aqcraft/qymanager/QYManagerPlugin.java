package cn.aqcraft.qymanager;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * QYManager：只读/运维 HTTP 接口。
 *
 * 安全约束：
 * - 默认只监听 127.0.0.1，不占公网端口；
 * - 所有请求必须带 Bearer Token；
 * - 配置文件读取自动打码敏感键；
 * - 文件接口限制扩展名并阻止目录穿越；
 * - mode 控制可执行的操作范围。
 */
public final class QYManagerPlugin extends JavaPlugin {

    private HttpServer server;
    private String token;
    private String mode;
    private List<String> allowedIps = new ArrayList<>();
    private List<String> redactKeys = new ArrayList<>();
    private List<String> readableExt = new ArrayList<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        mode = getConfig().getString("mode", "readonly").toLowerCase(Locale.ROOT);
        allowedIps = getConfig().getStringList("allowed-ips");
        redactKeys = getConfig().getStringList("redact-keys");
        readableExt = getConfig().getStringList("readable-extensions");

        token = getConfig().getString("token", "");
        if (token == null || token.isBlank()) {
            token = generateToken();
            getLogger().warning("未配置 token，已自动生成，写入 logs/QYManager-token.txt");
            try {
                Files.writeString(new File(getDataFolder(), "../logs/QYManager-token.txt").toPath(),
                        token, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }

        String host = getConfig().getString("host", "127.0.0.1");
        int port = getConfig().getInt("port", 8765);
        try {
            server = HttpServer.create(new InetSocketAddress(host, port), 0);
            server.createContext("/api/", this::handle);
            server.setExecutor(Executors.newFixedThreadPool(2));
            server.start();
            getLogger().info("QYManager 已启动: http://" + host + ":" + port + " (mode=" + mode + ")");
        } catch (IOException e) {
            getLogger().severe("QYManager 启动失败: " + e.getMessage());
        }
    }

    @Override
    public void onDisable() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ HTTP

    private void handle(HttpExchange ex) throws IOException {
        try {
            String ip = ex.getRemoteAddress().getAddress().getHostAddress();
            if (!allowedIps.isEmpty() && !allowedIps.contains(ip)) {
                send(ex, 403, json(Map.of("error", "ip not allowed")));
                return;
            }
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.equals("Bearer " + token)) {
                send(ex, 401, json(Map.of("error", "unauthorized")));
                return;
            }

            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());

            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                if (path.equals("/api/config")) {
                    send(ex, 200, writeConfig(q.get("file"), readBody(ex)));
                    return;
                }
                if (path.equals("/api/command")) {
                    send(ex, 200, runCommand(q.getOrDefault("cmd", "")));
                    return;
                }
            }

            switch (path) {
                case "/api/status" -> send(ex, 200, status());
                case "/api/plugins" -> send(ex, 200, plugins());
                case "/api/players" -> send(ex, 200, players());
                case "/api/worlds" -> send(ex, 200, worlds());
                case "/api/logs" -> send(ex, 200, logs(q));
                case "/api/config" -> send(ex, 200, configFile(q.get("file")));
                case "/api/files" -> send(ex, 200, files(q.getOrDefault("path", "")));
                case "/api/storage" -> send(ex, 200, storage());
                case "/api/entities" -> send(ex, 200, topEntities());
                case "/api/backups" -> send(ex, 200, backups());
                default -> send(ex, 404, json(Map.of("error", "not found")));
            }
        } catch (Exception e) {
            send(ex, 500, json(Map.of("error", String.valueOf(e.getMessage()))));
        } finally {
            ex.close();
        }
    }

    private String status() {
        Runtime rt = Runtime.getRuntime();
        long used = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024;
        double[] tps = readTps();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("server", Bukkit.getName() + " " + Bukkit.getVersion());
        m.put("bukkit", Bukkit.getBukkitVersion());
        m.put("mode", mode);
        m.put("online", Bukkit.getOnlinePlayers().size());
        m.put("max_players", Bukkit.getMaxPlayers());
        m.put("tps", new double[]{round(tps[0]), round(tps[1]), round(tps[2])});
        m.put("memory_used_mb", used);
        m.put("memory_max_mb", rt.maxMemory() / 1024 / 1024);
        m.put("uptime_ms", System.currentTimeMillis() - startedAt);
        return json(m);
    }

    private final long startedAt = System.currentTimeMillis();

    private String plugins() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.getName());
            m.put("version", p.getDescription().getVersion());
            m.put("enabled", p.isEnabled());
            m.put("authors", p.getDescription().getAuthors());
            m.put("commands", p.getDescription().getCommands() == null
                    ? List.of() : p.getDescription().getCommands().keySet());
            list.add(m);
        }
        list.sort(Comparator.comparing(o -> String.valueOf(o.get("name"))));
        return json(Map.of("count", list.size(), "plugins", list));
    }

    private String players() {
        List<Map<String, Object>> list = new ArrayList<>();
        Bukkit.getOnlinePlayers().forEach(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.getName());
            m.put("uuid", p.getUniqueId().toString());
            m.put("world", p.getWorld().getName());
            m.put("x", p.getLocation().getBlockX());
            m.put("y", p.getLocation().getBlockY());
            m.put("z", p.getLocation().getBlockZ());
            list.add(m);
        });
        return json(Map.of("online", list.size(), "players", list));
    }

    private String worlds() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", w.getName());
            m.put("environment", w.getEnvironment().name());
            m.put("players", w.getPlayers().size());
            m.put("entities", w.getEntities().size());
            m.put("chunks", w.getLoadedChunks().length);
            list.add(m);
        }
        return json(Map.of("worlds", list));
    }

    private String logs(Map<String, String> q) {
        int lines = Math.min(500, Math.max(1, parseInt(q.getOrDefault("lines", "80"), 80)));
        File f = new File(getDataFolder(), "../logs/latest.log");
        if (!f.isFile()) {
            return json(Map.of("error", "latest.log not found"));
        }
        try {
            List<String> all = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - lines);
            return json(Map.of("file", f.getName(), "lines", all.subList(from, all.size())));
        } catch (IOException e) {
            return json(Map.of("error", e.getMessage()));
        }
    }

    private String configFile(String rel) {
        if (rel == null || rel.isBlank()) {
            return json(Map.of("error", "missing file"));
        }
        File base = getServer().getWorldContainer();
        File f = safeResolve(base, rel);
        if (f == null || !f.isFile()) {
            return json(Map.of("error", "not found"));
        }
        if (!hasReadableExt(f.getName())) {
            return json(Map.of("error", "extension not allowed"));
        }
        try {
            String text = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("file", rel);
            m.put("size", f.length());
            m.put("content", redact(text));
            return json(m);
        } catch (IOException e) {
            return json(Map.of("error", e.getMessage()));
        }
    }

    private String files(String rel) {
        File base = getServer().getWorldContainer();
        File dir = rel.isBlank() ? base : safeResolve(base, rel);
        if (dir == null || !dir.isDirectory()) {
            return json(Map.of("error", "not a directory"));
        }
        File[] children = dir.listFiles();
        List<Map<String, Object>> list = new ArrayList<>();
        if (children != null) {
            for (File c : children) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", c.getName());
                m.put("dir", c.isDirectory());
                m.put("size", c.length());
                list.add(m);
            }
        }
        list.sort(Comparator.comparing(o -> String.valueOf(o.get("name"))));
        return json(Map.of("path", rel, "entries", list));
    }

    // ------------------------------------------------------------------ 建筑服相关

    /** 各世界目录占用（MB）。 */
    private String storage() {
        File base = getServer().getWorldContainer();
        List<Map<String, Object>> list = new ArrayList<>();
        File[] children = base.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!c.isDirectory()) continue;
                long bytes = folderSize(c.toPath());
                if (bytes <= 0) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", c.getName());
                m.put("mb", Math.round(bytes / 1024.0 / 1024.0 * 10) / 10.0);
                list.add(m);
            }
        }
        list.sort(Comparator.comparingDouble(o -> -((Number) o.get("mb")).doubleValue()));
        return json(Map.of("worlds", list));
    }

    private static long folderSize(Path dir) {
        try (var stream = Files.walk(dir, 3)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    /** 实体最多的已加载区块，用于找卡服建筑。 */
    private String topEntities() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            for (var chunk : w.getLoadedChunks()) {
                int n = chunk.getEntities().length;
                if (n < 20) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("world", w.getName());
                m.put("x", chunk.getX() << 4);
                m.put("z", chunk.getZ() << 4);
                m.put("entities", n);
                list.add(m);
            }
        }
        list.sort(Comparator.comparingInt(o -> -((Number) o.get("entities")).intValue()));
        List<Map<String, Object>> top = list.size() > 10 ? list.subList(0, 10) : list;
        return json(Map.of("top", top));
    }

    /** 备份目录列表。 */
    private String backups() {
        File dir = new File(getServer().getWorldContainer(), getConfig().getString("backups-dir", "backups"));
        List<Map<String, Object>> list = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", f.getName());
                m.put("mb", Math.round(f.length() / 1024.0 / 1024.0 * 10) / 10.0);
                m.put("modified", f.lastModified());
                list.add(m);
            }
        }
        list.sort(Comparator.comparingLong(o -> -((Number) o.get("modified")).longValue()));
        return json(Map.of("dir", dir.getName(), "backups", list));
    }

// ------------------------------------------------------------------ 写操作

    private static String readBody(HttpExchange ex) throws IOException {
        try (var in = ex.getRequestBody()) {
            byte[] data = in.readNBytes(512 * 1024);
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    /** 写入文件：仅 admin 且 allow-write=true；写前备份。 */
    private String writeConfig(String rel, String content) {
        if (!mode.equals("admin") || !getConfig().getBoolean("allow-write", false)) {
            return json(Map.of("error", "write disabled (requires mode=admin and allow-write=true)"));
        }
        if (rel == null || rel.isBlank()) {
            return json(Map.of("error", "missing file"));
        }
        File base = getServer().getWorldContainer();
        File f = safeResolve(base, rel);
        if (f == null) {
            return json(Map.of("error", "path escape blocked"));
        }
        if (!hasReadableExt(f.getName())) {
            return json(Map.of("error", "extension not allowed"));
        }
        try {
            if (f.exists()) {
                File backup = new File(f.getParentFile(), f.getName() + ".bak." + System.currentTimeMillis());
                Files.copy(f.toPath(), backup.toPath());
            }
            Files.writeString(f.toPath(), content, StandardCharsets.UTF_8);
            audit("WRITE " + rel + " (" + content.length() + " bytes)");
            return json(Map.of("ok", true, "file", rel, "bytes", content.length()));
        } catch (IOException e) {
            return json(Map.of("error", e.getMessage()));
        }
    }

    /** 执行控制台命令：仅 admin。 */
    private String runCommand(String cmd) {
        if (!mode.equals("admin")) {
            return json(Map.of("error", "command requires mode=admin"));
        }
        if (cmd == null || cmd.isBlank()) {
            return json(Map.of("error", "missing cmd"));
        }
        Bukkit.getScheduler().runTask(this, () ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
        audit("CMD " + cmd);
        return json(Map.of("ok", true, "cmd", cmd));
    }

    private void audit(String line) {
        try {
            Path p = new File(getDataFolder(), "audit.log").toPath();
            Files.createDirectories(p.getParent());
            Files.writeString(p, System.currentTimeMillis() + " " + line + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ 工具

    private File safeResolve(File base, String rel) {
        try {
            Path basePath = base.getCanonicalFile().toPath();
            Path target = new File(base, rel).getCanonicalFile().toPath();
            if (!target.startsWith(basePath)) {
                return null;
            }
            return target.toFile();
        } catch (IOException e) {
            return null;
        }
    }

    private boolean hasReadableExt(String name) {
        int i = name.lastIndexOf('.');
        if (i < 0) return false;
        String ext = name.substring(i + 1).toLowerCase(Locale.ROOT);
        return readableExt.contains(ext);
    }

    private String redact(String text) {
        for (String key : redactKeys) {
            text = text.replaceAll("(?im)^(\\s*" + key + "\\s*[:=]\\s*).*$", "$1***");
        }
        return text;
    }

    /** 通过反射读取 TPS，避免依赖不同服务端 API。 */
    private static double[] readTps() {
        try {
            Object server = Bukkit.getServer();
            java.lang.reflect.Method m = server.getClass().getMethod("getTPS");
            Object v = m.invoke(server);
            if (v instanceof double[] arr && arr.length >= 3) {
                return new double[]{arr[0], arr[1], arr[2]};
            }
        } catch (Exception ignored) {
        }
        return new double[]{-1, -1, -1};
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) {
                map.put(kv.substring(0, i),
                        java.net.URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static String json(Object o) {
        return MiniJson.write(o);
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static String generateToken() {
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ------------------------------------------------------------------ 命令

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            sender.sendMessage("QYManager: mode=" + mode + ", token=" + token.substring(0, 6) + "...");
            return true;
        }
        if (args[0].equalsIgnoreCase("reload")) {
            if (mode.equals("readonly")) {
                sender.sendMessage("readonly 模式不允许重载");
                return true;
            }
            reloadConfig();
            sender.sendMessage("配置已重载（服务器重启后完整生效）");
            return true;
        }
        return false;
    }
}
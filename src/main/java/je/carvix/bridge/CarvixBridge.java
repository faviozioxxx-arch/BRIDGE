package je.carvix.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CarvixBridge extends JavaPlugin {
    private static final long MB = 1024L * 1024L;
    private static final double GB = 1024.0 * 1024.0 * 1024.0;
    private static final int MAX_RESPONSE_CHARS = 1_000_000;
    private static final int MAX_PAYLOAD_CHARS = 250_000;

    private final AtomicBoolean requestInFlight = new AtomicBoolean(false);
    private final Set<String> processedTaskIds = new LinkedHashSet<>();
    private HttpClient httpClient;
    private BukkitTask pollTask;
    private long startedAtNanos;
    private Path managedRoot;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        startedAtNanos = System.nanoTime();

        try {
            managedRoot = getDataFolder().toPath().resolve("managed").toAbsolutePath().normalize();
            Files.createDirectories(managedRoot);
        } catch (IOException ex) {
            getLogger().severe("Cannot create managed directory: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        String endpoint = getConfig().getString("api-url", "").trim();
        String token = getConfig().getString("bridge-token", "").trim();
        if (!isValidHttpsEndpoint(endpoint) || token.isBlank() || token.equals("CHANGE_ME_TO_A_LONG_RANDOM_SECRET")) {
            getLogger().severe("Set a valid HTTPS api-url and a private bridge-token in config.yml.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        int interval = Math.max(5, getConfig().getInt("check-interval-seconds", 5));
        // The timer, HTTP request and file writes all run asynchronously.
        pollTask = Bukkit.getScheduler().runTaskTimerAsynchronously(
                this, this::beginPoll, 20L, interval * 20L);

        getLogger().info("CarvixBridge enabled. Poll interval: " + interval + " seconds.");
    }

    @Override
    public void onDisable() {
        if (pollTask != null) {
            pollTask.cancel();
        }
    }

    private void beginPoll() {
        if (!requestInFlight.compareAndSet(false, true)) {
            return;
        }

        // Bukkit state is sampled on the server thread; networking starts only after that.
        Bukkit.getScheduler().runTask(this, () -> {
            JsonObject metrics = collectMetrics();
            CompletableFuture.runAsync(() -> sendMetricsAndProcessTasks(metrics))
                    .whenComplete((unused, error) -> {
                        if (error != null) {
                            getLogger().warning("Bridge request failed: " + safeMessage(error));
                        }
                        requestInFlight.set(false);
                    });
        });
    }

    private JsonObject collectMetrics() {
        Runtime runtime = Runtime.getRuntime();
        File disk = new File(".");
        long used = runtime.totalMemory() - runtime.freeMemory();
        double[] tps = Bukkit.getTPS();
        double tps1m = tps.length == 0 ? 0.0 : Math.round(tps[0] * 10.0) / 10.0;

        JsonObject json = new JsonObject();
        json.addProperty("ram_used_mb", used / MB);
        json.addProperty("ram_max_mb", runtime.maxMemory() / MB);
        json.addProperty("disk_free_gb", round1(disk.getFreeSpace() / GB));
        json.addProperty("disk_total_gb", round1(disk.getTotalSpace() / GB));
        json.addProperty("uptime_seconds", (System.nanoTime() - startedAtNanos) / 1_000_000_000L);
        json.addProperty("online_players", Bukkit.getOnlinePlayers().size());
        json.addProperty("max_players", Bukkit.getMaxPlayers());
        json.addProperty("tps", tps1m);
        return json;
    }

    private void sendMetricsAndProcessTasks(JsonObject metrics) {
        try {
            String endpoint = getConfig().getString("api-url", "").trim();
            String token = getConfig().getString("bridge-token", "").trim();
            String separator = endpoint.contains("?") ? "&" : "?";
            URI uri = URI.create(endpoint + separator + "token=" +
                    URLEncoder.encode(token, StandardCharsets.UTF_8));

            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "CarvixBridge/1.0")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(metrics.toString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                getLogger().warning("Website returned HTTP " + response.statusCode());
                return;
            }
            String body = response.body();
            if (body == null || body.length() > MAX_RESPONSE_CHARS) {
                getLogger().warning("Website response is empty or too large; ignored.");
                return;
            }

            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (!"ok".equalsIgnoreCase(root.has("status") ? root.get("status").getAsString() : "")) {
                return;
            }
            JsonArray tasks = root.has("tasks") && root.get("tasks").isJsonArray()
                    ? root.getAsJsonArray("tasks") : new JsonArray();

            for (JsonElement element : tasks) {
                if (!element.isJsonObject()) continue;
                processTask(element.getAsJsonObject());
            }
        } catch (Exception ex) {
            getLogger().warning("Bridge communication error: " + safeMessage(ex));
        }
    }

    private void processTask(JsonObject task) {
        String id = stringValue(task, "id");
        String type = stringValue(task, "task_type");
        String payload = stringValue(task, "payload");
        String target = stringValue(task, "target_path");

        if (id.isBlank() || payload.length() > MAX_PAYLOAD_CHARS || wasProcessed(id)) {
            return;
        }

        switch (type) {
            case "command" -> processSafeCommand(id, payload);
            case "config" -> writeManagedFile(id, target, payload);
            case "plugin_source" -> getLogger().warning(
                    "Rejected plugin_source task " + id + ": remote plugin deployment is disabled.");
            default -> getLogger().warning("Rejected unknown task type for task " + id);
        }
    }

    private void processSafeCommand(String id, String payload) {
        String command = payload.trim();
        if (command.isEmpty() || command.length() > 300 ||
                command.contains("\n") || command.contains("\r") || command.startsWith("/")) {
            return;
        }

        String rootCommand = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        // Deliberately small allowlist. No op, permissions, plugins, file, or shell commands.
        if (!Set.of("say", "list", "tps").contains(rootCommand)) {
            getLogger().warning("Rejected non-allowlisted command task " + id);
            return;
        }

        markProcessed(id);
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
            } catch (Exception ex) {
                getLogger().warning("Could not execute safe command task " + id + ": " + safeMessage(ex));
            }
        });
    }

    private void writeManagedFile(String id, String relativePath, String payload) {
        try {
            Path target = resolveSafeManagedPath(relativePath);
            Files.createDirectories(target.getParent());
            // Re-check after directory creation to reject symlink traversal.
            Path checked = resolveSafeManagedPath(relativePath);
            Files.writeString(checked, payload, StandardCharsets.UTF_8);
            markProcessed(id);
        } catch (Exception ex) {
            getLogger().warning("Rejected config task " + id + ": " + safeMessage(ex));
        }
    }

    private Path resolveSafeManagedPath(String relativePath) throws IOException {
        if (relativePath == null || relativePath.isBlank() || relativePath.length() > 240 ||
                relativePath.contains("..") || relativePath.contains("\\") ||
                relativePath.startsWith("/") || relativePath.matches("^[A-Za-z]:.*")) {
            throw new IOException("invalid relative path");
        }

        Path relative = Path.of(relativePath);
        if (relative.isAbsolute()) throw new IOException("absolute path is not allowed");

        Path resolved = managedRoot.resolve(relative).normalize();
        if (!resolved.startsWith(managedRoot) || resolved.equals(managedRoot)) {
            throw new IOException("path escapes managed directory");
        }

        Path current = managedRoot;
        Path rel = managedRoot.relativize(resolved);
        for (Path part : rel) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) &&
                    Files.isSymbolicLink(current)) {
                throw new IOException("symbolic links are not allowed");
            }
        }
        return resolved;
    }

    private synchronized boolean wasProcessed(String id) {
        return processedTaskIds.contains(id);
    }

    private synchronized void markProcessed(String id) {
        processedTaskIds.add(id);
        while (processedTaskIds.size() > 2000) {
            String oldest = processedTaskIds.iterator().next();
            processedTaskIds.remove(oldest);
        }
    }

    private static String stringValue(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString() : "";
    }

    private static boolean isValidHttpsEndpoint(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) &&
                    uri.getHost() != null && uri.getUserInfo() == null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static String safeMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null) cause = cause.getCause();
        String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }
}

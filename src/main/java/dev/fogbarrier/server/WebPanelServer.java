package dev.fogbarrier.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.fogbarrier.FogBarrierMod;
import dev.fogbarrier.barrier.Barrier;
import dev.fogbarrier.barrier.BarrierManager;
import dev.fogbarrier.barrier.BarrierPoint;
import dev.fogbarrier.barrier.PolygonUtil;
import dev.fogbarrier.network.BarrierSync;
import dev.fogbarrier.server.web.TileService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP admin panel: serves the map page and the JSON API, protected by a token session.
 */
public final class WebPanelServer {
    private static final Logger LOGGER = FogBarrierMod.LOGGER;
    private static final String COOKIE_NAME = "fb_session";
    private static final int MAX_BODY = 64 * 1024;
    private static final long LOGIN_WINDOW_MS = 5 * 60 * 1000L;
    private static final int MAX_LOGIN_FAILURES = 10;

    private final MinecraftServer server;
    private final FogBarrierConfig config;
    private final BarrierManager manager;
    private final TileService tileService = new TileService();
    private final SessionManager sessions = new SessionManager();
    private final Map<String, Deque<Long>> loginFailures = new ConcurrentHashMap<>();
    private final Map<String, String> mimeTypes = new HashMap<>();
    private final String tileVersion = Long.toHexString(new SecureRandom().nextLong() & Long.MAX_VALUE);

    private HttpServer http;
    private ExecutorService executor;

    public WebPanelServer(MinecraftServer server, FogBarrierConfig config, BarrierManager manager) {
        this.server = server;
        this.config = config;
        this.manager = manager;
        mimeTypes.put("html", "text/html; charset=utf-8");
        mimeTypes.put("js", "application/javascript; charset=utf-8");
        mimeTypes.put("css", "text/css; charset=utf-8");
        mimeTypes.put("json", "application/json; charset=utf-8");
        mimeTypes.put("png", "image/png");
        mimeTypes.put("svg", "image/svg+xml");
        mimeTypes.put("ico", "image/x-icon");
    }

    public void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress(config.bindAddress, config.webPort), 0);
        executor = Executors.newFixedThreadPool(3, r -> {
            final Thread thread = new Thread(r, "fogbarrier-web");
            thread.setDaemon(true);
            return thread;
        });
        http.setExecutor(executor);
        http.createContext("/api/", this::handleApi);
        http.createContext("/", this::handleStatic);
        http.start();
    }

    public void stop() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        tileService.clear();
    }

    // ------------------------------------------------------------------ static files

    private void handleStatic(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()) && !"HEAD".equals(exchange.getRequestMethod())) {
            sendError(exchange, 405, "Метод не поддерживается");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/")) {
            path = "/index.html";
        }
        if (path.equals("/favicon.ico")) {
            sendBytes(exchange, 204, "image/x-icon", new byte[0], "public, max-age=86400");
            return;
        }
        final String name = path.substring(1);
        if (name.isEmpty() || name.contains("..") || !name.matches("[A-Za-z0-9_\\-./]+")) {
            sendError(exchange, 404, "Не найдено");
            return;
        }
        final byte[] data;
        try (InputStream in = WebPanelServer.class.getResourceAsStream("/assets/fogbarrier/web/" + name)) {
            if (in == null) {
                sendError(exchange, 404, "Не найдено");
                return;
            }
            data = in.readAllBytes();
        }
        final int dot = name.lastIndexOf('.');
        final String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase() : "";
        final String type = mimeTypes.getOrDefault(ext, "application/octet-stream");
        sendBytes(exchange, 200, type, data, "no-cache");
    }

    // ------------------------------------------------------------------ API routing

    private void handleApi(HttpExchange exchange) {
        final String rawPath = exchange.getRequestURI().getRawPath();
        try {
            if (rawPath.equals("/api/login")) {
                handleLogin(exchange);
            } else if (rawPath.equals("/api/logout")) {
                handleLogout(exchange);
            } else if (rawPath.equals("/api/state")) {
                handleState(exchange);
            } else if (rawPath.equals("/api/barrier")) {
                handleBarrier(exchange);
            } else if (rawPath.equals("/api/clear")) {
                handleClear(exchange);
            } else if (rawPath.startsWith("/api/map/tile/")) {
                handleTile(exchange, rawPath);
            } else {
                sendError(exchange, 404, "Не найдено");
            }
        } catch (IOException e) {
            // Usually the browser cancelled an in-flight request (e.g. tile while switching dimensions)
            // or the socket closed while writing the response. Nothing useful can be sent anymore.
            LOGGER.debug("Fog Barrier web panel client I/O error on {} {}: {}", exchange.getRequestMethod(), rawPath, e.getMessage());
        } catch (Exception e) {
            LOGGER.error("Fog Barrier web panel error on {} {}", exchange.getRequestMethod(), rawPath, e);
            try {
                sendError(exchange, 500, "Внутренняя ошибка сервера");
            } catch (IOException ignored) {
            }
        } finally {
            exchange.close();
        }
    }

    // ------------------------------------------------------------------ auth

    private void handleLogin(HttpExchange exchange) throws IOException {
        if (!requirePost(exchange)) {
            return;
        }
        final String ip = remoteIp(exchange);
        if (tooManyFailures(ip)) {
            sendError(exchange, 429, "Слишком много попыток входа. Подождите несколько минут.");
            return;
        }
        final JsonObject body = readJson(exchange);
        if (body == null) {
            return;
        }
        final String token = body.has("token") && body.get("token").isJsonPrimitive()
                ? body.get("token").getAsString() : "";
        if (!constantTimeEquals(token, config.adminToken)) {
            recordFailure(ip);
            sendError(exchange, 401, "Неверный токен");
            return;
        }
        clearFailures(ip);
        final String sid = sessions.create(config.sessionHours);
        final Headers headers = exchange.getResponseHeaders();
        headers.add("Set-Cookie", COOKIE_NAME + "=" + sid + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + (config.sessionHours * 3600L));
        final JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        sendJson(exchange, 200, result);
    }

    private void handleLogout(HttpExchange exchange) throws IOException {
        if (!requirePost(exchange)) {
            return;
        }
        sessions.invalidate(sessionId(exchange));
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        final JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        sendJson(exchange, 200, result);
    }

    private boolean requireAuth(HttpExchange exchange) throws IOException {
        if (!sessions.isValid(sessionId(exchange))) {
            sendError(exchange, 401, "Требуется вход");
            return false;
        }
        return true;
    }

    private String sessionId(HttpExchange exchange) {
        final List<String> headers = exchange.getRequestHeaders().get("Cookie");
        if (headers == null) {
            return null;
        }
        for (final String header : headers) {
            for (final String part : header.split(";")) {
                final String trimmed = part.trim();
                final int eq = trimmed.indexOf('=');
                if (eq > 0 && trimmed.substring(0, eq).equals(COOKIE_NAME)) {
                    return trimmed.substring(eq + 1);
                }
            }
        }
        return null;
    }

    private static boolean constantTimeEquals(String a, String b) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] ha = digest.digest(a.getBytes(StandardCharsets.UTF_8));
            final byte[] hb = digest.digest(b.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(ha, hb);
        } catch (NoSuchAlgorithmException e) {
            return false;
        }
    }

    private String remoteIp(HttpExchange exchange) {
        try {
            return exchange.getRemoteAddress().getAddress().getHostAddress();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private boolean tooManyFailures(String ip) {
        final long now = System.currentTimeMillis();
        final Deque<Long> deque = loginFailures.get(ip);
        if (deque == null) {
            return false;
        }
        synchronized (deque) {
            while (!deque.isEmpty() && now - deque.peekFirst() > LOGIN_WINDOW_MS) {
                deque.pollFirst();
            }
            return deque.size() >= MAX_LOGIN_FAILURES;
        }
    }

    private void recordFailure(String ip) {
        final Deque<Long> deque = loginFailures.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast(System.currentTimeMillis());
        }
    }

    private void clearFailures(String ip) {
        loginFailures.remove(ip);
    }

    // ------------------------------------------------------------------ state

    private void handleState(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendError(exchange, 405, "Метод не поддерживается");
            return;
        }
        if (!requireAuth(exchange)) {
            return;
        }
        final JsonObject root = new JsonObject();
        root.addProperty("authenticated", true);
        root.addProperty("seed", server.overworld().getSeed());
        root.addProperty("tileVersion", tileVersion);
        final JsonArray dimensions = new JsonArray();
        for (final ServerLevel level : orderedLevels()) {
            final ResourceLocation id = level.dimension().location();
            final JsonObject dim = new JsonObject();
            dim.addProperty("id", id.toString());
            dim.addProperty("name", displayName(id));
            dim.addProperty("seed", level.getSeed());
            final BlockPos spawn = spawnPos(level);
            dim.addProperty("spawnX", spawn.getX());
            dim.addProperty("spawnZ", spawn.getZ());
            dim.add("barrier", barrierToJson(manager.get(id)));
            dimensions.add(dim);
        }
        root.add("dimensions", dimensions);
        sendJson(exchange, 200, root);
    }

    private List<ServerLevel> orderedLevels() {
        final List<ServerLevel> result = new ArrayList<>();
        for (final ResourceKey<Level> key : List.of(Level.OVERWORLD, Level.NETHER, Level.END)) {
            final ServerLevel level = server.getLevel(key);
            if (level != null) {
                result.add(level);
            }
        }
        final List<ServerLevel> others = new ArrayList<>();
        for (final ServerLevel level : server.getAllLevels()) {
            if (!result.contains(level)) {
                others.add(level);
            }
        }
        others.sort(Comparator.comparing(l -> l.dimension().location().toString()));
        result.addAll(others);
        return result;
    }

    private BlockPos spawnPos(ServerLevel level) {
        if (level.dimension() == Level.OVERWORLD) {
            return level.getSharedSpawnPos();
        }
        return BlockPos.ZERO;
    }

    private String displayName(ResourceLocation id) {
        if (id.equals(Level.OVERWORLD.location())) return "Обычный мир";
        if (id.equals(Level.NETHER.location())) return "Нижний мир";
        if (id.equals(Level.END.location())) return "Край";
        return id.toString();
    }

    private static JsonObject barrierToJson(Barrier barrier) {
        final JsonObject obj = new JsonObject();
        obj.addProperty("enabled", barrier.enabled());
        final JsonArray points = new JsonArray();
        for (final BarrierPoint point : barrier.points()) {
            final JsonArray pair = new JsonArray();
            pair.add(point.x());
            pair.add(point.z());
            points.add(pair);
        }
        obj.add("points", points);
        return obj;
    }

    // ------------------------------------------------------------------ barrier editing

    private void handleBarrier(HttpExchange exchange) throws IOException {
        if (!requirePost(exchange)) {
            return;
        }
        if (!requireAuth(exchange)) {
            return;
        }
        final JsonObject body = readJson(exchange);
        if (body == null) {
            return;
        }
        final ResourceLocation dimensionId = parseDimension(body);
        if (dimensionId == null) {
            sendError(exchange, 400, "Неизвестное измерение");
            return;
        }
        if (server.getLevel(ResourceKey.create(Registries.DIMENSION, dimensionId)) == null) {
            sendError(exchange, 400, "Это измерение сейчас не загружено на сервере");
            return;
        }

        final boolean enabled = body.has("enabled") && body.get("enabled").isJsonPrimitive() && body.get("enabled").getAsBoolean();
        final List<BarrierPoint> points = new ArrayList<>();
        if (body.has("points")) {
            if (!body.get("points").isJsonArray()) {
                sendError(exchange, 400, "Поле points должно быть массивом");
                return;
            }
            final JsonArray array = body.getAsJsonArray("points");
            if (array.size() > Barrier.MAX_POINTS + 1) {
                sendError(exchange, 400, "Слишком много точек: максимум " + Barrier.MAX_POINTS);
                return;
            }
            for (final JsonElement element : array) {
                if (!element.isJsonArray() || element.getAsJsonArray().size() != 2) {
                    sendError(exchange, 400, "Каждая точка должна быть парой [x, z]");
                    return;
                }
                final JsonElement xe = element.getAsJsonArray().get(0);
                final JsonElement ze = element.getAsJsonArray().get(1);
                if (!xe.isJsonPrimitive() || !ze.isJsonPrimitive()
                        || !xe.getAsJsonPrimitive().isNumber() || !ze.getAsJsonPrimitive().isNumber()) {
                    sendError(exchange, 400, "Координаты точки должны быть числами");
                    return;
                }
                try {
                    points.add(new BarrierPoint(xe.getAsDouble(), ze.getAsDouble()));
                } catch (NumberFormatException e) {
                    sendError(exchange, 400, "Некорректные координаты точки");
                    return;
                }
            }
        }

        final String error = PolygonUtil.validate(points, enabled);
        if (error != null) {
            sendError(exchange, 400, error);
            return;
        }

        final Barrier barrier = new Barrier(enabled, points);
        manager.set(dimensionId, barrier);
        broadcastLater();

        final JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("barrier", barrierToJson(barrier));
        sendJson(exchange, 200, result);
    }

    private void handleClear(HttpExchange exchange) throws IOException {
        if (!requirePost(exchange)) {
            return;
        }
        if (!requireAuth(exchange)) {
            return;
        }
        final JsonObject body = readJson(exchange);
        if (body == null) {
            return;
        }
        final ResourceLocation dimensionId = parseDimension(body);
        if (dimensionId == null) {
            sendError(exchange, 400, "Неизвестное измерение");
            return;
        }
        manager.clear(dimensionId);
        broadcastLater();

        final JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("barrier", barrierToJson(Barrier.EMPTY));
        sendJson(exchange, 200, result);
    }

    private static ResourceLocation parseDimension(JsonObject body) {
        if (!body.has("dimension") || !body.get("dimension").isJsonPrimitive()) {
            return null;
        }
        return ResourceLocation.tryParse(body.get("dimension").getAsString());
    }

    private void broadcastLater() {
        server.execute(() -> {
            try {
                BarrierSync.broadcast(server);
            } catch (Exception e) {
                LOGGER.warn("Failed to broadcast barrier update", e);
            }
        });
    }

    // ------------------------------------------------------------------ map tiles

    private void handleTile(HttpExchange exchange, String rawPath) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendError(exchange, 405, "Метод не поддерживается");
            return;
        }
        if (!requireAuth(exchange)) {
            return;
        }
        final String rest = rawPath.substring("/api/map/tile/".length());
        final String[] parts = rest.split("/");
        if (parts.length != 4 || !parts[3].endsWith(".png")) {
            sendError(exchange, 400, "Неверный формат плитки");
            return;
        }
        final ResourceLocation dimensionId;
        final int blocksPerPixel;
        final int tileX;
        final int tileZ;
        try {
            dimensionId = ResourceLocation.tryParse(URLDecoder.decode(parts[0], StandardCharsets.UTF_8));
            blocksPerPixel = Integer.parseInt(parts[1]);
            tileX = Integer.parseInt(parts[2]);
            tileZ = Integer.parseInt(parts[3].substring(0, parts[3].length() - 4));
        } catch (Exception e) {
            sendError(exchange, 400, "Неверный формат плитки");
            return;
        }
        if (dimensionId == null) {
            sendError(exchange, 400, "Неизвестное измерение");
            return;
        }
        if (blocksPerPixel < 1 || blocksPerPixel > 128 || Integer.bitCount(blocksPerPixel) != 1
                || Math.abs(tileX) > 200_000 || Math.abs(tileZ) > 200_000) {
            sendError(exchange, 400, "Недопустимый масштаб или координаты плитки");
            return;
        }
        final ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimensionId));
        if (level == null) {
            sendError(exchange, 404, "Измерение не загружено");
            return;
        }
        final byte[] png;
        try {
            png = tileService.getTile(level, blocksPerPixel, tileX, tileZ);
        } catch (Exception e) {
            LOGGER.error("Failed to render map tile {} bpp={} tile={},{}", dimensionId, blocksPerPixel, tileX, tileZ, e);
            sendError(exchange, 500, "Не удалось построить плитку карты");
            return;
        }
        sendBytes(exchange, 200, "image/png", png, "private, max-age=3600");
    }

    // ------------------------------------------------------------------ helpers

    private static boolean requirePost(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendError(exchange, 405, "Метод не поддерживается");
            return false;
        }
        return true;
    }

    private static JsonObject readJson(HttpExchange exchange) throws IOException {
        final byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) {
            sendError(exchange, 413, "Слишком большой запрос");
            return null;
        }
        try {
            final JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) {
                sendError(exchange, 400, "Ожидался JSON-объект");
                return null;
            }
            return element.getAsJsonObject();
        } catch (Exception e) {
            sendError(exchange, 400, "Некорректный JSON");
            return null;
        }
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        final JsonObject obj = new JsonObject();
        obj.addProperty("ok", false);
        obj.addProperty("error", message);
        sendJson(exchange, status, obj);
    }

    private static void sendJson(HttpExchange exchange, int status, JsonObject obj) throws IOException {
        final byte[] bytes = obj.toString().getBytes(StandardCharsets.UTF_8);
        sendBytes(exchange, status, "application/json; charset=utf-8", bytes, "no-store");
    }

    private static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] bytes, String cacheControl) throws IOException {
        final Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", cacheControl);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        if ("HEAD".equals(exchange.getRequestMethod()) || bytes.length == 0 && status == 204) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private final class SessionManager {
        private final Map<String, Long> sessions = new ConcurrentHashMap<>();
        private final SecureRandom random = new SecureRandom();

        String create(int hours) {
            final byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            final String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            sessions.put(id, System.currentTimeMillis() + hours * 3600_000L);
            return id;
        }

        boolean isValid(String id) {
            if (id == null) {
                return false;
            }
            final Long expires = sessions.get(id);
            if (expires == null) {
                return false;
            }
            if (expires < System.currentTimeMillis()) {
                sessions.remove(id);
                return false;
            }
            return true;
        }

        void invalidate(String id) {
            if (id != null) {
                sessions.remove(id);
            }
        }
    }
}

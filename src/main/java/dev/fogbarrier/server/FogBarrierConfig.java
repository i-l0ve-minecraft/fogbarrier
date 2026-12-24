package dev.fogbarrier.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.fogbarrier.FogBarrierMod;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Server config stored in config/fogbarrier.json. Created on first server start.
 */
public final class FogBarrierConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final int DEFAULT_PORT = 4028;

    public boolean webEnabled = true;
    public int webPort = DEFAULT_PORT;
    public String bindAddress = "0.0.0.0";
    public String adminToken = "";
    public int sessionHours = 12;

    public static Path path() {
        return FMLPaths.CONFIGDIR.get().resolve("fogbarrier.json");
    }

    public static FogBarrierConfig loadOrCreate() {
        final Path path = path();
        final FogBarrierConfig config = new FogBarrierConfig();
        final boolean exists = Files.isRegularFile(path);

        if (exists) {
            // An existing config is never rewritten or overwritten.
            try {
                final JsonElement element = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
                if (element.isJsonObject()) {
                    final JsonObject obj = element.getAsJsonObject();
                    if (obj.has("webEnabled")) config.webEnabled = obj.get("webEnabled").getAsBoolean();
                    if (obj.has("webPort")) config.webPort = obj.get("webPort").getAsInt();
                    if (obj.has("bindAddress")) config.bindAddress = obj.get("bindAddress").getAsString();
                    if (obj.has("adminToken")) config.adminToken = obj.get("adminToken").getAsString();
                    if (obj.has("sessionHours")) config.sessionHours = obj.get("sessionHours").getAsInt();
                }
            } catch (Exception e) {
                FogBarrierMod.LOGGER.error("Failed to read {}; using in-memory defaults, the file is left untouched", path, e);
            }
        }

        // Sanitize values in memory only.
        if (config.webPort < 1 || config.webPort > 65535) config.webPort = DEFAULT_PORT;
        if (config.bindAddress == null || config.bindAddress.isBlank()) config.bindAddress = "0.0.0.0";
        if (config.sessionHours < 1) config.sessionHours = 1;
        if (config.sessionHours > 720) config.sessionHours = 720;

        final boolean tokenMissing = config.adminToken == null || config.adminToken.isBlank();
        if (tokenMissing) {
            config.adminToken = generateToken();
        }

        if (!exists) {
            config.write(path);
        }
        if (tokenMissing) {
            FogBarrierMod.LOGGER.info("============================================================");
            FogBarrierMod.LOGGER.info(" Fog Barrier: generated admin token for the web panel:");
            FogBarrierMod.LOGGER.info("   {}", config.adminToken);
            if (exists) {
                FogBarrierMod.LOGGER.info(" Existing config was left unchanged. Add this token as adminToken to {} to keep it across restarts.", path);
            } else {
                FogBarrierMod.LOGGER.info(" It is stored in {}", path);
            }
            FogBarrierMod.LOGGER.info("============================================================");
        }
        return config;
    }

    private static String generateToken() {
        final byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public void write(Path path) {
        try {
            final Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final JsonObject obj = new JsonObject();
            obj.addProperty("webEnabled", webEnabled);
            obj.addProperty("webPort", webPort);
            obj.addProperty("bindAddress", bindAddress);
            obj.addProperty("adminToken", adminToken);
            obj.addProperty("sessionHours", sessionHours);
            Files.writeString(path, GSON.toJson(obj), StandardCharsets.UTF_8);
        } catch (IOException e) {
            FogBarrierMod.LOGGER.error("Failed to write {}", path, e);
        }
    }

    /** Human-friendly URL hint for the server log. */
    public String urlHint() {
        final String host = (bindAddress.equals("0.0.0.0") || bindAddress.equals("::") || bindAddress.equals("0:0:0:0:0:0:0:0"))
                ? "<server-ip>" : bindAddress;
        return "http://" + host + ":" + webPort + "/";
    }
}

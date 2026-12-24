package dev.fogbarrier.barrier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.fogbarrier.FogBarrierMod;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists one barrier per dimension inside the world folder (fogbarrier/barriers.json).
 */
public final class BarrierManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path file;
    private final Map<ResourceLocation, Barrier> barriers = new ConcurrentHashMap<>();

    public BarrierManager(Path file) {
        this.file = file;
        load();
    }

    public Barrier get(ResourceLocation dimension) {
        return barriers.getOrDefault(dimension, Barrier.EMPTY);
    }

    public Map<ResourceLocation, Barrier> snapshot() {
        return Map.copyOf(barriers);
    }

    public synchronized void set(ResourceLocation dimension, Barrier barrier) {
        if (barrier == null || (barrier.points().isEmpty() && !barrier.enabled())) {
            barriers.remove(dimension);
        } else {
            barriers.put(dimension, barrier);
        }
        save();
    }

    public synchronized void clear(ResourceLocation dimension) {
        barriers.remove(dimension);
        save();
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            final JsonElement rootElement = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!rootElement.isJsonObject()) {
                return;
            }
            final JsonElement dimensionsElement = rootElement.getAsJsonObject().get("dimensions");
            if (dimensionsElement == null || !dimensionsElement.isJsonObject()) {
                return;
            }
            final JsonObject dimensions = dimensionsElement.getAsJsonObject();
            for (final Map.Entry<String, JsonElement> entry : dimensions.entrySet()) {
                final ResourceLocation id = ResourceLocation.tryParse(entry.getKey());
                if (id == null || !entry.getValue().isJsonObject()) {
                    continue;
                }
                final JsonObject obj = entry.getValue().getAsJsonObject();
                final boolean enabled = obj.has("enabled") && obj.get("enabled").getAsBoolean();
                final List<BarrierPoint> points = new ArrayList<>();
                if (obj.has("points") && obj.get("points").isJsonArray()) {
                    final JsonArray array = obj.getAsJsonArray("points");
                    for (final JsonElement pointElement : array) {
                        if (!pointElement.isJsonArray()) {
                            continue;
                        }
                        final JsonArray pair = pointElement.getAsJsonArray();
                        if (pair.size() >= 2) {
                            points.add(new BarrierPoint(pair.get(0).getAsDouble(), pair.get(1).getAsDouble()));
                        }
                        if (points.size() > Barrier.MAX_POINTS) {
                            break;
                        }
                    }
                }
                final Barrier barrier = new Barrier(enabled, points);
                if (!barrier.points().isEmpty() || barrier.enabled()) {
                    barriers.put(id, barrier);
                }
            }
        } catch (Exception e) {
            FogBarrierMod.LOGGER.error("Failed to read barrier file {}", file, e);
        }
    }

    private void save() {
        try {
            final JsonObject root = new JsonObject();
            root.addProperty("version", 1);
            final JsonObject dimensions = new JsonObject();
            for (final Map.Entry<ResourceLocation, Barrier> entry : barriers.entrySet()) {
                final Barrier barrier = entry.getValue();
                final JsonObject obj = new JsonObject();
                obj.addProperty("enabled", barrier.enabled());
                final JsonArray points = new JsonArray();
                for (final BarrierPoint p : barrier.points()) {
                    final JsonArray pair = new JsonArray();
                    pair.add(p.x());
                    pair.add(p.z());
                    points.add(pair);
                }
                obj.add("points", points);
                dimensions.add(entry.getKey().toString(), obj);
            }
            root.add("dimensions", dimensions);

            final Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(root), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            FogBarrierMod.LOGGER.error("Failed to save barrier file {}", file, e);
        }
    }
}

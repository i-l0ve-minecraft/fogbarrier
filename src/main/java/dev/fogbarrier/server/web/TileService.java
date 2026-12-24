package dev.fogbarrier.server.web;

import dev.fogbarrier.FogBarrierMod;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Renders PNG biome map tiles on demand directly from the server's real biome source and seed.
 * This does not generate or load chunks.
 */
public final class TileService {
    private static final int TILE_SIZE = 256;
    private static final int MAX_CACHE = 320;
    private static final int MAX_COORD = 30_000_000;
    private static final int SAMPLE_QUART_Y = QuartPos.fromBlock(64);
    private static final int EMPTY_COLOR = 0x1B212B;

    private final Map<ResourceLocation, SamplerInfo> samplers = new ConcurrentHashMap<>();
    private final Map<ResourceLocation, Integer> biomeColors = new ConcurrentHashMap<>();
    private final LinkedHashMap<TileKey, byte[]> cache = new LinkedHashMap<>(64, 0.75f, true);

    private record SamplerInfo(BiomeSource source, Climate.Sampler sampler) {
    }

    private record TileKey(ResourceLocation dimension, int blocksPerPixel, int tileX, int tileZ) {
    }

    public byte[] getTile(ServerLevel level, int blocksPerPixel, int tileX, int tileZ) throws Exception {
        final ResourceLocation dimension = level.dimension().location();
        final TileKey key = new TileKey(dimension, blocksPerPixel, tileX, tileZ);
        synchronized (cache) {
            final byte[] cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }

        final byte[] rendered = render(level, dimension, blocksPerPixel, tileX, tileZ);
        synchronized (cache) {
            cache.put(key, rendered);
            if (cache.size() > MAX_CACHE) {
                final Iterator<Map.Entry<TileKey, byte[]>> it = cache.entrySet().iterator();
                while (cache.size() > MAX_CACHE && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        return rendered;
    }

    private byte[] render(ServerLevel level, ResourceLocation dimension, int bpp, int tileX, int tileZ) throws Exception {
        final SamplerInfo info = samplers.computeIfAbsent(dimension, key -> createSampler(level));
        final BufferedImage image = new BufferedImage(TILE_SIZE, TILE_SIZE, BufferedImage.TYPE_INT_RGB);
        final long startX = (long) tileX * TILE_SIZE * bpp;
        final long startZ = (long) tileZ * TILE_SIZE * bpp;
        final int step = bpp >= 64 ? 8 : (bpp >= 8 ? 4 : (bpp >= 4 ? 2 : 1));
        final Map<Long, Integer> quartCache = new java.util.HashMap<>();

        for (int py = 0; py < TILE_SIZE; py += step) {
            final long blockZ = startZ + (long) py * bpp + (long) bpp * step / 2;
            final int qz = QuartPos.fromBlock((int) Math.max(-MAX_COORD, Math.min(MAX_COORD, blockZ)));
            for (int px = 0; px < TILE_SIZE; px += step) {
                final long blockX = startX + (long) px * bpp + (long) bpp * step / 2;
                int color = EMPTY_COLOR;
                if (blockX >= -MAX_COORD && blockX <= MAX_COORD && blockZ >= -MAX_COORD && blockZ <= MAX_COORD) {
                    final int qx = QuartPos.fromBlock((int) blockX);
                    final long key = ((long) qx << 32) ^ (qz & 0xffffffffL);
                    Integer cached = quartCache.get(key);
                    if (cached == null) {
                        final Holder<Biome> biome = info.source.getNoiseBiome(qx, SAMPLE_QUART_Y, qz, info.sampler);
                        cached = colorFor(biome);
                        if (quartCache.size() < 200_000) {
                            quartCache.put(key, cached);
                        }
                    }
                    color = cached;
                }
                for (int dy = 0; dy < step && py + dy < TILE_SIZE; dy++) {
                    for (int dx = 0; dx < step && px + dx < TILE_SIZE; dx++) {
                        image.setRGB(px + dx, py + dy, color);
                    }
                }
            }
        }

        final ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private SamplerInfo createSampler(ServerLevel level) {
        final ChunkGenerator generator = level.getChunkSource().getGenerator();
        final BiomeSource source = generator.getBiomeSource();
        if (generator instanceof NoiseBasedChunkGenerator noiseGenerator) {
            try {
                final NoiseGeneratorSettings settings = noiseGenerator.generatorSettings().value();
                // Build the same noise-wired random state the chunk generator uses, so the climate
                // sampler contains real noise instances (the plain settings router has null noises).
                final RandomState randomState = RandomState.create(
                        settings,
                        level.registryAccess().lookupOrThrow(Registries.NOISE),
                        level.getSeed()
                );
                return new SamplerInfo(source, randomState.sampler());
            } catch (Exception e) {
                FogBarrierMod.LOGGER.warn("Could not build climate sampler for {}, falling back to empty sampler", level.dimension().location(), e);
            }
        }
        return new SamplerInfo(source, Climate.empty());
    }

    private int colorFor(Holder<Biome> holder) {
        final Optional<ResourceKey<Biome>> key = holder.unwrapKey();
        if (key.isEmpty()) {
            return EMPTY_COLOR;
        }
        final ResourceLocation id = key.get().location();
        return biomeColors.computeIfAbsent(id, TileService::computeBiomeColor);
    }

    private static int computeBiomeColor(ResourceLocation id) {
        // Deterministic pleasant palette derived from the biome id.
        long hash = 1469598103934665603L;
        for (int i = 0; i < id.toString().length(); i++) {
            hash ^= id.toString().charAt(i);
            hash *= 1099511628211L;
        }
        final int bits = (int) (hash ^ (hash >>> 32));
        float hue = ((bits & 0xFFFF) / 65536.0f);
        float sat = 0.38f + (((bits >>> 16) & 0xFF) / 255.0f) * 0.28f;
        float bri = 0.64f + (((bits >>> 24) & 0xFF) / 255.0f) * 0.24f;

        final String path = id.getPath();
        if (id.getNamespace().equals("minecraft")) {
            if (path.contains("ocean") || path.contains("river")) {
                hue = 0.55f + ((bits & 0xFF) / 255.0f) * 0.08f;
                sat = 0.55f;
                bri = 0.55f + ((bits >>> 8) & 0x3F) / 63.0f * 0.25f;
            } else if (path.contains("beach") || path.contains("desert") || path.contains("badlands")) {
                hue = 0.09f + ((bits & 0xFF) / 255.0f) * 0.04f;
                sat = 0.55f;
                bri = 0.82f;
            } else if (path.contains("snow") || path.contains("frozen") || path.contains("ice") || path.contains("grove") || path.contains("peak")) {
                hue = 0.55f;
                sat = 0.12f;
                bri = 0.88f;
            } else if (path.contains("lush") || path.contains("jungle") || path.contains("forest") || path.contains("taiga") || path.contains("plains") || path.contains("meadow") || path.contains("garden")) {
                sat = 0.52f;
                bri = 0.68f;
            } else if (path.contains("nether") || path.contains("crimson") || path.contains("warped") || path.contains("basalt") || path.contains("soul")) {
                hue = 0.96f + ((bits & 0x3F) / 63.0f) * 0.08f;
                sat = 0.55f;
                bri = 0.62f;
            } else if (path.contains("end") || path.contains("void")) {
                hue = 0.78f + ((bits & 0x3F) / 63.0f) * 0.08f;
                sat = 0.30f;
                bri = 0.82f;
            }
        }
        return Color.HSBtoRGB(hue % 1.0f, Math.min(1.0f, Math.max(0.0f, sat)), Math.min(1.0f, Math.max(0.0f, bri))) & 0xFFFFFF;
    }
}

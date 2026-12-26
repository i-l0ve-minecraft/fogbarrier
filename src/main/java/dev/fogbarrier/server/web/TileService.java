package dev.fogbarrier.server.web;

import dev.fogbarrier.FogBarrierMod;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders PNG map tiles from the real, already generated world chunks stored in
 * the dimension's Anvil region files (including terrain produced by mods and
 * datapacks). It reads files only; it never loads or generates chunks through
 * the server, so opening the map cannot trigger world generation.
 *
 * <p>Chunks are decoded into a top-block colour and height per column. A
 * region (512x512 blocks) keeps a compact 64x64 overview pyramid for far zoom
 * levels; detailed grids (bpp 1, 2 and 4) are built on demand for regions in
 * view and kept in a bounded LRU cache.</p>
 */
public final class TileService {
    private static final int TILE_SIZE = 256;
    private static final int REGION_SIZE = 512;
    private static final int REGION_CHUNKS = 32;
    private static final int OVERVIEW_SIZE = 64;
    private static final int MAX_CACHE = 320;
    private static final int EMPTY_COLOR = 0xFF1B212B;
    private static final long MAX_DETAIL_BYTES = 48L * 1024 * 1024;
    private static final long REGION_RESCAN_MS = 5000L;
    private static final float HEIGHT_SHADE = 0.055f;
    private static final float MIN_SHADE = 0.60f;
    private static final float MAX_SHADE = 1.32f;
    private static final Pattern REGION_FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

    private final Map<ResourceLocation, DimensionMap> dimensions = new ConcurrentHashMap<>();
    private final Object cacheLock = new Object();
    private final LinkedHashMap<TileKey, byte[]> tileCache = new LinkedHashMap<>(64, 0.75f, true);
    private final LinkedHashMap<DetailKey, RegionDetail> detailCache = new LinkedHashMap<>(64, 0.75f, true);
    private final ExecutorService regionWorkers = Executors.newFixedThreadPool(3, r -> {
        final Thread thread = new Thread(r, "fogbarrier-map-worker");
        thread.setDaemon(true);
        return thread;
    });
    private long detailBytes;

    private record TileKey(ResourceLocation dimension, int blocksPerPixel, int tileX, int tileZ) {
    }

    private record DetailKey(ResourceLocation dimension, int regionX, int regionZ, int blocksPerPixel) {
    }

    private record RegionDetail(int size, int[] pixels) {
    }

    private record RenderedRegion(RegionData region, int[] grid, int gridSize) {
    }

    public void clear() {
        synchronized (this.cacheLock) {
            this.tileCache.clear();
            this.detailCache.clear();
            this.detailBytes = 0L;
        }
        this.dimensions.clear();
        this.regionWorkers.shutdownNow();
    }

    public byte[] getTile(ServerLevel level, int blocksPerPixel, int tileX, int tileZ) throws Exception {
        final ResourceLocation dimension = level.dimension().location();
        final TileKey key = new TileKey(dimension, blocksPerPixel, tileX, tileZ);
        synchronized (this.cacheLock) {
            final byte[] cached = this.tileCache.get(key);
            if (cached != null) {
                return cached;
            }
        }

        final byte[] rendered = this.render(level, dimension, blocksPerPixel, tileX, tileZ);
        synchronized (this.cacheLock) {
            this.tileCache.put(key, rendered);
            if (this.tileCache.size() > MAX_CACHE) {
                final Iterator<Map.Entry<TileKey, byte[]>> it = this.tileCache.entrySet().iterator();
                while (this.tileCache.size() > MAX_CACHE && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        return rendered;
    }

    private byte[] render(ServerLevel level, ResourceLocation dimensionId, int bpp, int tileX, int tileZ) throws Exception {
        final DimensionMap dimension = this.dimensions.computeIfAbsent(dimensionId, id -> new DimensionMap(level));
        dimension.scanIfNeeded();

        final int[] pixels = new int[TILE_SIZE * TILE_SIZE];
        Arrays.fill(pixels, EMPTY_COLOR);

        final long startX = (long) tileX * TILE_SIZE * bpp;
        final long startZ = (long) tileZ * TILE_SIZE * bpp;
        final long endX = startX + (long) TILE_SIZE * bpp - 1L;
        final long endZ = startZ + (long) TILE_SIZE * bpp - 1L;
        final int minRegionX = (int) Math.floorDiv(startX, REGION_SIZE);
        final int maxRegionX = (int) Math.floorDiv(endX, REGION_SIZE);
        final int minRegionZ = (int) Math.floorDiv(startZ, REGION_SIZE);
        final int maxRegionZ = (int) Math.floorDiv(endZ, REGION_SIZE);

        final List<RegionData> regions = new ArrayList<>();
        for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                final RegionData region = dimension.region(regionX, regionZ);
                if (region != null) {
                    regions.add(region);
                }
            }
        }
        if (regions.size() == 1) {
            blitRegion(pixels, buildRegionGrid(regions.get(0), bpp), startX, startZ, bpp);
        } else if (regions.size() > 1) {
            final List<Future<RenderedRegion>> futures = new ArrayList<>(regions.size());
            for (final RegionData region : regions) {
                try {
                    futures.add(this.regionWorkers.submit(() -> buildRegionGrid(region, bpp)));
                } catch (RejectedExecutionException e) {
                    futures.add(null);
                }
            }
            for (int i = 0; i < regions.size(); i++) {
                final Future<RenderedRegion> future = futures.get(i);
                if (future == null) {
                    blitRegion(pixels, buildRegionGrid(regions.get(i), bpp), startX, startZ, bpp);
                    continue;
                }
                try {
                    blitRegion(pixels, future.get(), startX, startZ, bpp);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException e) {
                    FogBarrierMod.LOGGER.debug("Could not render map region: {}", e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
                }
            }
        }

        final BufferedImage image = new BufferedImage(TILE_SIZE, TILE_SIZE, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, TILE_SIZE, TILE_SIZE, pixels, 0, TILE_SIZE);
        final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private RenderedRegion buildRegionGrid(RegionData region, int bpp) {
        if (bpp <= 4) {
            final RegionDetail detail = this.getDetail(region, bpp);
            return new RenderedRegion(region, detail.pixels(), detail.size());
        }
        final Overview overview = this.getOverview(region);
        final int[] grid = overview.gridFor(bpp);
        return grid == null ? null : new RenderedRegion(region, grid, REGION_SIZE / bpp);
    }

    private static void blitRegion(int[] pixels, RenderedRegion rendered, long startX, long startZ, int bpp) {
        if (rendered == null) {
            return;
        }
        blit(pixels, rendered.grid(), rendered.gridSize(), rendered.region().regionX, rendered.region().regionZ, startX, startZ, bpp);
    }

    private static void blit(int[] pixels, int[] grid, int gridSize, int regionX, int regionZ,
                             long startX, long startZ, int bpp) {
        final long relativeX = (long) regionX * REGION_SIZE - startX;
        final long relativeZ = (long) regionZ * REGION_SIZE - startZ;
        final int offsetX = (int) (relativeX / bpp);
        final int offsetZ = (int) (relativeZ / bpp);
        final int dx0 = Math.max(0, offsetX);
        final int dx1 = Math.min(TILE_SIZE, offsetX + gridSize);
        final int dz0 = Math.max(0, offsetZ);
        final int dz1 = Math.min(TILE_SIZE, offsetZ + gridSize);
        if (dx0 >= dx1 || dz0 >= dz1) {
            return;
        }
        final int length = dx1 - dx0;
        for (int dz = dz0; dz < dz1; dz++) {
            final int gridZ = dz - offsetZ;
            System.arraycopy(grid, gridZ * gridSize + (dx0 - offsetX), pixels, dz * TILE_SIZE + dx0, length);
        }
    }

    private RegionDetail getDetail(RegionData region, int bpp) {
        final DetailKey key = new DetailKey(region.dimension.id, region.regionX, region.regionZ, bpp);
        synchronized (this.cacheLock) {
            final RegionDetail cached = this.detailCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        synchronized (region) {
            synchronized (this.cacheLock) {
                final RegionDetail cached = this.detailCache.get(key);
                if (cached != null) {
                    return cached;
                }
            }
            final int[] grid = this.buildDetail(region, bpp);
            final RegionDetail detail = new RegionDetail(REGION_SIZE / bpp, grid);
            synchronized (this.cacheLock) {
                this.detailCache.put(key, detail);
                this.detailBytes += (long) grid.length * 4L;
                final Iterator<Map.Entry<DetailKey, RegionDetail>> it = this.detailCache.entrySet().iterator();
                while (this.detailBytes > MAX_DETAIL_BYTES && this.detailCache.size() > 1 && it.hasNext()) {
                    final Map.Entry<DetailKey, RegionDetail> eldest = it.next();
                    if (eldest.getKey().equals(key)) {
                        continue;
                    }
                    this.detailBytes -= (long) eldest.getValue().pixels().length * 4L;
                    it.remove();
                }
            }
            return detail;
        }
    }

    private Overview getOverview(RegionData region) {
        final Overview current = region.overview;
        if (current != null) {
            return current;
        }
        synchronized (region) {
            if (region.overview != null) {
                return region.overview;
            }
            final Overview built = buildOverview(region);
            region.overview = built;
            return built;
        }
    }

    /**
     * Builds a region detail grid at the requested blocks-per-pixel (1, 2 or 4).
     * Must be called while holding the region monitor.
     */
    private int[] buildDetail(RegionData region, int bpp) {
        final int[] colors = new int[REGION_SIZE * REGION_SIZE];
        final short[] heights = new short[REGION_SIZE * REGION_SIZE];
        final ChunkTopDecoder.DecodeContext context = region.dimension.decodeContext;
        try (RegionFileHandle handle = new RegionFileHandle(region.path)) {
            for (int slot = 0; slot < REGION_CHUNKS * REGION_CHUNKS; slot++) {
                if (!handle.hasChunk(slot)) {
                    continue;
                }
                final int localChunkX = slot & 31;
                final int localChunkZ = slot >>> 5;
                final int chunkX = region.regionX * REGION_CHUNKS + localChunkX;
                final int chunkZ = region.regionZ * REGION_CHUNKS + localChunkZ;
                final CompoundTag tag = handle.readChunk(slot, chunkX, chunkZ);
                if (tag == null) {
                    continue;
                }
                final ChunkTopDecoder.ChunkTop top;
                try {
                    top = ChunkTopDecoder.decode(tag, chunkX, chunkZ, context);
                } catch (Exception e) {
                    continue;
                }
                if (top == null) {
                    continue;
                }
                final int baseX = localChunkX * 16;
                final int baseZ = localChunkZ * 16;
                for (int z = 0; z < 16; z++) {
                    final int sourceRow = z * 16;
                    final int targetRow = (baseZ + z) * REGION_SIZE + baseX;
                    for (int x = 0; x < 16; x++) {
                        final int color = top.colors[sourceRow + x];
                        if (color != ChunkTopDecoder.NO_COLOR) {
                            colors[targetRow + x] = color;
                            heights[targetRow + x] = top.heights[sourceRow + x];
                        }
                    }
                }
            }
        } catch (IOException e) {
            FogBarrierMod.LOGGER.debug("Could not read region file {} for the map: {}", region.path, e.getMessage());
        }

        shadeGrid(colors, heights, REGION_SIZE, REGION_SIZE);
        for (int i = 0; i < colors.length; i++) {
            if (colors[i] == 0) {
                colors[i] = EMPTY_COLOR;
            }
        }
        if (region.overview == null) {
            region.overview = Overview.fromBlockGrid(colors);
        }
        return bpp == 1 ? colors : downsample(colors, REGION_SIZE, bpp);
    }

    /**
     * Builds the compact overview pyramid (64x64 at 8 blocks per pixel, down to
     * 4x4 at 128 blocks per pixel) for a region.
     */
    private static Overview buildOverview(RegionData region) {
        final int[] overview = new int[OVERVIEW_SIZE * OVERVIEW_SIZE];
        Arrays.fill(overview, EMPTY_COLOR);
        final ChunkTopDecoder.DecodeContext context = region.dimension.decodeContext;
        try (RegionFileHandle handle = new RegionFileHandle(region.path)) {
            for (int slot = 0; slot < REGION_CHUNKS * REGION_CHUNKS; slot++) {
                if (!handle.hasChunk(slot)) {
                    continue;
                }
                final int localChunkX = slot & 31;
                final int localChunkZ = slot >>> 5;
                final int chunkX = region.regionX * REGION_CHUNKS + localChunkX;
                final int chunkZ = region.regionZ * REGION_CHUNKS + localChunkZ;
                final CompoundTag tag = handle.readChunk(slot, chunkX, chunkZ);
                if (tag == null) {
                    continue;
                }
                final ChunkTopDecoder.ChunkTop top;
                try {
                    top = ChunkTopDecoder.decode(tag, chunkX, chunkZ, context);
                } catch (Exception e) {
                    continue;
                }
                if (top == null) {
                    continue;
                }
                shadeGrid(top.colors, top.heights, 16, 16);
                // Each chunk becomes 2x2 overview pixels, each averaging 8x8 columns.
                for (int oy = 0; oy < 2; oy++) {
                    for (int ox = 0; ox < 2; ox++) {
                        int red = 0;
                        int green = 0;
                        int blue = 0;
                        for (int z = 0; z < 8; z++) {
                            final int row = (oy * 8 + z) * 16 + ox * 8;
                            for (int x = 0; x < 8; x++) {
                                int color = top.colors[row + x];
                                if (color == 0) {
                                    color = EMPTY_COLOR;
                                }
                                red += (color >> 16) & 0xFF;
                                green += (color >> 8) & 0xFF;
                                blue += color & 0xFF;
                            }
                        }
                        overview[(localChunkZ * 2 + oy) * OVERVIEW_SIZE + localChunkX * 2 + ox] = packAverage(red, green, blue, 64);
                    }
                }
            }
        } catch (IOException e) {
            FogBarrierMod.LOGGER.debug("Could not read region file {} for the map: {}", region.path, e.getMessage());
        }
        return new Overview(overview);
    }

    private static void shadeGrid(int[] colors, short[] heights, int width, int height) {
        for (int z = 0; z < height; z++) {
            final int row = z * width;
            for (int x = 0; x < width; x++) {
                final int index = row + x;
                final int color = colors[index];
                if (color == 0) {
                    continue;
                }
                final int currentHeight = heights[index];
                int northHeight = currentHeight;
                int westHeight = currentHeight;
                if (z > 0) {
                    final int north = index - width;
                    if (colors[north] != 0) {
                        northHeight = heights[north];
                    }
                }
                if (x > 0) {
                    final int west = index - 1;
                    if (colors[west] != 0) {
                        westHeight = heights[west];
                    }
                }
                final int difference = (currentHeight - northHeight) + (currentHeight - westHeight);
                if (difference == 0) {
                    continue;
                }
                float factor = 1.0f + difference * HEIGHT_SHADE;
                if (factor < MIN_SHADE) {
                    factor = MIN_SHADE;
                } else if (factor > MAX_SHADE) {
                    factor = MAX_SHADE;
                }
                colors[index] = shadeColor(color, factor);
            }
        }
    }

    private static int shadeColor(int color, float factor) {
        int red = (int) (((color >> 16) & 0xFF) * factor + 0.5f);
        int green = (int) (((color >> 8) & 0xFF) * factor + 0.5f);
        int blue = (int) ((color & 0xFF) * factor + 0.5f);
        if (red > 255) {
            red = 255;
        }
        if (green > 255) {
            green = 255;
        }
        if (blue > 255) {
            blue = 255;
        }
        return 0xFF000000 | (red << 16) | (green << 8) | blue;
    }

    private static int packAverage(int red, int green, int blue, int count) {
        return 0xFF000000 | ((red / count) << 16) | ((green / count) << 8) | (blue / count);
    }

    private static int[] downsample(int[] source, int sourceSize, int bpp) {
        final int targetSize = sourceSize / bpp;
        final int[] target = new int[targetSize * targetSize];
        final int samples = bpp * bpp;
        for (int oy = 0; oy < targetSize; oy++) {
            final int sourceY = oy * bpp;
            for (int ox = 0; ox < targetSize; ox++) {
                final int sourceX = ox * bpp;
                int red = 0;
                int green = 0;
                int blue = 0;
                for (int dy = 0; dy < bpp; dy++) {
                    final int row = (sourceY + dy) * sourceSize + sourceX;
                    for (int dx = 0; dx < bpp; dx++) {
                        final int color = source[row + dx];
                        red += (color >> 16) & 0xFF;
                        green += (color >> 8) & 0xFF;
                        blue += color & 0xFF;
                    }
                }
                target[oy * targetSize + ox] = packAverage(red, green, blue, samples);
            }
        }
        return target;
    }

    private static int[] halve(int[] source, int sourceSize) {
        final int targetSize = sourceSize / 2;
        final int[] target = new int[targetSize * targetSize];
        for (int y = 0; y < targetSize; y++) {
            final int row0 = (y * 2) * sourceSize;
            final int row1 = row0 + sourceSize;
            for (int x = 0; x < targetSize; x++) {
                final int c0 = source[row0 + x * 2];
                final int c1 = source[row0 + x * 2 + 1];
                final int c2 = source[row1 + x * 2];
                final int c3 = source[row1 + x * 2 + 1];
                final int red = ((c0 >> 16) & 0xFF) + ((c1 >> 16) & 0xFF) + ((c2 >> 16) & 0xFF) + ((c3 >> 16) & 0xFF);
                final int green = ((c0 >> 8) & 0xFF) + ((c1 >> 8) & 0xFF) + ((c2 >> 8) & 0xFF) + ((c3 >> 8) & 0xFF);
                final int blue = (c0 & 0xFF) + (c1 & 0xFF) + (c2 & 0xFF) + (c3 & 0xFF);
                target[y * targetSize + x] = packAverage(red, green, blue, 4);
            }
        }
        return target;
    }

    /**
     * Overview pyramid of one region: 64x64 (bpp 8), 32x32 (16), 16x16 (32),
     * 8x8 (64) and 4x4 (128).
     */
    private static final class Overview {
        private final int[] g64;
        private final int[] g32;
        private final int[] g16;
        private final int[] g8;
        private final int[] g4;

        private Overview(int[] g64) {
            this.g64 = g64;
            this.g32 = halve(g64, 64);
            this.g16 = halve(this.g32, 32);
            this.g8 = halve(this.g16, 16);
            this.g4 = halve(this.g8, 8);
        }

        static Overview fromBlockGrid(int[] colors) {
            final int[] grid = new int[OVERVIEW_SIZE * OVERVIEW_SIZE];
            for (int gy = 0; gy < OVERVIEW_SIZE; gy++) {
                for (int gx = 0; gx < OVERVIEW_SIZE; gx++) {
                    int red = 0;
                    int green = 0;
                    int blue = 0;
                    final int baseY = gy * 8;
                    final int baseX = gx * 8;
                    for (int dy = 0; dy < 8; dy++) {
                        final int row = (baseY + dy) * REGION_SIZE + baseX;
                        for (int dx = 0; dx < 8; dx++) {
                            final int color = colors[row + dx];
                            red += (color >> 16) & 0xFF;
                            green += (color >> 8) & 0xFF;
                            blue += color & 0xFF;
                        }
                    }
                    grid[gy * OVERVIEW_SIZE + gx] = packAverage(red, green, blue, 64);
                }
            }
            return new Overview(grid);
        }

        int[] gridFor(int bpp) {
            return switch (bpp) {
                case 8 -> this.g64;
                case 16 -> this.g32;
                case 32 -> this.g16;
                case 64 -> this.g8;
                case 128 -> this.g4;
                default -> null;
            };
        }
    }

    private static final class RegionData {
        private final DimensionMap dimension;
        private final int regionX;
        private final int regionZ;
        private final Path path;
        private volatile Overview overview;

        private RegionData(DimensionMap dimension, int regionX, int regionZ, Path path) {
            this.dimension = dimension;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.path = path;
        }
    }

    private static final class DimensionMap {
        private final ResourceLocation id;
        private final Path regionDirectory;
        private final ChunkTopDecoder.DecodeContext decodeContext;
        private final Object scanLock = new Object();
        private volatile Map<Long, RegionData> regions = Map.of();
        private volatile long lastScan;
        private volatile boolean scanned;

        private DimensionMap(ServerLevel level) {
            this.id = level.dimension().location();
            final Path worldRoot = level.getServer().getWorldPath(LevelResource.ROOT);
            final Path dimensionDirectory = DimensionType.getStorageFolder(level.dimension(), worldRoot);
            this.regionDirectory = dimensionDirectory.resolve("region");
            this.decodeContext = new ChunkTopDecoder.DecodeContext(level);
        }

        void scanIfNeeded() {
            final long now = System.currentTimeMillis();
            if (this.scanned && now - this.lastScan < REGION_RESCAN_MS) {
                return;
            }
            synchronized (this.scanLock) {
                final long current = System.currentTimeMillis();
                if (this.scanned && current - this.lastScan < REGION_RESCAN_MS) {
                    return;
                }
                final Map<Long, RegionData> previous = this.regions;
                final Map<Long, RegionData> next = new HashMap<>();
                if (Files.isDirectory(this.regionDirectory)) {
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(this.regionDirectory, "r.*.mca")) {
                        for (final Path file : stream) {
                            final Matcher matcher = REGION_FILE.matcher(file.getFileName().toString());
                            if (!matcher.matches() || isEmptyRegionFile(file)) {
                                continue;
                            }
                            final int regionX;
                            final int regionZ;
                            try {
                                regionX = Integer.parseInt(matcher.group(1));
                                regionZ = Integer.parseInt(matcher.group(2));
                            } catch (NumberFormatException e) {
                                continue;
                            }
                            final long key = regionKey(regionX, regionZ);
                            RegionData data = previous.get(key);
                            if (data == null) {
                                data = new RegionData(this, regionX, regionZ, file);
                            }
                            next.put(key, data);
                        }
                    } catch (IOException e) {
                        FogBarrierMod.LOGGER.debug("Could not list region files in {}: {}", this.regionDirectory, e.getMessage());
                    }
                }
                this.regions = next;
                this.lastScan = current;
                this.scanned = true;
            }
        }

        private static boolean isEmptyRegionFile(Path file) {
            try {
                // Region files start with an 8 KiB header; smaller files (e.g. freshly created
                // 0-byte ones) contain no chunks yet.
                return Files.size(file) < 8192L;
            } catch (IOException e) {
                return true;
            }
        }

        RegionData region(int regionX, int regionZ) {
            return this.regions.get(regionKey(regionX, regionZ));
        }

        private static long regionKey(int regionX, int regionZ) {
            return ((long) regionX << 32) ^ (regionZ & 0xFFFFFFFFL);
        }
    }
}

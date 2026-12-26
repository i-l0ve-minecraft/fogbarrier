package dev.fogbarrier.server.web;

import com.mojang.serialization.DataResult;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowyDirtBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decodes real chunk NBT (as stored in Anvil region files, including terrain from
 * any mods or datapacks) into a 16x16 top-block colour/height map.
 */
final class ChunkTopDecoder {
    static final int NO_COLOR = 0;
    private static final int UNKNOWN_COLOR = 0x8E9AA3;
    private static final int SNOW_COLOR = 0xF2F6FA;
    private static final int LAVA_COLOR = 0xE0631C;
    private static final int NETHER_PORTAL_COLOR = 0x7A2BC9;
    private static final int END_PORTAL_COLOR = 0x0C1020;
    private static final int END_GATEWAY_COLOR = 0x1B1230;
    private static final int FALLBACK_GRASS = 0x79C05A;
    private static final int FALLBACK_FOLIAGE = 0x59AE30;
    private static final int FALLBACK_WATER = 0x3F76E4;
    private static final int[] FALLBACK_TINTS = {FALLBACK_GRASS, FALLBACK_FOLIAGE, FALLBACK_WATER};

    private static final BlockStyle SKIP_STYLE = new BlockStyle(Kind.SKIP, 0, null);
    private static final Map<String, BlockStyle> STYLE_CACHE = new ConcurrentHashMap<>();

    private ChunkTopDecoder() {
    }

    enum Kind {
        SKIP, PLAIN, GRASS, FOLIAGE, WATER
    }

    record BlockStyle(Kind kind, int color, Block block) {
    }

    static final class ChunkTop {
        final int[] colors = new int[256];
        final short[] heights = new short[256];
    }

    /**
     * Per-dimension decoding state shared across chunk reads.
     */
    static final class DecodeContext {
        final Registry<Biome> biomeRegistry;
        final boolean hasCeiling;
        private final Map<String, Optional<Biome>> biomeCache = new ConcurrentHashMap<>();

        DecodeContext(ServerLevel level) {
            this(level.registryAccess().registryOrThrow(Registries.BIOME), level.dimensionType().hasCeiling());
        }

        DecodeContext(Registry<Biome> biomeRegistry, boolean hasCeiling) {
            this.biomeRegistry = biomeRegistry;
            this.hasCeiling = hasCeiling;
        }

        Biome biome(String id) {
            final Optional<Biome> cached = this.biomeCache.get(id);
            if (cached != null) {
                return cached.orElse(null);
            }
            final ResourceLocation location = ResourceLocation.tryParse(id);
            final Optional<Biome> resolved = location == null ? Optional.empty() : this.biomeRegistry.getOptional(location);
            if (this.biomeCache.size() < 8192) {
                this.biomeCache.put(id, resolved);
            }
            return resolved.orElse(null);
        }
    }

    static int ceilLog2(int value) {
        return PaletteMath.ceilLog2(value);
    }

    static ChunkTop decode(CompoundTag tag, int chunkX, int chunkZ, DecodeContext context) {
        final ListTag sectionsTag = tag.getList("sections", 10);
        if (sectionsTag.isEmpty()) {
            return null;
        }
        final List<Section> sections = new ArrayList<>(sectionsTag.size());
        for (int i = 0; i < sectionsTag.size(); i++) {
            final CompoundTag sectionTag = sectionsTag.getCompound(i);
            if (!sectionTag.contains("block_states", 10)) {
                continue;
            }
            sections.add(new Section(sectionTag.getByte("Y"), sectionTag));
        }
        if (sections.isEmpty()) {
            return null;
        }
        sections.sort(Comparator.comparingInt(Section::y).reversed());

        final ChunkTop result = new ChunkTop();
        final int[] colors = result.colors;
        final short[] heights = result.heights;
        final TintCache tints = new TintCache(chunkX, chunkZ);
        int remaining = 256;

        for (final Section section : sections) {
            if (remaining == 0) {
                break;
            }
            final CompoundTag sectionTag = section.tag();
            final CompoundTag blockStates = sectionTag.getCompound("block_states");
            final ListTag paletteTag = blockStates.getList("palette", 10);
            final int paletteSize = paletteTag.size();
            if (paletteSize == 0) {
                continue;
            }
            final BlockStyle[] styles = new BlockStyle[paletteSize];
            boolean anyVisible = false;
            for (int i = 0; i < paletteSize; i++) {
                final CompoundTag entry = paletteTag.getCompound(i);
                styles[i] = styleFor(entry);
                if (styles[i].kind() != Kind.SKIP) {
                    anyVisible = true;
                }
            }
            if (!anyVisible) {
                continue;
            }
            final int bits = paletteSize <= 1 ? 0 : Math.max(4, ceilLog2(paletteSize));
            final long[] data = bits == 0 ? null : blockStates.getLongArray("data");
            final int valuesPerLong = bits == 0 ? 1 : 64 / bits;
            if (bits > 0) {
                final int expectedLongs = (4096 + valuesPerLong - 1) / valuesPerLong;
                if (data.length < expectedLongs) {
                    continue;
                }
            }
            final int mask = bits == 0 ? 0 : (1 << bits) - 1;
            final BiomePalette biomes = BiomePalette.parse(sectionTag.getCompound("biomes"), context);
            final int sectionBaseY = section.y() * 16;

            for (int localY = 15; localY >= 0; localY--) {
                final int blockY = sectionBaseY + localY;
                for (int localZ = 0; localZ < 16; localZ++) {
                    final int row = localZ * 16;
                    for (int localX = 0; localX < 16; localX++) {
                        final int column = row + localX;
                        if (colors[column] != NO_COLOR) {
                            continue;
                        }
                        final int paletteIndex;
                        if (bits == 0) {
                            paletteIndex = 0;
                        } else {
                            final int index = (localY << 8) | (localZ << 4) | localX;
                            paletteIndex = unpack(data, index, bits, valuesPerLong, mask);
                            if (paletteIndex < 0 || paletteIndex >= paletteSize) {
                                continue;
                            }
                        }
                        final BlockStyle style = styles[paletteIndex];
                        if (style.kind() == Kind.SKIP) {
                            continue;
                        }
                        if (context.hasCeiling && style.block() == Blocks.BEDROCK) {
                            // Skip the Nether roof so the map shows the terrain below it.
                            continue;
                        }
                        final int color = colorFor(style, biomes, localX, localY, localZ, tints);
                        if (color == NO_COLOR) {
                            continue;
                        }
                        colors[column] = color;
                        heights[column] = (short) blockY;
                        remaining--;
                    }
                }
            }
        }
        return remaining == 256 ? null : result;
    }

    private static int unpack(long[] data, int index, int bits, int valuesPerLong, int mask) {
        return PaletteMath.unpack(data, index, bits, valuesPerLong, mask);
    }

    private static int colorFor(BlockStyle style, BiomePalette biomes, int localX, int localY, int localZ, TintCache tints) {
        return switch (style.kind()) {
            case PLAIN -> style.color();
            case GRASS -> tints.tints(biomeAt(biomes, localX, localY, localZ))[0];
            case FOLIAGE -> tints.tints(biomeAt(biomes, localX, localY, localZ))[1];
            case WATER -> tints.tints(biomeAt(biomes, localX, localY, localZ))[2];
            case SKIP -> NO_COLOR;
        };
    }

    private static Biome biomeAt(BiomePalette biomes, int localX, int localY, int localZ) {
        return biomes == null ? null : biomes.at(localX >> 2, localY >> 2, localZ >> 2);
    }

    private static BlockStyle styleFor(CompoundTag entry) {
        final String name = entry.getString("Name");
        if (name.isEmpty()) {
            return SKIP_STYLE;
        }
        final CompoundTag properties = entry.getCompound("Properties");
        final String key = properties.isEmpty() ? name : name + '|' + properties;
        final BlockStyle cached = STYLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        final BlockStyle style = parseStyle(entry);
        if (STYLE_CACHE.size() < 65536) {
            STYLE_CACHE.put(key, style);
        }
        return style;
    }

    private static BlockStyle parseStyle(CompoundTag entry) {
        final BlockState state;
        try {
            final DataResult<BlockState> parsed = BlockState.CODEC.parse(NbtOps.INSTANCE, entry);
            state = parsed.result().orElse(null);
        } catch (Exception e) {
            return new BlockStyle(Kind.PLAIN, UNKNOWN_COLOR, null);
        }
        if (state == null) {
            return new BlockStyle(Kind.PLAIN, UNKNOWN_COLOR, null);
        }
        final Block block = state.getBlock();
        if (state.isAir() || block == Blocks.STRUCTURE_VOID || block == Blocks.MOVING_PISTON
                || block == Blocks.LIGHT || block == Blocks.BARRIER) {
            return SKIP_STYLE;
        }
        if (state.hasProperty(SnowyDirtBlock.SNOWY) && state.getValue(SnowyDirtBlock.SNOWY)) {
            return new BlockStyle(Kind.PLAIN, SNOW_COLOR, block);
        }
        if (block == Blocks.WATER || block == Blocks.BUBBLE_COLUMN) {
            return new BlockStyle(Kind.WATER, 0, block);
        }
        if (block == Blocks.LAVA) {
            return new BlockStyle(Kind.PLAIN, LAVA_COLOR, block);
        }
        if (block == Blocks.NETHER_PORTAL) {
            return new BlockStyle(Kind.PLAIN, NETHER_PORTAL_COLOR, block);
        }
        if (block == Blocks.END_PORTAL) {
            return new BlockStyle(Kind.PLAIN, END_PORTAL_COLOR, block);
        }
        if (block == Blocks.END_GATEWAY) {
            return new BlockStyle(Kind.PLAIN, END_GATEWAY_COLOR, block);
        }
        if (isGrassTinted(block)) {
            return new BlockStyle(Kind.GRASS, 0, block);
        }
        if (block == Blocks.VINE || isLeaves(state, block)) {
            return new BlockStyle(Kind.FOLIAGE, 0, block);
        }
        int color = 0;
        try {
            color = state.getMapColor(null, null).col & 0xFFFFFF;
        } catch (Exception ignored) {
        }
        if (color == 0) {
            try {
                color = block.defaultMapColor().col & 0xFFFFFF;
            } catch (Exception ignored) {
            }
        }
        if (color == 0) {
            color = UNKNOWN_COLOR;
        }
        return new BlockStyle(Kind.PLAIN, color, block);
    }

    private static boolean isGrassTinted(Block block) {
        return block == Blocks.GRASS_BLOCK || block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS
                || block == Blocks.FERN || block == Blocks.LARGE_FERN || block == Blocks.SUGAR_CANE;
    }

    private static boolean isLeaves(BlockState state, Block block) {
        try {
            return state.is(BlockTags.LEAVES);
        } catch (Exception e) {
            return block.getDescriptionId().endsWith("_leaves");
        }
    }

    private static final class Section {
        private final int y;
        private final CompoundTag tag;

        private Section(int y, CompoundTag tag) {
            this.y = y;
            this.tag = tag;
        }

        int y() {
            return this.y;
        }

        CompoundTag tag() {
            return this.tag;
        }
    }

    private static final class BiomePalette {
        private final Biome[] palette;
        private final long[] data;
        private final int bits;
        private final int valuesPerLong;
        private final int mask;

        private BiomePalette(Biome[] palette, long[] data, int bits, int valuesPerLong, int mask) {
            this.palette = palette;
            this.data = data;
            this.bits = bits;
            this.valuesPerLong = valuesPerLong;
            this.mask = mask;
        }

        static BiomePalette parse(CompoundTag tag, DecodeContext context) {
            if (tag == null || tag.isEmpty()) {
                return null;
            }
            final ListTag paletteTag = tag.getList("palette", 8);
            final int size = paletteTag.size();
            if (size == 0) {
                return null;
            }
            final Biome[] palette = new Biome[size];
            for (int i = 0; i < size; i++) {
                palette[i] = context.biome(paletteTag.getString(i));
            }
            final int bits = size <= 1 ? 0 : ceilLog2(size);
            if (bits == 0) {
                return new BiomePalette(palette, null, 0, 1, 0);
            }
            final int valuesPerLong = 64 / bits;
            final long[] data = tag.getLongArray("data");
            final int expectedLongs = (64 + valuesPerLong - 1) / valuesPerLong;
            if (data.length < expectedLongs) {
                return null;
            }
            return new BiomePalette(palette, data, bits, valuesPerLong, (1 << bits) - 1);
        }

        Biome at(int qx, int qy, int qz) {
            if (this.palette.length == 0) {
                return null;
            }
            if (this.bits == 0) {
                return this.palette[0];
            }
            final int index = (qy << 4) | (qz << 2) | qx;
            final long word = this.data[index / this.valuesPerLong];
            final int shift = (index % this.valuesPerLong) * this.bits;
            final int value = (int) ((word >>> shift) & this.mask);
            return value >= 0 && value < this.palette.length ? this.palette[value] : null;
        }
    }

    private static final class TintCache {
        private final Map<Biome, int[]> tints = new HashMap<>();
        private final int centerX;
        private final int centerZ;

        private TintCache(int chunkX, int chunkZ) {
            this.centerX = chunkX * 16 + 8;
            this.centerZ = chunkZ * 16 + 8;
        }

        int[] tints(Biome biome) {
            if (biome == null) {
                return FALLBACK_TINTS;
            }
            return this.tints.computeIfAbsent(biome, this::compute);
        }

        private int[] compute(Biome biome) {
            int grass = FALLBACK_GRASS;
            int foliage = FALLBACK_FOLIAGE;
            int water = FALLBACK_WATER;
            try {
                final int value = biome.getGrassColor(this.centerX, this.centerZ) & 0xFFFFFF;
                if (value != 0) {
                    grass = value;
                }
            } catch (Exception ignored) {
            }
            try {
                final int value = biome.getFoliageColor() & 0xFFFFFF;
                if (value != 0) {
                    foliage = value;
                }
            } catch (Exception ignored) {
            }
            try {
                final int value = biome.getWaterColor() & 0xFFFFFF;
                if (value != 0) {
                    water = value;
                }
            } catch (Exception ignored) {
            }
            return new int[]{grass, foliage, water};
        }
    }
}

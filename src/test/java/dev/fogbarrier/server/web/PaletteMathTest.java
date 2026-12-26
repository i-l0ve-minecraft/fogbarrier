package dev.fogbarrier.server.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaletteMathTest {
    @Test
    void ceilLog2() {
        assertEquals(0, PaletteMath.ceilLog2(0));
        assertEquals(0, PaletteMath.ceilLog2(1));
        assertEquals(1, PaletteMath.ceilLog2(2));
        assertEquals(2, PaletteMath.ceilLog2(3));
        assertEquals(2, PaletteMath.ceilLog2(4));
        assertEquals(3, PaletteMath.ceilLog2(5));
        assertEquals(16, PaletteMath.ceilLog2(65536));
    }

    @Test
    void unpackBlockPaletteIndices() {
        // Block states use max(4, ceilLog2(paletteSize)) bits per value, 16 values per long.
        final int bits = 4;
        final int valuesPerLong = 64 / bits;
        final long[] data = new long[(4096 + valuesPerLong - 1) / valuesPerLong];
        for (int i = 0; i < 4096; i++) {
            final int value = i % 11;
            data[i / valuesPerLong] |= (long) value << ((i % valuesPerLong) * bits);
        }
        for (int i = 0; i < 4096; i++) {
            assertEquals(i % 11, PaletteMath.unpack(data, i, bits, valuesPerLong, (1 << bits) - 1), "index " + i);
        }
    }

    @Test
    void unpackLargerBlockPalettes() {
        // 37 palette entries -> 6 bits per value, 10 values per long.
        final int bits = 6;
        final int valuesPerLong = 64 / bits;
        final long[] data = new long[(4096 + valuesPerLong - 1) / valuesPerLong];
        for (int i = 0; i < 4096; i++) {
            final int value = (i * 7 + 3) % 37;
            data[i / valuesPerLong] |= (long) value << ((i % valuesPerLong) * bits);
        }
        for (int i = 0; i < 4096; i++) {
            assertEquals((i * 7 + 3) % 37, PaletteMath.unpack(data, i, bits, valuesPerLong, (1 << bits) - 1), "index " + i);
        }
    }

    @Test
    void unpackBiomePaletteIndices() {
        // Biome sections hold 64 values; 5 palette entries -> 3 bits, 21 values per long.
        final int bits = 3;
        final int valuesPerLong = 64 / bits;
        final long[] data = new long[(64 + valuesPerLong - 1) / valuesPerLong];
        for (int i = 0; i < 64; i++) {
            final int value = (i * 3) % 8;
            data[i / valuesPerLong] |= (long) value << ((i % valuesPerLong) * bits);
        }
        for (int i = 0; i < 64; i++) {
            assertEquals((i * 3) % 8, PaletteMath.unpack(data, i, bits, valuesPerLong, (1 << bits) - 1), "index " + i);
        }
    }
}

package dev.fogbarrier.server.web;

/**
 * Pure bit-packing helpers for unpacking palette-compressed chunk sections.
 */
final class PaletteMath {
    private PaletteMath() {
    }

    static int ceilLog2(int value) {
        return value <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(value - 1);
    }

    /**
     * Returns the palette index stored at {@code index} in a packed long array where
     * values never cross long boundaries (Minecraft 1.16+ format).
     */
    static int unpack(long[] data, int index, int bits, int valuesPerLong, int mask) {
        final long word = data[index / valuesPerLong];
        final int shift = (index % valuesPerLong) * bits;
        return (int) ((word >>> shift) & mask);
    }
}

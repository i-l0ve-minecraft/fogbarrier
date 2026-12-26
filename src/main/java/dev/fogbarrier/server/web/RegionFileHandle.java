package dev.fogbarrier.server.web;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Minimal read-only Anvil region file reader used by the map renderer.
 * It never creates, modifies or locks files, so it can safely inspect chunks
 * from web threads while the server keeps writing the world.
 */
final class RegionFileHandle implements Closeable {
    private static final int SECTOR_BYTES = 4096;
    private static final int HEADER_BYTES = SECTOR_BYTES * 2;
    private static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;

    private final FileChannel channel;
    private final Path folder;
    private final long size;
    private final int[] offsets = new int[1024];
    private final int[] timestamps = new int[1024];

    RegionFileHandle(Path path) throws IOException {
        this.channel = FileChannel.open(path, StandardOpenOption.READ);
        this.folder = path.getParent();
        try {
            this.size = this.channel.size();
            final ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            while (header.hasRemaining()) {
                final int read = this.channel.read(header, header.position());
                if (read < 0) {
                    break;
                }
            }
            header.flip();
            for (int i = 0; i < 1024; i++) {
                this.offsets[i] = header.remaining() >= 4 ? header.getInt() : 0;
            }
            for (int i = 0; i < 1024; i++) {
                this.timestamps[i] = header.remaining() >= 4 ? header.getInt() : 0;
            }
        } catch (IOException | RuntimeException e) {
            this.channel.close();
            throw e;
        }
    }

    boolean hasChunk(int slot) {
        return this.offsets[slot] != 0;
    }

    int timestamp(int slot) {
        return this.timestamps[slot];
    }

    /**
     * Reads and parses one chunk from the given slot (0..1023), or returns null if the
     * slot is empty, truncated or unreadable (for example while the server is rewriting it).
     */
    CompoundTag readChunk(int slot, int chunkX, int chunkZ) {
        final int offset = this.offsets[slot];
        if (offset == 0) {
            return null;
        }
        final int sectors = offset & 0xFF;
        if (sectors <= 0) {
            return null;
        }
        final long position = (long) (offset >>> 8) * SECTOR_BYTES;
        final long sectorEnd = position + (long) sectors * SECTOR_BYTES;
        if (position < 0 || position + 5 > this.size) {
            return null;
        }
        try {
            final ByteBuffer head = ByteBuffer.allocate(5);
            if (!this.readFully(head, position)) {
                return null;
            }
            head.flip();
            final int length = head.getInt();
            final int versionByte = head.get() & 0xFF;
            if (length <= 0 || length > MAX_CHUNK_BYTES) {
                return null;
            }
            final int version = versionByte & 127;
            final boolean external = (versionByte & 128) != 0;
            final byte[] payload;
            if (external) {
                final Path externalFile = this.folder.resolve("c." + chunkX + "." + chunkZ + ".mcc");
                if (!Files.isRegularFile(externalFile)) {
                    return null;
                }
                payload = Files.readAllBytes(externalFile);
            } else {
                final long payloadLength = (long) length - 1L;
                if (payloadLength > MAX_CHUNK_BYTES || position + 5 + payloadLength > Math.min(this.size, sectorEnd)) {
                    return null;
                }
                final ByteBuffer data = ByteBuffer.allocate((int) payloadLength);
                if (!this.readFully(data, position + 5)) {
                    return null;
                }
                payload = data.array();
            }
            final RegionFileVersion fileVersion = RegionFileVersion.fromId(version);
            if (fileVersion == null || fileVersion == RegionFileVersion.VERSION_CUSTOM) {
                return null;
            }
            try (DataInputStream in = new DataInputStream(fileVersion.wrap(new ByteArrayInputStream(payload)))) {
                return NbtIo.read(in);
            } catch (Exception e) {
                // A chunk being rewritten by the server can be temporarily unreadable.
                return null;
            }
        } catch (IOException e) {
            return null;
        }
    }

    private boolean readFully(ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            final int read = this.channel.read(buffer, position + buffer.position());
            if (read < 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void close() {
        try {
            this.channel.close();
        } catch (IOException ignored) {
        }
    }
}

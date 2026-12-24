package dev.fogbarrier.network;

import dev.fogbarrier.FogBarrierMod;
import dev.fogbarrier.barrier.BarrierPoint;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Server -> client snapshot of every configured barrier, one entry per dimension.
 */
public record BarrierSyncPayload(List<Entry> entries) implements CustomPacketPayload {
    private static final int MAX_DIMENSIONS = 1024;
    private static final int MAX_POINTS = 4096;

    public static final CustomPacketPayload.Type<BarrierSyncPayload> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(FogBarrierMod.MODID, "barrier_sync"));

    public static final StreamCodec<FriendlyByteBuf, BarrierSyncPayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public BarrierSyncPayload decode(FriendlyByteBuf buf) {
            final int size = buf.readVarInt();
            if (size < 0 || size > MAX_DIMENSIONS) {
                throw new DecoderException("Invalid barrier dimension count: " + size);
            }
            final List<Entry> entries = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                final ResourceLocation dimension = buf.readResourceLocation();
                final boolean enabled = buf.readBoolean();
                final int pointCount = buf.readVarInt();
                if (pointCount < 0 || pointCount > MAX_POINTS) {
                    throw new DecoderException("Invalid barrier point count: " + pointCount);
                }
                final List<BarrierPoint> points = new ArrayList<>(pointCount);
                for (int j = 0; j < pointCount; j++) {
                    points.add(new BarrierPoint(buf.readDouble(), buf.readDouble()));
                }
                entries.add(new Entry(dimension, enabled, points));
            }
            return new BarrierSyncPayload(entries);
        }

        @Override
        public void encode(FriendlyByteBuf buf, BarrierSyncPayload payload) {
            buf.writeVarInt(payload.entries.size());
            for (final Entry entry : payload.entries) {
                buf.writeResourceLocation(entry.dimension);
                buf.writeBoolean(entry.enabled);
                buf.writeVarInt(entry.points.size());
                for (final BarrierPoint point : entry.points) {
                    buf.writeDouble(point.x());
                    buf.writeDouble(point.z());
                }
            }
        }
    };

    public BarrierSyncPayload {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public record Entry(ResourceLocation dimension, boolean enabled, List<BarrierPoint> points) {
        public Entry {
            points = points == null ? List.of() : List.copyOf(points);
        }
    }
}

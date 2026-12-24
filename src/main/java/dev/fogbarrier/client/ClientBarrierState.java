package dev.fogbarrier.client;

import dev.fogbarrier.barrier.Barrier;
import dev.fogbarrier.network.BarrierSyncPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.HashMap;
import java.util.Map;

/**
 * Client-side copy of all barriers received from the server.
 */
public final class ClientBarrierState {
    private static volatile Map<ResourceLocation, Barrier> barriers = Map.of();

    private ClientBarrierState() {
    }

    public static void setAll(BarrierSyncPayload payload) {
        final Map<ResourceLocation, Barrier> next = new HashMap<>();
        for (final BarrierSyncPayload.Entry entry : payload.entries()) {
            next.put(entry.dimension(), new Barrier(entry.enabled(), entry.points()));
        }
        barriers = Map.copyOf(next);
    }

    public static Barrier get(ResourceLocation dimension) {
        return barriers.getOrDefault(dimension, Barrier.EMPTY);
    }

    public static void clear() {
        barriers = Map.of();
    }
}

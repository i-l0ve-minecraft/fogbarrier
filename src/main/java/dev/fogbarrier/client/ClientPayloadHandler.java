package dev.fogbarrier.client;

import dev.fogbarrier.network.BarrierSyncPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * Runs only on the physical client; referenced from common payload registration.
 */
public final class ClientPayloadHandler {
    private ClientPayloadHandler() {
    }

    public static void handle(BarrierSyncPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> ClientBarrierState.setAll(payload));
    }
}

package dev.fogbarrier.network;

import dev.fogbarrier.FogBarrierMod;
import dev.fogbarrier.barrier.Barrier;
import dev.fogbarrier.barrier.BarrierManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;

/**
 * Server-side helpers to build and send barrier snapshots.
 */
public final class BarrierSync {
    private BarrierSync() {
    }

    public static BarrierSyncPayload snapshot(MinecraftServer server) {
        final List<BarrierSyncPayload.Entry> entries = new ArrayList<>();
        final BarrierManager manager = FogBarrierMod.getBarrierManager();
        if (server != null && manager != null) {
            for (final ServerLevel level : server.getAllLevels()) {
                final ResourceLocation id = level.dimension().location();
                final Barrier barrier = manager.get(id);
                if (barrier.enabled() || !barrier.points().isEmpty()) {
                    entries.add(new BarrierSyncPayload.Entry(id, barrier.enabled(), barrier.points()));
                }
            }
        }
        return new BarrierSyncPayload(entries);
    }

    public static void broadcast(MinecraftServer server) {
        if (server != null) {
            PacketDistributor.sendToAllPlayers(snapshot(server));
        }
    }

    public static void sendTo(ServerPlayer player) {
        if (player != null) {
            final MinecraftServer server = player.getServer();
            if (server != null) {
                PacketDistributor.sendToPlayer(player, snapshot(server));
            }
        }
    }
}

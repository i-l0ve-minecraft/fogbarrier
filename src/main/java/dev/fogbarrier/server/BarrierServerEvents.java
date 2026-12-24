package dev.fogbarrier.server;

import dev.fogbarrier.FogBarrierMod;
import dev.fogbarrier.barrier.Barrier;
import dev.fogbarrier.barrier.BarrierManager;
import dev.fogbarrier.barrier.BarrierPoint;
import dev.fogbarrier.barrier.PolygonUtil;
import dev.fogbarrier.network.BarrierSync;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.joml.Vector3f;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * World barrier behaviour:
 * <ul>
 *   <li>1..10 blocks beyond the polygon: a 3 second (60 tick) countdown starts. The victim cannot escape it by
 *       returning inside the allowed area; after 3 seconds they die.</li>
 *   <li>More than 10 blocks beyond the polygon: instant death.</li>
 *   <li>During the countdown nearby players see a spiral of coloured particles and hear a rising charge sound.</li>
 *   <li>Death uses a custom damage type so the chat message reads "&lt;player&gt; умер по неизвестной причине".</li>
 * </ul>
 */
@EventBusSubscriber(modid = FogBarrierMod.MODID)
public final class BarrierServerEvents {
    /** Outside distance (blocks) at which the 3 second countdown starts. */
    private static final double TRIGGER_DISTANCE = 1.0;
    /** Outside distance (blocks) above which death is immediate. */
    private static final double INSTANT_DISTANCE = 10.0;
    /** Countdown length in server ticks (3 seconds). */
    private static final long TIMER_TICKS = 60L;

    private static final ResourceKey<DamageType> UNKNOWN_DEATH =
            ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath(FogBarrierMod.MODID, "unknown"));

    private static final Map<UUID, PendingDeath> PENDING = new ConcurrentHashMap<>();

    /**
     * @param dimension dimension whose active barrier started the countdown (disabling that barrier cancels it)
     * @param startTick overworld game time when the countdown started (used for sound/particle progress)
     * @param endTick   overworld game time at which the player must die
     */
    private record PendingDeath(ResourceLocation dimension, long startTick, long endTick) {
    }

    private BarrierServerEvents() {
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        final MinecraftServer server = event.getServer();
        final FogBarrierConfig config = FogBarrierConfig.loadOrCreate();
        final BarrierManager manager = new BarrierManager(
                server.getWorldPath(LevelResource.ROOT).resolve("fogbarrier").resolve("barriers.json"));
        FogBarrierMod.setBarrierManager(manager);

        if (config.webEnabled) {
            try {
                final WebPanelServer panel = new WebPanelServer(server, config, manager);
                panel.start();
                FogBarrierMod.setWebPanel(panel);
                FogBarrierMod.LOGGER.info("Fog Barrier web panel started: {}", config.urlHint());
                FogBarrierMod.LOGGER.info("Fog Barrier admin token is in {}", FogBarrierConfig.path());
            } catch (Exception e) {
                FogBarrierMod.LOGGER.error("Failed to start Fog Barrier web panel on {}:{}", config.bindAddress, config.webPort, e);
            }
        } else {
            FogBarrierMod.LOGGER.info("Fog Barrier web panel is disabled in config/fogbarrier.json");
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        final WebPanelServer panel = FogBarrierMod.getWebPanel();
        if (panel != null) {
            panel.stop();
            FogBarrierMod.setWebPanel(null);
        }
        PENDING.clear();
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            BarrierSync.sendTo(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        PENDING.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        enforce(event.getServer());
    }

    private static void enforce(MinecraftServer server) {
        final BarrierManager manager = FogBarrierMod.getBarrierManager();
        if (manager == null) {
            return;
        }
        final long now = server.overworld().getGameTime();

        for (final ServerLevel level : server.getAllLevels()) {
            final ResourceLocation dimensionId = level.dimension().location();
            final Barrier barrier = manager.get(dimensionId);
            final boolean active = barrier.isActive();
            final List<BarrierPoint> points = barrier.points();

            for (final ServerPlayer player : level.players()) {
                final UUID id = player.getUUID();
                if (player.isSpectator()) {
                    // Spectators are not affected; a countdown does not catch them in spectator mode either.
                    PENDING.remove(id);
                    continue;
                }
                if (!player.isAlive()) {
                    PENDING.remove(id);
                    continue;
                }

                PendingDeath pending = PENDING.get(id);
                // If the barrier that started the countdown got disabled/cleared, forgive the player.
                if (pending != null && !manager.get(pending.dimension()).isActive()) {
                    PENDING.remove(id);
                    pending = null;
                }

                final double x = player.getX();
                final double z = player.getZ();
                final double outside = active ? outsideDistance(points, x, z) : 0.0;

                if (active && outside > INSTANT_DISTANCE) {
                    if (killPlayer(player, level)) {
                        continue;
                    }
                    // Extremely rare: the player is invulnerable for a moment (e.g. changing dimension).
                    // Keep/arm the countdown so we retry on the next tick.
                    pending = pending == null
                            ? new PendingDeath(dimensionId, now, now + 1)
                            : new PendingDeath(pending.dimension(), pending.startTick(), now + 1);
                    PENDING.put(id, pending);
                } else if (pending == null && active && outside >= TRIGGER_DISTANCE) {
                    pending = new PendingDeath(dimensionId, now, now + TIMER_TICKS);
                    PENDING.put(id, pending);
                }

                if (pending == null) {
                    continue;
                }

                if (now >= pending.endTick()) {
                    if (killPlayer(player, level)) {
                        continue;
                    }
                    // Still unkillable this tick: retry next tick, keep the charge effects going.
                }

                final int elapsed = (int) Math.max(0L, Math.min(TIMER_TICKS - 1L, now - pending.startTick()));
                playChargeEffects(level, player, elapsed);
            }
        }
    }

    /** 0 when inside/on the polygon, otherwise the distance in blocks to the closest polygon edge. */
    private static double outsideDistance(List<BarrierPoint> points, double x, double z) {
        if (PolygonUtil.contains(points, x, z)) {
            return 0.0;
        }
        return PolygonUtil.distanceToEdge(points, x, z);
    }

    /**
     * @return true when the player was actually killed (state is cleared and death effects are played)
     */
    private static boolean killPlayer(ServerPlayer player, ServerLevel level) {
        final Holder<DamageType> damageType = level.registryAccess()
                .registryOrThrow(Registries.DAMAGE_TYPE)
                .getHolderOrThrow(UNKNOWN_DEATH);
        final DamageSource source = new DamageSource(damageType);

        player.hurt(source, Float.MAX_VALUE);
        if (player.isAlive()) {
            // Extra safety in case another mod cancelled the custom damage.
            player.hurt(level.damageSources().genericKill(), Float.MAX_VALUE);
        }
        if (player.isAlive()) {
            return false;
        }

        PENDING.remove(player.getUUID());
        playDeathEffects(level, player);
        return true;
    }

    /** Rising charge sound plus a rising triple spiral of coloured dust, sparks and portal wisps. */
    private static void playChargeEffects(ServerLevel level, ServerPlayer player, int elapsed) {
        final double x = player.getX();
        final double z = player.getZ();
        final double eyeY = player.getEyeY();

        if (elapsed % 10 == 0) {
            final int stage = elapsed / 10; // 0..5
            final float volume = 1.0f + stage * 0.2f; // 1.0 .. 2.0
            final float pitch = 0.65f + stage * 0.14f; // 0.65 .. 1.35
            level.playSound(null, x, eyeY, z, SoundEvents.WARDEN_SONIC_CHARGE, SoundSource.MASTER, volume, pitch);
        }

        final float progress = elapsed / (float) (TIMER_TICKS - 1L); // 0 at start, 1 near death
        final Vector3f color = new Vector3f(
                lerp(0.55f, 1.0f, progress),  // violet -> red-orange
                lerp(0.25f, 0.32f, progress),
                lerp(1.0f, 0.10f, progress)
        );
        final DustParticleOptions dust = new DustParticleOptions(color, 0.85f + progress * 0.45f);

        if (elapsed % 2 == 0) {
            final double radius = 1.15 - progress * 0.25;
            for (int arm = 0; arm < 3; arm++) {
                final double angle = elapsed * 0.32 + arm * (Math.PI * 2.0 / 3.0);
                final double px = x + Math.cos(angle) * radius;
                final double pz = z + Math.sin(angle) * radius;
                final double py = player.getY() + 0.15 + ((elapsed * 0.055 + arm * 0.55) % 1.8);
                // Count 1 with tiny offsets gives a compact swirl around the victim.
                level.sendParticles(dust, px, py, pz, 1, 0.02, 0.02, 0.02, 0.0);
            }

            if (elapsed % 4 == 0) {
                level.sendParticles(ParticleTypes.END_ROD, x, player.getY() + 1.0, z,
                        2, 0.35, 0.55, 0.35, 0.01);
            }
            if (elapsed % 10 == 0) {
                level.sendParticles(ParticleTypes.REVERSE_PORTAL, x, player.getY() + 1.0, z,
                        6, 0.45, 0.75, 0.45, 0.015);
            }
        }
    }

    /** Big sonic boom burst visible and audible to everyone close by. */
    private static void playDeathEffects(ServerLevel level, ServerPlayer player) {
        final double x = player.getX();
        final double y = player.getY() + 1.0;
        final double z = player.getZ();

        level.sendParticles(ParticleTypes.SONIC_BOOM, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
        level.sendParticles(ParticleTypes.END_ROD, x, y, z, 24, 0.9, 1.2, 0.9, 0.12);
        level.sendParticles(ParticleTypes.REVERSE_PORTAL, x, y, z, 24, 1.0, 1.2, 1.0, 0.08);
        level.sendParticles(new DustParticleOptions(new Vector3f(1.0f, 0.35f, 0.15f), 1.25f),
                x, y, z, 28, 1.0, 1.2, 1.0, 0.02);
        level.playSound(null, x, y, z, SoundEvents.WARDEN_SONIC_BOOM, SoundSource.MASTER, 2.0f, 1.0f);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}

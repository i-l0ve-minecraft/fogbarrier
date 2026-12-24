package dev.fogbarrier.client;

import dev.fogbarrier.FogBarrierMod;
import dev.fogbarrier.barrier.Barrier;
import dev.fogbarrier.barrier.BarrierPoint;
import dev.fogbarrier.barrier.PolygonUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;

import java.util.List;

/**
 * Makes the fog close in around the player as they approach the barrier polygon.
 */
@EventBusSubscriber(modid = FogBarrierMod.MODID, value = Dist.CLIENT)
public final class ClientFogHandler {
    /** Distance from the border where the fog starts to noticeably close in. */
    private static final double FOG_RANGE = 48.0;

    private ClientFogHandler() {
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        // Never keep barriers from a previous server/world.
        ClientBarrierState.clear();
    }

    @SubscribeEvent
    public static void onRenderFog(ViewportEvent.RenderFog event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        if (event.getMode() != FogRenderer.FogMode.FOG_TERRAIN) {
            return;
        }

        final Barrier barrier = ClientBarrierState.get(mc.level.dimension().location());
        if (!barrier.isActive()) {
            return;
        }

        final List<BarrierPoint> points = barrier.points();
        final Vec3 cam = event.getCamera().getPosition();
        final double distance = PolygonUtil.contains(points, cam.x, cam.z)
                ? PolygonUtil.distanceToEdge(points, cam.x, cam.z)
                : 0.0;

        if (distance >= FOG_RANGE) {
            return;
        }

        final float defaultFar = event.getFarPlaneDistance();
        final float defaultNear = event.getNearPlaneDistance();

        // At the border the visible distance collapses to ~2 blocks, growing smoothly with distance.
        final float far = (float) Math.min(defaultFar, 2.0 + distance * 1.4);
        if (far >= defaultFar - 0.01f) {
            return; // vanilla fog is already at least this dense
        }
        final float near = (float) Math.max(0.0, Math.min(far * 0.45, distance * 0.32));
        event.setNearPlaneDistance(Math.min(defaultNear, near));
        event.setFarPlaneDistance(far);
        event.setCanceled(true);
    }
}

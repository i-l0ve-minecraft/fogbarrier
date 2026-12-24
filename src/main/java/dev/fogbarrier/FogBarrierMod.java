package dev.fogbarrier;

import dev.fogbarrier.barrier.BarrierManager;
import dev.fogbarrier.client.ClientPayloadHandler;
import dev.fogbarrier.network.BarrierSyncPayload;
import dev.fogbarrier.server.WebPanelServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;
import com.mojang.logging.LogUtils;

@Mod(FogBarrierMod.MODID)
public class FogBarrierMod {
    public static final String MODID = "fogbarrier";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static volatile BarrierManager barrierManager;
    private static volatile WebPanelServer webPanel;

    public FogBarrierMod(IEventBus modEventBus, ModContainer modContainer) {
        modEventBus.addListener(FogBarrierMod::registerPayloads);
    }

    public static BarrierManager getBarrierManager() {
        return barrierManager;
    }

    public static void setBarrierManager(BarrierManager manager) {
        barrierManager = manager;
    }

    public static WebPanelServer getWebPanel() {
        return webPanel;
    }

    public static void setWebPanel(WebPanelServer panel) {
        webPanel = panel;
    }

    private static void registerPayloads(RegisterPayloadHandlersEvent event) {
        // optional() lets vanilla clients / clients without this mod join the server.
        event.registrar("1").optional().playToClient(
                BarrierSyncPayload.TYPE,
                BarrierSyncPayload.STREAM_CODEC,
                ClientPayloadHandler::handle
        );
    }
}

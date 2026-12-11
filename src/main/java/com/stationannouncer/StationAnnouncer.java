package com.stationannouncer;

import com.stationannouncer.command.AnnounceCommand;
import net.minecraft.block.entity.BlockEntity;
import com.stationannouncer.net.AnnouncerNetworking;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.function.Consumer;

public class StationAnnouncer implements ModInitializer {
    public static final String MOD_ID = "station_announcer";
    public static final Logger LOGGER = LoggerFactory.getLogger("Station Announcer");

    /**
     * Installed by the client entrypoint to open the matching config screen
     * (announcer, control box, or speaker); a no-op on dedicated servers so no
     * client class is ever touched there.
     */
    public static Consumer<BlockEntity> GUI_OPENER = be -> {
    };

    public static Identifier id(String path) {
        return new Identifier(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        ModContent.register();
        // Ramps and stairs in any full block's texture (world material palette).
        com.stationannouncer.material.MaterialBlocks.register();
        // CCTV cameras, monitors and the link tool.
        com.stationannouncer.cctv.Cctv.register();
        // Corner piece for the MTR London Underground addon's ceiling Station Light.
        com.stationannouncer.block.StationLightCornerBlock.register();
        AnnouncerNetworking.registerServerReceivers();
        AnnounceCommand.register();
        if (FabricLoader.getInstance().isDevelopmentEnvironment()) {
            com.stationannouncer.command.RigPlaceCommand.register();
            com.stationannouncer.command.RigPlaceCommand.registerProbe();
        }

        // NYC PIDS blocks need MTR's data and config screens; the module class
        // is only touched when MTR is actually present.
        if (FabricLoader.getInstance().isModLoaded("mtr")) {
            com.stationannouncer.mtr.MtrPids.register();
            com.stationannouncer.mtr.MtrPillars.register();
            com.stationannouncer.mtr.MtrStationDecor.register();
            com.stationannouncer.mtr.EsiKit.register();
            com.stationannouncer.mtraddon.AddonInit.register();
            // Lived-in stations: failing lights, grime, litter, construction props.
            com.stationannouncer.atmosphere.Atmosphere.register();
            LOGGER.info("MTR detected — NYC PIDS, Pillar Creators and station decor enabled");
        }

        // Nudge tool: push any non-full-cube block of ours off the grid, pixel by pixel (block/Nudge).
        com.stationannouncer.block.Nudges.register();
        // Free-form shapes: one block, a painted cross-section in any block's texture (block/shape).
        com.stationannouncer.block.shape.Shapes.register();
        com.stationannouncer.block.combo.Combos.register();
        com.stationannouncer.block.Turns.register();
        // The fare line stands on its floor: turnstiles, HEETs, dividing walls, doors and the trash can settle
        // onto slab floors (block/Snug). The 2x2 HEET tells the Nudge tool its cells (block/Cells).
        for (net.minecraft.block.Block block : net.minecraft.registry.Registries.BLOCK) {
            if (!MOD_ID.equals(net.minecraft.registry.Registries.BLOCK.getId(block).getNamespace())) {
                continue;
            }
            if (block instanceof com.stationannouncer.mtr.TurnstileHeetBlock) {
                com.stationannouncer.block.Cells.register(block, com.stationannouncer.mtr.TurnstileHeetBlock::cells);
            }
            if (block instanceof com.stationannouncer.block.GateSection || block instanceof com.stationannouncer.mtr.TurnstileBaseBlock
                    || block instanceof com.stationannouncer.mtr.TurnstileHeetBlock
                    || block instanceof com.stationannouncer.atmosphere.TrashCanBlock) {
                com.stationannouncer.block.Snug.registerFloor(block);
            }
        }

        // Drop all tracked announcers when a server stops (mainly relevant for
        // singleplayer, where the JVM outlives the integrated server).
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            AnnouncerRegistry.clear();
            AnnouncerNetworking.clearCooldowns();
        });

        LOGGER.info("Station Announcer initialized");
    }
}

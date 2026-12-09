package com.stationannouncer.client.mtr;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtr.SignalBlockEntity;
import com.stationannouncer.mtr.Signals;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactories;

import java.util.function.Consumer;

/** Client side of the trackside signals. One call from {@link MtrPidsClient}. */
@Environment(EnvType.CLIENT)
public final class SignalsClient {
    private SignalsClient() {
    }

    public static void register() {
        BlockEntityRendererFactories.register(Signals.SIGNAL_BLOCK_ENTITY, context -> new SignalRenderer());
        SignalLinkMode.register();
        Consumer<BlockEntity> previous = StationAnnouncer.GUI_OPENER;
        StationAnnouncer.GUI_OPENER = blockEntity -> {
            if (blockEntity instanceof SignalBlockEntity signal) {
                MinecraftClient.getInstance().setScreen(new SignalScreen(signal));
            } else {
                previous.accept(blockEntity);
            }
        };
    }
}

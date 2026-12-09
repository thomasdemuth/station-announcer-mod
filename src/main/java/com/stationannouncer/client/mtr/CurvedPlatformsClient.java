package com.stationannouncer.client.mtr;

import com.stationannouncer.client.material.MaterialClient;
import com.stationannouncer.mtr.CurvedPlatforms;
import net.fabricmc.fabric.api.client.model.loading.v1.ModelLoadingPlugin;

/**
 * Curved platform edges, client side: every state drawn by one
 * {@link com.stationannouncer.client.material.ShapeModel} running
 * {@link CurvedEdgeGeometry}. One call from {@link MtrPidsClient}.
 */
public final class CurvedPlatformsClient {
    private CurvedPlatformsClient() {
    }

    public static void register() {
        com.stationannouncer.mtr.CurvedEdgeItem.PICKER_OPENER = hand -> {
            net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
            if (client.player != null && client.currentScreen == null) {
                client.setScreen(CurvedEdgeScreen.forHand(hand, client.player.getStackInHand(hand)));
            }
        };
        com.stationannouncer.mtr.CurvedPlatformEdgeBlock.BLOCK_EDITOR_OPENER = pos -> {
            net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
            if (client.world != null && client.currentScreen == null) {
                CurvedEdgeScreen screen = CurvedEdgeScreen.forBlock(pos, client.world.getBlockState(pos));
                if (screen != null) {
                    client.setScreen(screen);
                }
            }
        };
        // Platform edge item: the material picker for the item / for a placed edge (sneak-click).
        com.stationannouncer.mtr.PlatformEdgeItem.PICKER_OPENER = hand -> {
            net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
            if (client.player == null || client.currentScreen != null) {
                return;
            }
            net.minecraft.item.ItemStack stack = client.player.getStackInHand(hand);
            client.setScreen(com.stationannouncer.client.material.MaterialPickerScreen.forEdge(stack.getItem(),
                    com.stationannouncer.mtr.PlatformEdgeItem.material(stack), false, (material, run) -> {
                        net.minecraft.network.PacketByteBuf buf = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                        buf.writeByte(hand == net.minecraft.util.Hand.OFF_HAND ? 1 : 0);
                        buf.writeString(material, com.stationannouncer.material.MaterialPalette.MAX_MATERIAL_LENGTH);
                        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(
                                com.stationannouncer.mtr.CurvedEdgeNetworking.EDGE_ITEM_C2S, buf);
                        com.stationannouncer.mtr.PlatformEdgeItem.setMaterial(client.player.getStackInHand(hand), material);
                    }));
        };
        com.stationannouncer.mtr.PlatformEdgeItem.BLOCK_PICKER_OPENER = (pos, current) -> {
            net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
            if (client.player == null || client.currentScreen != null) {
                return;
            }
            client.setScreen(com.stationannouncer.client.material.MaterialPickerScreen.forEdge(
                    com.stationannouncer.mtr.MtrStationDecor.PLATFORM_EDGE.asItem(), current, true, (material, run) -> {
                        net.minecraft.network.PacketByteBuf buf = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                        buf.writeBlockPos(pos);
                        buf.writeString(material, com.stationannouncer.material.MaterialPalette.MAX_MATERIAL_LENGTH);
                        buf.writeBoolean(run);
                        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(
                                com.stationannouncer.mtr.CurvedEdgeNetworking.EDGE_BLOCK_C2S, buf);
                    }));
        };
        // A material edge takes its material's tint (grass, leaves…); concrete has none.
        net.fabricmc.fabric.api.client.rendering.v1.ColorProviderRegistry.BLOCK.register((state, world, pos, tintIndex) -> {
            if (tintIndex < 0 || state == null) {
                return -1;
            }
            int index = com.stationannouncer.mtr.CurvedPlatformEdgeBlock.materialIndex(state);
            if (index < 0) {
                return -1;
            }
            return net.minecraft.client.MinecraftClient.getInstance().getBlockColors().getColor(
                    com.stationannouncer.client.material.ClientMaterialPalette.curvedState(index), world, pos, tintIndex);
        }, CurvedPlatforms.CURVED_PLATFORM_EDGE);
        net.fabricmc.fabric.api.client.rendering.v1.ColorProviderRegistry.BLOCK.register((state, world, pos, tintIndex) -> {
            if (tintIndex < 0 || state == null) {
                return -1;
            }
            return net.minecraft.client.MinecraftClient.getInstance().getBlockColors().getColor(
                    com.stationannouncer.client.material.ClientMaterialPalette.curvedState(
                            state.get(com.stationannouncer.mtr.PlatformEdgeMaterialSlabBlock.MATERIAL)), world, pos, tintIndex);
        }, com.stationannouncer.mtr.MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB);
        ModelLoadingPlugin.register(context -> {
            MaterialClient.registerStates(context, com.stationannouncer.mtr.MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB,
                    new EdgeSlabGeometry(), EdgeSlabGeometry.TEXTURES, "strip");
            MaterialClient.registerStates(context, CurvedPlatforms.CURVED_PLATFORM_EDGE,
                    new CurvedEdgeGeometry(), CurvedEdgeGeometry.TEXTURES, "top");
            // Curved gap fillers: the same edge with the plate's slot (floor 12 px Union
            // Square, 10 px South Ferry — its plate drops as it rolls out); the plate
            // itself is GapFillerRenderer's.
            MaterialClient.registerStates(context, com.stationannouncer.mtr.GapFillers.CURVED_GAP_FILLER,
                    new CurvedEdgeGeometry(12f), CurvedEdgeGeometry.fillerTextures(false), "top");
            MaterialClient.registerStates(context, com.stationannouncer.mtr.GapFillers.CURVED_GAP_FILLER_LOOP,
                    new CurvedEdgeGeometry(10f), CurvedEdgeGeometry.fillerTextures(true), "top");
        });
    }
}

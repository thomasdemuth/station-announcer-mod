package com.stationannouncer.client.render;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Snug;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.model.loading.v1.ModelLoadingPlugin;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.renderer.v1.model.ForwardingBakedModel;
import net.fabricmc.fabric.api.renderer.v1.render.RenderContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.util.ModelIdentifier;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.BlockRenderView;

import java.util.function.Supplier;

/**
 * Draws a {@link Snug} or {@link Nudge nudged} block where its shape is: the block's own baked model, every
 * quad moved by the block's offset while the chunk is meshed. No extra block states,
 * nothing per frame.
 *
 * <p>This is the Fabric renderer API ({@code emitBlockQuads}). Sodium 0.5 only calls
 * it with Indium installed; without Indium the model draws unshifted (and the shape
 * is where the model is not), so {@link #register} warns once on joining a world.</p>
 */
@Environment(EnvType.CLIENT)
public final class SnugModel extends ForwardingBakedModel {
    /** A Snug block; every other wrapped model only moves when the world has nudged blocks. */
    private final boolean snug;

    private SnugModel(BakedModel wrapped, boolean snug) {
        this.wrapped = wrapped;
        this.snug = snug;
    }

    public static void register() {
        ModelLoadingPlugin.register(context -> context.modifyModelAfterBake().register((model, bake) -> {
            Identifier id = bake.id();
            if (model == null || model instanceof SnugModel || !(id instanceof ModelIdentifier modelId)
                    || "inventory".equals(modelId.getVariant())) {
                return model;
            }
            net.minecraft.block.Block block = Registries.BLOCK.get(new Identifier(modelId.getNamespace(), modelId.getPath()));
            if (!wraps(block)) {
                return model;
            }
            return new SnugModel(model, Snug.applies(block));
        }));

        FabricLoader loader = FabricLoader.getInstance();
        if (loader.isModLoaded("sodium") && !loader.isModLoaded("indium")) {
            StationAnnouncer.LOGGER.warn("Sodium without Indium: blocks that slide onto slabs and half walls will draw in the wrong place");
            ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
                if (client.player != null) {
                    client.player.sendMessage(Text.literal(
                            "Station Announcer: install Indium next to Sodium — without it, benches and other blocks on slabs or half walls draw in the wrong place."), false);
                }
            });
        }
    }

    /** Snug blocks, and every block the Nudge tool may move (so mesh and shape always agree). */
    private static boolean wraps(net.minecraft.block.Block block) {
        return Snug.applies(block) || Nudge.eligible(block);
    }

    @Override
    public boolean isVanillaAdapter() {
        return false;
    }

    @Override
    public void emitBlockQuads(BlockRenderView world, BlockState state, BlockPos pos, Supplier<Random> randomSupplier,
                               RenderContext context) {
        it.unimi.dsi.fastutil.longs.Long2LongMap nudges = Nudge.CLIENT;
        if (!snug && nudges == null) {
            // Every non-cube block of the game comes through here: nothing moved, nothing to do.
            super.emitBlockQuads(world, state, pos, randomSupplier, context);
            return;
        }
        Vec3d offset = snug ? Snug.offset(world, pos, state) : Vec3d.ZERO;
        Vec3d nudge = Nudge.offset(nudges, pos, state);
        if (nudge != Vec3d.ZERO) {
            offset = offset == Vec3d.ZERO ? nudge : offset.add(nudge);
        }
        if (offset == Vec3d.ZERO) {
            super.emitBlockQuads(world, state, pos, randomSupplier, context);
            return;
        }
        float dx = (float) offset.x;
        float dy = (float) offset.y;
        float dz = (float) offset.z;
        context.pushTransform(quad -> {
            for (int i = 0; i < 4; i++) {
                quad.pos(i, quad.x(i) + dx, quad.y(i) + dy, quad.z(i) + dz);
            }
            // The face no longer sits on the cell boundary it was culled against.
            quad.cullFace(null);
            return true;
        });
        try {
            super.emitBlockQuads(world, state, pos, randomSupplier, context);
        } finally {
            context.popTransform();
        }
    }
}

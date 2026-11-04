package com.stationannouncer.client.rail;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.render.GhostBlocks;
import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.render.QuadLines;
import com.stationannouncer.rail.RailBlock;
import com.stationannouncer.rail.RailModes;
import com.stationannouncer.rail.RailRun;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.object.builder.v1.client.model.FabricModelPredicateProviderRegistry;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Client side of the rail items: the icon follows the mode (item model
 * predicate {@code station_announcer:rail_mode} = mode / 10, see
 * tools/gen_rail_icons.py), and in Run mode with a start set the run that the
 * next click would lay is drawn as a see-through ghost — the same planner and
 * shaping as the server, so what you see is what gets built.
 */
@Environment(EnvType.CLIENT)
public final class RailClient {
    private static final float ALPHA = 0.7f;
    private static final Direction[] FACES = {Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST, null};

    private static String cacheKey = "";
    private static Map<BlockPos, BlockState> cached = Map.of();

    private RailClient() {
    }

    public static void register() {
        for (Item item : Registries.ITEM) {
            if (item instanceof BlockItem bi && bi.getBlock() instanceof RailBlock rail) {
                FabricModelPredicateProviderRegistry.register(item, StationAnnouncer.id("rail_mode"),
                        (stack, world, entity, seed) -> RailModes.get(stack, rail) / 10f);
            }
        }
        WorldRenderEvents.AFTER_TRANSLUCENT.register(RailClient::render);
    }

    /** The run the next click would lay: start (on the held stack) to the cell under the crosshair. */
    @Nullable
    private static Map<BlockPos, BlockState> preview(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            return null;
        }
        ItemStack stack = client.player.getMainHandStack();
        if (!(stack.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof RailBlock rail)
                || RailModes.get(stack, rail) != RailModes.RUN) {
            return null;
        }
        BlockPos start = RailModes.start(stack, client.world);
        if (start == null || !(client.crosshairTarget instanceof BlockHitResult hit)
                || hit.getType() != HitResult.Type.BLOCK) {
            return null;
        }
        BlockPos end = new ItemPlacementContext(client.player, Hand.MAIN_HAND, stack, hit).getBlockPos();
        double hx = RailModes.hitX(stack), hz = RailModes.hitZ(stack);
        String key = start.asLong() + ":" + end.asLong() + ":" + hx + ":" + hz + ":" + Registries.ITEM.getId(stack.getItem());
        if (!key.equals(cacheKey)) {
            Block block = (Block) rail;
            RailRun.Plan plan = RailRun.plan(client.world, block, start, end, client.player.getHorizontalFacing());
            cached = plan.tooLong() ? Map.of() : RailRun.states(client.world, rail, plan.steps(), RailRun.right(plan, hx, hz));
            cacheKey = key;
        }
        return cached;
    }

    private static void outline(MatrixStack matrices, VertexConsumer lines, BlockPos p, float r, float g, float b) {
        QuadLines.box(matrices.peek().getPositionMatrix(), lines, p.getX() + 0.02, p.getY() + 0.02, p.getZ() + 0.02,
                p.getX() + 0.98, p.getY() + 0.98, p.getZ() + 0.98, 0.012, r, g, b);
    }

    private static void render(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        Map<BlockPos, BlockState> cells = preview(client);
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (cells == null || cells.isEmpty() || consumers == null) {
            return;
        }
        ClientWorld world = client.world;
        Vec3d cam = context.camera().getPos();
        MatrixStack matrices = context.matrixStack();
        RenderLayer layer = RenderLayer.getEntityTranslucent(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
        VertexConsumer ghost = GhostBlocks.faded(consumers.getBuffer(layer), ALPHA, matrices);
        BlockRenderManager brm = client.getBlockRenderManager();
        Random random = Random.create();
        for (Map.Entry<BlockPos, BlockState> e : cells.entrySet()) {
            BlockPos pos = e.getKey();
            BlockState state = e.getValue();
            BakedModel model = brm.getModel(state);
            matrices.push();
            matrices.translate(pos.getX() - cam.x, pos.getY() - cam.y, pos.getZ() - cam.z);
            MatrixStack.Entry entry = matrices.peek();
            for (Direction face : FACES) {
                random.setSeed(42L);
                for (BakedQuad quad : model.getQuads(state, face, random)) {
                    GhostBlocks.quad(world, ghost, entry, state, pos, quad, 0.75f, 0.95f, 1f);
                }
            }
            matrices.pop();
        }
        if (consumers instanceof VertexConsumerProvider.Immediate immediate) {
            immediate.draw(layer);
        }
        // a thin box round the first and last cells, so short runs read too
        BlockPos first = cells.keySet().iterator().next();
        BlockPos last = first;
        for (BlockPos p : cells.keySet()) {
            last = p;
        }
        VertexConsumer lines = consumers.getBuffer(RenderLayer.getDebugQuads());
        matrices.push();
        matrices.translate(-cam.x, -cam.y, -cam.z);
        outline(matrices, lines, first, 0.36f, 0.78f, 0.36f);
        outline(matrices, lines, last, 0.93f, 0.59f, 0.16f);
        matrices.pop();
        if (consumers instanceof VertexConsumerProvider.Immediate immediate) {
            immediate.draw(RenderLayer.getDebugQuads());
        }
    }
}

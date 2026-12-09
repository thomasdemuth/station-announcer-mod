package com.stationannouncer.mtr;

import com.stationannouncer.block.ConcreteFloorBlock;
import com.stationannouncer.material.MaterialPalette;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The straight platform edge's item, with the material ramp's texture controls:
 * <ul>
 *   <li>sneak + right-click a full block → the floor under the strip is that
 *       block (only full blocks); a concrete floor → back to concrete, which
 *       adopts the floor it touches as before;</li>
 *   <li>sneak + right-click a placed edge (straight or curved) → the picker
 *       for that edge (or its whole run);</li>
 *   <li>right-click the air → the picker for the item.</li>
 * </ul>
 * A material edge is placed as a {@link CurvedPlatformEdgeBlock} cut flat — the
 * block that already draws any material under the strip — so a material costs
 * no new block states. Concrete edges stay {@link PlatformEdgeBlock}.
 */
public class PlatformEdgeItem extends BlockItem {
    /** Client hooks (no-ops on a server): the picker for the item in a hand / for a placed edge. */
    public static Consumer<Hand> PICKER_OPENER = hand -> {
    };
    public static BiConsumer<BlockPos, String> BLOCK_PICKER_OPENER = (pos, current) -> {
    };

    public PlatformEdgeItem(Block block, Settings settings) {
        super(block, settings);
    }

    /** "" = concrete. */
    public static String material(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        String material = nbt != null ? nbt.getString(CurvedPlatformEdgeBlock.NBT_MATERIAL) : "";
        return MaterialPalette.parse(material) != null ? material : "";
    }

    public static void setMaterial(ItemStack stack, String material) {
        if (material == null || material.isEmpty()) {
            NbtCompound nbt = stack.getNbt();
            if (nbt != null) {
                nbt.remove(CurvedPlatformEdgeBlock.NBT_MATERIAL);
                if (nbt.isEmpty()) {
                    stack.setNbt(null);
                }
            }
        } else {
            stack.getOrCreateNbt().putString(CurvedPlatformEdgeBlock.NBT_MATERIAL, material);
        }
    }

    static boolean isEdge(BlockState state) {
        return state.getBlock() instanceof PlatformEdgeBlock || state.isOf(CurvedPlatforms.CURVED_PLATFORM_EDGE)
                || state.isOf(MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB);
    }

    /** What an edge's floor is: its material, or "" for concrete. */
    static String floorOf(BlockState state, boolean client) {
        if (state.isOf(CurvedPlatforms.CURVED_PLATFORM_EDGE)) {
            return CurvedPlatformEdgeBlock.materialOf(state, client);
        }
        return state.isOf(MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB)
                ? PlatformEdgeMaterialSlabBlock.materialOf(state, client) : "";
    }

    private boolean isSlab() {
        return getBlock() instanceof PlatformEdgeSlabBlock;
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        PlayerEntity player = context.getPlayer();
        if (player == null || !player.isSneaking()) {
            return super.useOnBlock(context);
        }
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        BlockState clicked = world.getBlockState(pos);
        if (isEdge(clicked)) {
            if (world.isClient) {
                String current = floorOf(clicked, true);
                BLOCK_PICKER_OPENER.accept(pos.toImmutable(), current.isEmpty() ? material(context.getStack()) : current);
            }
            return ActionResult.success(world.isClient);
        }
        if (clicked.getBlock() instanceof ConcreteFloorBlock) {
            setMaterial(context.getStack(), "");
            if (!world.isClient) {
                player.sendMessage(Text.translatable("msg.station_announcer.platform_edge.concrete"), true);
            }
            return ActionResult.success(world.isClient);
        }
        if (!MaterialPalette.isUsable(clicked)) {
            if (!world.isClient) {
                player.sendMessage(Text.translatable("msg.station_announcer.material.not_full_block",
                        clicked.getBlock().getName()), true);
            }
            return ActionResult.FAIL;
        }
        setMaterial(context.getStack(), MaterialPalette.stringify(clicked));
        if (!world.isClient) {
            player.sendMessage(Text.translatable("msg.station_announcer.material.picked",
                    clicked.getBlock().getName()), true);
        }
        return ActionResult.success(world.isClient);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
        if (world.isClient) {
            PICKER_OPENER.accept(hand);
        }
        return TypedActionResult.success(user.getStackInHand(hand), world.isClient);
    }

    /** With a material: a flat curved edge wearing it (strip on), facing the track like the plain edge. */
    @Override
    protected @Nullable BlockState getPlacementState(ItemPlacementContext context) {
        String material = material(context.getStack());
        if (material.isEmpty()) {
            return super.getPlacementState(context);
        }
        if (isSlab()) {
            BlockState slab = PlatformEdgeMaterialSlabBlock.placement(context, material);
            return slab != null && canPlace(context, slab) ? slab : null;
        }
        BlockState state = CurvedCut.withIndex(CurvedPlatforms.CURVED_PLATFORM_EDGE.getDefaultState()
                .with(CurvedPlatformEdgeBlock.TRACK_SIDE, context.getHorizontalPlayerFacing()), CurvedCut.FLAT);
        state = CurvedPlatformEdgeBlock.withSurface(state, context.getWorld(), context.getBlockPos(), material, true,
                context.getPlayer());
        return canPlace(context, state) ? state : null;
    }

    /** A placed edge (straight or curved) wearing {@code material}; its cut and strip kept. */
    static BlockState retextured(BlockState state, World world, BlockPos pos, String material, PlayerEntity player) {
        BlockState curved;
        boolean strip = true;
        if (state.getBlock() instanceof PlatformEdgeSlabBlock || state.isOf(MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB)) {
            // a slab stays a slab: the material slab block, half / facing / water kept
            int index = MaterialPalette.curvedIndexFor(material, world.isClient);
            if (index < 0) {
                return state;
            }
            return MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB.getDefaultState()
                    .with(PlatformEdgeMaterialSlabBlock.TRACK_SIDE, state.get(PlatformEdgeBlock.TRACK_SIDE))
                    .with(PlatformEdgeMaterialSlabBlock.HALF, state.get(PlatformEdgeSlabBlock.HALF))
                    .with(PlatformEdgeMaterialSlabBlock.WATERLOGGED, state.get(PlatformEdgeSlabBlock.WATERLOGGED))
                    .with(PlatformEdgeMaterialSlabBlock.MATERIAL, index);
        }
        if (state.getBlock() instanceof PlatformEdgeBlock) {
            curved = CurvedCut.withIndex(CurvedPlatforms.CURVED_PLATFORM_EDGE.getDefaultState()
                    .with(CurvedPlatformEdgeBlock.TRACK_SIDE, state.get(PlatformEdgeBlock.TRACK_SIDE)), CurvedCut.FLAT);
        } else {
            curved = state;
            strip = CurvedPlatformEdgeBlock.hasStrip(state);
        }
        return CurvedPlatformEdgeBlock.withSurface(curved, world, pos, material, strip, player);
    }

    @Override
    public Text getName(ItemStack stack) {
        String material = material(stack);
        if (material.isEmpty()) {
            return super.getName(stack);
        }
        return Text.translatable(isSlab() ? "item.station_announcer.platform_edge_slab.material"
                : "item.station_announcer.platform_edge.material", MaterialPalette.displayName(material));
    }
}

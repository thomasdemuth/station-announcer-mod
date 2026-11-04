package com.stationannouncer.mtr;

import com.stationannouncer.block.ConcreteFloorBlock;
import com.stationannouncer.material.MaterialBlock;
import com.stationannouncer.material.MaterialPalette;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.IntProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import net.minecraft.world.WorldView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A platform edge that follows a CURVED track: the platform with its edge cut
 * along a straight line through the block, and the yellow tactile strip running
 * along that cut — so a curved platform reads as one smooth curve instead of a
 * staircase of block edges.
 *
 * <p>Frame: authored NORTH = track side (model z = 0), rotated by
 * {@link #TRACK_SIDE}. The cut line runs from depth {@code a} at the block's
 * left end (model x = 0) to depth {@code b} at its right end (x = 16), depths
 * measured from the track face into the block; stored packed in
 * {@link CurvedCut} (values 0..20 = −16..24 px in 2 px steps). A negative depth
 * means the edge line lies in the next cell toward the track: this block is
 * then whole platform, carrying only the part of the 8 px tactile strip that
 * spills over the cell boundary.</p>
 *
 * <p>{@link #SURFACE}: 0..7 = the concrete platform floor (bit 0 joint on the
 * north edge, bit 1 joint on the west edge, bit 2 clean) — adopted from the
 * concrete floor and edges around it, joints from the world position, exactly
 * like {@link PlatformEdgeBlock}; then a material (curved-edge palette index,
 * {@link MaterialPalette#curvedIndexFor}) with or without the strip:
 * 8..11 = index 0..3 with strip, 12..15 = index 0..3 without (the 3.4.24 layout,
 * kept so placed edges keep their look), 16..27 = index 4..15 with strip,
 * 28..39 = index 4..15 without. One combined property, because separate ones
 * would multiply the state count. Every value costs ~1,100 states; without
 * FerriteCore Minecraft keeps ~2–4 KB per state (measured: 16 materials = +161 MB
 * vs 4 = +43 MB). Thomas runs FerriteCore and chose 16 (2026-10-29).</p>
 *
 * <p>Placed by hand it continues the curved (or straight) edge beside it
 * ({@link CurvedEdgeAuto}); sneaking, or with nothing to follow, it takes the
 * shape picked in the item ({@link CurvedEdgeItem}). The MTR brush on a placed
 * one opens the same editor for that block.</p>
 *
 * <p>Implements {@link org.mtr.mod.block.PlatformHelper} like
 * {@link PlatformEdgeBlock}, so MTR trains open their doors against it. Drawn
 * by the client's ShapeModel (JSON cannot cut a block along an arbitrary line);
 * collision follows the cut in 2 px strips.</p>
 */
public class CurvedPlatformEdgeBlock extends Block implements org.mtr.mod.block.PlatformHelper {
    public static final DirectionProperty TRACK_SIDE = Properties.HORIZONTAL_FACING;
    public static final net.minecraft.state.property.EnumProperty<EdgeSurface> SURFACE =
            net.minecraft.state.property.EnumProperty.of("surface", EdgeSurface.class);
    public static final int CONCRETE_SURFACES = 8;
    /** Surface ranges per material index range (see the class comment): first 4 slots, then the rest. */
    private static final int FIRST_SLOTS = 4;
    private static final int FIRST_STRIP = 8, FIRST_PLAIN = 12, REST_STRIP = 16, REST_PLAIN = 28;
    /** Width of the tactile strip behind the cut (px). */
    public static final float STRIP = 8f;
    private static final int STRIPS = 8;

    /** Item NBT: the picked shape (packed cut index), auto mode, strip, material ("" = concrete). */
    public static final String NBT_SHAPE = "EdgeShape";
    public static final String NBT_AUTO = "EdgeAuto";
    public static final String NBT_STRIP = "EdgeStrip";
    public static final String NBT_MATERIAL = "EdgeMaterial";
    public static final int AUTO_BEND = 0;
    public static final int AUTO_STRAIGHT = 1;

    /** Client hook: open the editor for a placed block (brush). No-op on a server. */
    public static Consumer<BlockPos> BLOCK_EDITOR_OPENER = pos -> {
    };

    /** [facing][cut a][cut b]. */
    private final VoxelShape[][][] shapes = new VoxelShape[4][21][21];

    public CurvedPlatformEdgeBlock(Settings settings) {
        super(settings);
        setDefaultState(CurvedCut.withIndex(getDefaultState().with(TRACK_SIDE, Direction.NORTH), CurvedCut.FLAT)
                .with(SURFACE, EdgeSurface.S0));
        for (Direction side : Direction.Type.HORIZONTAL) {
            for (int a = 0; a <= 20; a++) {
                for (int b = 0; b <= 20; b++) {
                    shapes[side.getHorizontal()][a][b] = buildShape(side, depthPx(a), depthPx(b));
                }
            }
        }
    }

    /** Stored cut value → depth in px from the track face (negative = in front of the block). */
    public static float depthPx(int cut) {
        return (cut - 8) * 2f;
    }

    /** Depth (px) → stored cut value, clamped. */
    public static int cutFor(float depthPx) {
        return Math.max(0, Math.min(20, Math.round(depthPx / 2f) + 8));
    }

    /** The body behind the cut, in 2 px strips (shared with {@link CurvedGapFillerBlock}). */
    static VoxelShape buildShape(Direction side, float da, float db) {
        VoxelShape shape = VoxelShapes.empty();
        for (int i = 0; i < STRIPS; i++) {
            float x0 = 16f * i / STRIPS;
            float x1 = 16f * (i + 1) / STRIPS;
            float mid = (x0 + x1) / 2f;
            float depth = Math.max(0f, da + (db - da) * mid / 16f);
            if (depth >= 15.99f) {
                continue;
            }
            shape = VoxelShapes.union(shape, GapFillerBlock.rotated(side, x0, 0, depth, x1, 16, 16));
        }
        return shape.isEmpty() ? VoxelShapes.cuboid(0.4, 0, 0.4, 0.6, 0.1, 0.6) : shape.simplify();
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(TRACK_SIDE, CurvedCut.CUT_HI, CurvedCut.CUT_LO, SURFACE);
    }

    // ------------------------------------------------------------- surface

    /** The surface value 0..39. */
    public static int surface(BlockState state) {
        return state.get(SURFACE).ordinal();
    }

    public static BlockState withSurface(BlockState state, int surface) {
        return state.with(SURFACE, EdgeSurface.of(surface));
    }

    public static boolean isConcrete(BlockState state) {
        return surface(state) < CONCRETE_SURFACES;
    }

    public static boolean hasStrip(BlockState state) {
        int s = surface(state);
        return s < FIRST_PLAIN || (s >= REST_STRIP && s < REST_PLAIN);
    }

    /** Curved-edge palette index (−1 = concrete). */
    public static int materialIndex(BlockState state) {
        int s = surface(state);
        if (s < CONCRETE_SURFACES) {
            return -1;
        }
        if (s < FIRST_PLAIN) {
            return s - FIRST_STRIP;
        }
        if (s < REST_STRIP) {
            return s - FIRST_PLAIN;
        }
        return FIRST_SLOTS + (s < REST_PLAIN ? s - REST_STRIP : s - REST_PLAIN);
    }

    public static int concreteSurface(boolean jointNorth, boolean jointWest, boolean clean) {
        return (jointNorth ? 1 : 0) | (jointWest ? 2 : 0) | (clean ? 4 : 0);
    }

    public static int materialSurface(int index, boolean strip) {
        int i = Math.max(0, Math.min(MaterialPalette.CURVED_SLOTS - 1, index));
        if (i < FIRST_SLOTS) {
            return (strip ? FIRST_STRIP : FIRST_PLAIN) + i;
        }
        return (strip ? REST_STRIP : REST_PLAIN) + i - FIRST_SLOTS;
    }

    /** The material string of a state ("" = concrete), on the side {@code client} says. */
    public static String materialOf(BlockState state, boolean client) {
        int index = materialIndex(state);
        return index < 0 ? "" : MaterialPalette.curvedMaterialAt(index, client);
    }

    /**
     * Concrete: copy pitch + palette from a concrete floor or straight edge nearby
     * (adjacent first, then up to 4 blocks out — curved neighbours carry no pitch),
     * the clean flag from a curved neighbour, and set the joints for {@code pos}.
     */
    static BlockState adoptConcrete(BlockState state, WorldView world, BlockPos pos) {
        int pitch = -1;
        Boolean clean = null;
        for (int r = 1; r <= 4 && pitch < 0; r++) {
            for (int dx = -r; dx <= r && pitch < 0; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    BlockState s = world.getBlockState(pos.add(dx, 0, dz));
                    if (s.getBlock() instanceof ConcreteFloorBlock floor) {
                        pitch = floor.slabBlocks();
                        clean = floor.isClean();
                        break;
                    }
                    if (s.getBlock() instanceof PlatformEdgeBlock) {
                        pitch = s.get(PlatformEdgeBlock.SLAB);
                        clean = s.get(PlatformEdgeBlock.CLEAN);
                        break;
                    }
                    if (clean == null && r == 1 && s.getBlock() instanceof CurvedPlatformEdgeBlock && isConcrete(s)) {
                        clean = (surface(s) & 4) != 0;
                    }
                }
            }
        }
        if (pitch < 0) {
            // Nothing to measure from: keep this block's own joints (or none).
            int s = surface(state);
            boolean c = clean != null ? clean : (s & 4) != 0;
            return withSurface(state, (s & 3) | (c ? 4 : 0));
        }
        return withSurface(state, concreteSurface(Math.floorMod(pos.getZ(), pitch) == 0,
                Math.floorMod(pos.getX(), pitch) == 0, clean != null && clean));
    }

    // ------------------------------------------------------------ placement

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        NbtCompound nbt = context.getStack().getNbt();
        int picked = nbt != null && nbt.contains(NBT_SHAPE) ? nbt.getInt(NBT_SHAPE) : CurvedCut.FLAT;
        int auto = nbt != null ? nbt.getInt(NBT_AUTO) : AUTO_BEND;
        boolean strip = nbt == null || !nbt.contains(NBT_STRIP) || nbt.getBoolean(NBT_STRIP);
        String material = nbt != null ? nbt.getString(NBT_MATERIAL) : "";

        BlockState state = getDefaultState().with(TRACK_SIDE, context.getHorizontalPlayerFacing());
        state = CurvedCut.withIndex(state, picked);
        boolean sneaking = context.getPlayer() != null && context.getPlayer().isSneaking();
        if (!sneaking) {
            CurvedEdgeAuto.Result result = CurvedEdgeAuto.continueAt(world, pos, auto == AUTO_STRAIGHT);
            if (result != null) {
                state = CurvedCut.withIndex(state.with(TRACK_SIDE, result.facing()), result.index());
            }
        }
        return withSurface(state, world, pos, material, strip, context.getPlayer());
    }

    /** The surface for a placement / edit: a material (palette index) or adopted concrete. */
    static BlockState withSurface(BlockState state, World world, BlockPos pos, String material, boolean strip,
                                  PlayerEntity player) {
        if (material != null && !material.isEmpty()) {
            int index = MaterialPalette.curvedIndexFor(material, world.isClient);
            if (index >= 0) {
                return withSurface(state, materialSurface(index, strip));
            }
            if (!world.isClient && player != null) {
                player.sendMessage(Text.translatable("msg.station_announcer.curved_edge.palette_full",
                        MaterialPalette.CURVED_SLOTS), true);
            }
        }
        return adoptConcrete(withSurface(state, 0), world, pos);
    }

    /** /fill, /setblock, pastes: fix up concrete joints the way the floors do. */
    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        if (world.isClient || !isConcrete(state)) {
            return;
        }
        BlockState wanted = adoptConcrete(state, world, pos);
        if (wanted != state) {
            world.setBlockState(pos, wanted, Block.NOTIFY_LISTENERS);
        }
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (direction.getAxis().isHorizontal() && isConcrete(state)
                && (neighborState.getBlock() instanceof ConcreteFloorBlock
                || neighborState.getBlock() instanceof PlatformEdgeBlock)) {
            return adoptConcrete(state, world, pos);
        }
        return state;
    }

    // ------------------------------------------------------------ interaction

    /** The MTR brush opens the editor for this block. */
    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!MaterialBlock.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (world.isClient) {
            BLOCK_EDITOR_OPENER.accept(pos.toImmutable());
        }
        return ActionResult.success(world.isClient);
    }

    // ------------------------------------------------------------ drops

    /** The item form carrying this block's material and strip (the shape is the item's own pick). */
    public ItemStack stackFor(BlockState state, boolean client) {
        ItemStack stack = new ItemStack(this);
        String material = materialOf(state, client);
        if (!material.isEmpty()) {
            stack.getOrCreateNbt().putString(NBT_MATERIAL, material);
        }
        if (!hasStrip(state)) {
            stack.getOrCreateNbt().putBoolean(NBT_STRIP, false);
        }
        return stack;
    }

    @Override
    public List<ItemStack> getDroppedStacks(BlockState state, LootContextParameterSet.Builder builder) {
        List<ItemStack> drops = super.getDroppedStacks(state, builder);
        if (isConcrete(state) && hasStrip(state)) {
            return drops;
        }
        List<ItemStack> out = new ArrayList<>(drops.size());
        for (ItemStack drop : drops) {
            if (drop.isOf(asItem())) {
                ItemStack withData = stackFor(state, false);
                withData.setCount(drop.getCount());
                out.add(withData);
            } else {
                out.add(drop);
            }
        }
        return out;
    }

    @Override
    public ItemStack getPickStack(WorldView world, BlockPos pos, BlockState state) {
        return stackFor(state, world.isClient());
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return shapes[state.get(TRACK_SIDE).getHorizontal()][CurvedCut.a(state)][CurvedCut.b(state)];
    }

    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        com.stationannouncer.material.MaterialBlocks.clientRemesh(world, pos);
        return super.onBreak(world, pos, state, player);
    }
}

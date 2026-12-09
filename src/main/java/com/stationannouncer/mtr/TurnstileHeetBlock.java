package com.stationannouncer.mtr;

import com.stationannouncer.block.FacingDecorBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * High Entrance/Exit Turnstile (v2, 2026-09-06; refit 2026-10-29): the
 * stainless full-height "iron maiden" as a 2 wide x 1 deep x 2 tall
 * multiblock, and NOTHING of it leaves that 2 x 2 box (rotor sweep included).
 * The LANE cell (placed block) holds the curved perforated cage the rider
 * slides along and the rotor spindle (hub at x 12, z 8 in the north frame);
 * the COMB cell on the rider's right holds the frame post, the fixed comb
 * bars the rotor wings interleave with, and the indicator pylon. The canopy
 * (y 29..32 of the group, a rider walks under it) spans both upper cells.
 * The three-wing curved-bar rotor is drawn by {@code TurnstileRenderer} from
 * the lane_lower cell's block entity. Models: tools/gen_turnstile_assets.py.
 *
 * <p>Two variants, same placement (look the way riders ENTER):
 * <ul>
 *   <li>two-way ({@code turnstile_heet}): MTR decides entry vs exit from the
 *       travel record, the rotor turns whichever way the rider goes;</li>
 *   <li>exit only ({@code turnstile_heet_exit}): like MTR's ticket barriers it
 *       passes riders ONE way only — out (against FACING), charged as an exit.
 *       From the unpaid side it stays locked and shows STOP, no fare taken.</li>
 * </ul>
 *
 * <p>Locked, both lane cells carry a barrier wall across the passage; on
 * MTR's approval {@link #OPEN} drops it and the rotor turns 120 degrees in
 * the rider's direction.
 */
public class TurnstileHeetBlock extends Block implements BlockEntityProvider, FareLane.Host {
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<Part> PART = EnumProperty.of("part", Part.class);
    public static final BooleanProperty OPEN = TurnstileBlock.OPEN;
    public static final EnumProperty<TurnstileBlock.Indicator> INDICATOR = TurnstileBlock.INDICATOR;

    public enum Part implements StringIdentifiable {
        LANE_LOWER, LANE_UPPER, COMB_LOWER, COMB_UPPER;

        @Override
        public String asString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        boolean lane() {
            return this == LANE_LOWER || this == LANE_UPPER;
        }

        boolean lower() {
            return this == LANE_LOWER || this == COMB_LOWER;
        }
    }

    private final boolean allowEntry;
    // [open][facing.getHorizontal()]
    private final VoxelShape[][] laneCollision = new VoxelShape[2][];
    private final VoxelShape[] laneLowerOutline;
    private final VoxelShape[] laneUpperOutline;
    private final VoxelShape[] combLower;
    private final VoxelShape[] combUpper;

    public TurnstileHeetBlock(Settings settings) {
        this(settings, true);
    }

    /** {@code allowEntry = false}: the exit-only variant (riders pass out, never in). */
    public TurnstileHeetBlock(Settings settings, boolean allowEntry) {
        super(settings);
        this.allowEntry = allowEntry;
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH).with(PART, Part.LANE_LOWER)
                .with(OPEN, false).with(INDICATOR, TurnstileBlock.Indicator.OFF));
        // Shapes in each cell's OWN coordinates (north frame). Group layout:
        // cage x 2.8..7.1, spindle at (12, 8), comb cell = group x 16..32,
        // canopy group y 29..32 (= upper cells' y 13..16).
        VoxelShape wall = createCuboidShape(0, 0, 7, 16, 16, 9);
        laneCollision[0] = rotations(wall);
        laneCollision[1] = rotations(VoxelShapes.empty());
        VoxelShape cage = createCuboidShape(2.6, 0, 0.2, 7.4, 16, 15.8);
        VoxelShape spindle = createCuboidShape(10.4, 0, 6.4, 13.6, 16, 9.6);
        laneLowerOutline = rotations(VoxelShapes.union(cage, spindle).simplify());
        laneUpperOutline = rotations(VoxelShapes.union(
                createCuboidShape(2.6, 0, 0.2, 7.4, 13, 15.8),
                createCuboidShape(10.4, 0, 6.4, 13.6, 13, 9.6),
                createCuboidShape(2.7, 13, 0.15, 16, 16, 15.85)).simplify());
        // comb cell: bars x 0..13, post x 13..15, pylon housing x 12..16 z 6..10 (all inside the wall)
        combLower = rotations(createCuboidShape(0, 0, 6, 16, 16, 10));
        combUpper = rotations(VoxelShapes.union(
                createCuboidShape(0, 0, 6, 16, 13, 10),
                createCuboidShape(0, 13, 0.15, 16, 16, 15.85)).simplify());
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, PART, OPEN, INDICATOR);
    }

    static VoxelShape[] rotations(VoxelShape north) {
        VoxelShape east = FacingDecorBlock.rotateClockwise(north);
        VoxelShape south = FacingDecorBlock.rotateClockwise(east);
        VoxelShape west = FacingDecorBlock.rotateClockwise(south);
        return new VoxelShape[]{south, west, north, east};
    }

    private static VoxelShape rotated(VoxelShape[] shapes, BlockState state) {
        return shapes[state.get(FACING).getHorizontal()];
    }

    // ------------------------------------------------------------- layout --

    /** Comb cell is on the rider's right. */
    private static Direction toComb(BlockState state) {
        return state.get(FACING).rotateYClockwise();
    }

    /** The lane_lower (data) cell of the group this cell belongs to. */
    public static BlockPos lanePos(BlockState state, BlockPos pos) {
        Part part = state.get(PART);
        BlockPos p = part.lane() ? pos : pos.offset(toComb(state).getOpposite());
        return part.lower() ? p : p.down();
    }

    /** All four cells of the group {@code state} at {@code pos} belongs to (for {@code block/Cells}). */
    public static java.util.List<BlockPos> cells(BlockState state, BlockPos pos) {
        BlockPos lane = lanePos(state, pos);
        return java.util.List.of(lane, cellPos(state, lane, Part.LANE_UPPER), cellPos(state, lane, Part.COMB_LOWER),
                cellPos(state, lane, Part.COMB_UPPER));
    }

    private static BlockPos cellPos(BlockState state, BlockPos lane, Part part) {
        BlockPos p = part.lane() ? lane : lane.offset(toComb(state));
        return part.lower() ? p : p.up();
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        BlockPos pos = context.getBlockPos();
        World world = context.getWorld();
        BlockState state = getDefaultState().with(FACING, context.getHorizontalPlayerFacing());
        if (pos.getY() >= world.getTopY() - 1) {
            return null;
        }
        for (Part part : new Part[]{Part.LANE_UPPER, Part.COMB_LOWER, Part.COMB_UPPER}) {
            if (!world.getBlockState(cellPos(state, pos, part)).isReplaceable()) {
                return null;
            }
        }
        return state;
    }

    @Override
    public void onPlaced(World world, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack itemStack) {
        super.onPlaced(world, pos, state, placer, itemStack);
        for (Part part : new Part[]{Part.LANE_UPPER, Part.COMB_LOWER, Part.COMB_UPPER}) {
            world.setBlockState(cellPos(state, pos, part), state.with(PART, part), Block.NOTIFY_ALL);
        }
    }

    /** Removing any cell takes the whole group (loot is gated on lane_lower). */
    @Override
    public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        if (!newState.isOf(this)) {
            BlockPos lane = lanePos(state, pos);
            for (Part part : Part.values()) {
                BlockPos cell = cellPos(state, lane, part);
                BlockState other = world.getBlockState(cell);
                if (!cell.equals(pos) && other.isOf(this) && other.get(PART) == part
                        && other.get(FACING) == state.get(FACING)) {
                    world.breakBlock(cell, true);
                }
            }
        }
        super.onStateReplaced(state, world, pos, newState, moved);
    }

    /** Creative players get no drop: pull the data cell first, silently. */
    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        if (!world.isClient && player.isCreative()) {
            BlockPos lane = lanePos(state, pos);
            BlockState laneState = world.getBlockState(lane);
            if (!lane.equals(pos) && laneState.isOf(this)) {
                world.setBlockState(lane, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL | Block.SKIP_DROPS);
            }
        }
        return super.onBreak(world, pos, state, player);
    }

    // ------------------------------------------------------------- shapes --

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return switch (state.get(PART)) {
            case LANE_LOWER -> rotated(laneLowerOutline, state);
            case LANE_UPPER -> rotated(laneUpperOutline, state);
            case COMB_LOWER -> rotated(combLower, state);
            case COMB_UPPER -> rotated(combUpper, state);
        };
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return switch (state.get(PART)) {
            case LANE_LOWER, LANE_UPPER -> rotated(laneCollision[state.get(OPEN) ? 1 : 0], state);
            case COMB_LOWER -> rotated(combLower, state);
            case COMB_UPPER -> rotated(combUpper, state);
        };
    }

    // ------------------------------------------------------ block entity --

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return state.get(PART) == Part.LANE_LOWER ? new TurnstileBlockEntity(pos, state) : null;
    }

    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(World world, BlockState state, BlockEntityType<T> type) {
        if (world.isClient || state.get(PART) != Part.LANE_LOWER || type != MtrStationDecor.TURNSTILE_BLOCK_ENTITY) {
            return null;
        }
        return (w, p, s, be) -> FareLane.tickLock(this, w, p, s, (TurnstileBlockEntity) be);
    }

    // --------------------------------------------------------------- fare --

    @Override
    public void onEntityCollision(BlockState state, World world, BlockPos pos, Entity entity) {
        if (world.isClient || !state.get(PART).lane() || !(entity instanceof PlayerEntity)) {
            return;
        }
        BlockPos lane = lanePos(state, pos);
        BlockState laneState = state.get(PART) == Part.LANE_LOWER ? state : world.getBlockState(lane);
        if (!laneState.isOf(this) || !(world.getBlockEntity(lane) instanceof TurnstileBlockEntity be)) {
            return;
        }
        FareLane.onRiderInLane(this, laneState, world, lane, entity, be);
    }

    @Override
    public boolean allowEntry() {
        return allowEntry;
    }

    /** Exit only: riders may only go out (against FACING, dir -1). */
    @Override
    public boolean allowsTravel(int dir) {
        return allowEntry || dir < 0;
    }

    @Override
    public Direction facing(BlockState state) {
        return state.get(FACING);
    }

    @Override
    public Vec3d barrierCentre(BlockState state, BlockPos pos) {
        return Vec3d.ofCenter(pos);
    }

    @Override
    public double barrierHalfWidth() {
        return 0.5;
    }

    @Override
    public boolean isOpen(BlockState state) {
        return state.get(OPEN);
    }

    @Override
    public void setOpen(World world, BlockPos pos, BlockState state, boolean open) {
        BlockPos lane = lanePos(state, pos);
        for (Part part : new Part[]{Part.LANE_LOWER, Part.LANE_UPPER}) {
            BlockPos cell = cellPos(state, lane, part);
            BlockState s = world.getBlockState(cell);
            if (s.isOf(this) && s.get(OPEN) != open) {
                world.setBlockState(cell, s.with(OPEN, open), Block.NOTIFY_ALL);
            }
        }
    }

    @Override
    public void setIndicator(World world, BlockPos pos, TurnstileBlock.Indicator indicator, int clearTicks) {
        BlockState state = world.getBlockState(pos);
        if (!state.isOf(this)) {
            return;
        }
        BlockPos cell = cellPos(state, lanePos(state, pos), Part.COMB_UPPER);
        BlockState comb = world.getBlockState(cell);
        if (comb.isOf(this) && comb.get(PART) == Part.COMB_UPPER) {
            world.setBlockState(cell, comb.with(INDICATOR, indicator));
            TurnstileBlock.rememberDeadline(cell, world.getTime() + clearTicks);
            world.scheduleBlockTick(cell, this, clearTicks);
        }
    }

    @Override
    public void scheduledTick(BlockState state, ServerWorld world, BlockPos pos, Random random) {
        TurnstileBlock.clearIndicatorTick(state, world, pos);
    }

    // A full-height rotor really does clunk: the barrier sound in both directions.
    @Override
    public org.mtr.mapping.holder.SoundEvent entrySound() {
        return org.mtr.mod.SoundEvents.TICKET_BARRIER.get();
    }

    @Override
    public org.mtr.mapping.holder.SoundEvent entrySoundConcessionary() {
        return org.mtr.mod.SoundEvents.TICKET_BARRIER_CONCESSIONARY.get();
    }

    @Override
    public org.mtr.mapping.holder.SoundEvent exitSound() {
        return org.mtr.mod.SoundEvents.TICKET_BARRIER.get();
    }

    @Override
    public org.mtr.mapping.holder.SoundEvent exitSoundConcessionary() {
        return org.mtr.mod.SoundEvents.TICKET_BARRIER_CONCESSIONARY.get();
    }
}

package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * Canopy light strip: hung under a roof cell, runs along FACING's axis and
 * joins the next light on that axis ({@link #FRONT} toward facing,
 * {@link #BACK} away) into one continuous fixture - end caps only at the
 * ends of a run. Has the {@link NightLamp} always-on / night-only switch
 * (a click switches the whole run).
 */
public class ElRoofLightBlock extends FacingDecorBlock implements NightLamp.Host {
    public static final BooleanProperty FRONT = BooleanProperty.of("front");
    public static final BooleanProperty BACK = BooleanProperty.of("back");

    public ElRoofLightBlock(Settings settings, VoxelShape northShape) {
        super(settings, northShape);
        setDefaultState(getDefaultState().with(FRONT, false).with(BACK, false)
                .with(NightLamp.NIGHT_ONLY, false).with(NightLamp.LIT, true));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(FRONT, BACK, NightLamp.NIGHT_ONLY, NightLamp.LIT);
    }

    private boolean joins(WorldAccess world, BlockPos pos, Direction.Axis axis) {
        BlockState other = world.getBlockState(pos);
        return other.isOf(this) && other.get(FACING).getAxis() == axis;
    }

    private BlockState withConnections(BlockState state, WorldAccess world, BlockPos pos) {
        Direction facing = state.get(FACING);
        return state.with(FRONT, joins(world, pos.offset(facing), facing.getAxis()))
                .with(BACK, joins(world, pos.offset(facing.getOpposite()), facing.getAxis()));
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        BlockState state = super.getPlacementState(context);
        return state == null ? null
                : NightLamp.placed(withConnections(state, context.getWorld(), context.getBlockPos()),
                context.getWorld(), context.getBlockPos());
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return withConnections(state, world, pos);
    }

    /** /fill, pastes and creator tools never call getPlacementState: settle from the neighbours. */
    @Override
    public void onBlockAdded(BlockState state, net.minecraft.world.World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        com.stationannouncer.block.SelfSettle.settle(state, world, pos, Direction.DOWN);
        if (!oldState.isOf(this)) {
            NightLamp.added(state, world, pos);
        }
    }

    @Override
    public void scheduledTick(BlockState state, net.minecraft.server.world.ServerWorld world, BlockPos pos,
                              net.minecraft.util.math.random.Random random) {
        NightLamp.tick(state, world, pos);
    }

    @Override
    public net.minecraft.util.ActionResult onUse(BlockState state, net.minecraft.world.World world, BlockPos pos,
                                                 net.minecraft.entity.player.PlayerEntity player,
                                                 net.minecraft.util.Hand hand, net.minecraft.util.hit.BlockHitResult hit) {
        return NightLamp.use(state, world, pos, player, hand);
    }

    /** The whole connected strip switches together. */
    @Override
    public Iterable<BlockPos> group(net.minecraft.world.World world, BlockPos pos, BlockState state) {
        java.util.List<BlockPos> run = new java.util.ArrayList<>();
        run.add(pos);
        Direction facing = state.get(FACING);
        for (Direction dir : new Direction[]{facing, facing.getOpposite()}) {
            BlockPos p = pos.offset(dir);
            for (int i = 0; i < 64 && joins(world, p, facing.getAxis()); i++, p = p.offset(dir)) {
                run.add(p);
            }
        }
        return run;
    }
}

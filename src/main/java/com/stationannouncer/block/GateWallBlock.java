package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.WorldAccess;

/**
 * A fare-control dividing wall: the black ironwork that fences off a mezzanine.
 *
 * <p>Two variants share this class and differ only in texture — the ornate
 * scrollwork panel and the flat woven grille — and they are deliberately built
 * on the same frame, with posts at the block edges and rails at matching
 * heights, so a run of one can meet a run of the other and the ironwork lines
 * up across the joint.</p>
 *
 * <p>Height is however many you stack. {@link #UP} and {@link #DOWN} record
 * whether the run continues, which is all the model needs to know: a cell with
 * nothing above draws the capping rail, and one with nothing below draws the
 * kick rail. Panels in the middle of a run draw neither, so a tall wall reads
 * as one continuous screen rather than a stack of framed panels.</p>
 *
 * <p>Any gate wall connects to any other, whichever pattern and whichever way
 * it faces — that is what lets a scrollwork section run into a grille section
 * without a seam.</p>
 */
public class GateWallBlock extends Block implements GateSection {
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final BooleanProperty UP = Properties.UP;
    public static final BooleanProperty DOWN = Properties.DOWN;
    /**
     * Whether the run continues sideways. Needed for SHARED POSTS: every
     * section draws a post on its left edge, and only the right-hand end of a
     * run draws a closing one, so a joint shows exactly one post instead of two
     * uprights jammed together.
     */
    public static final BooleanProperty LEFT = BooleanProperty.of("left");
    public static final BooleanProperty RIGHT = BooleanProperty.of("right");
    /**
     * Whether this cell carries an upright.
     *
     * <p>The bar fence wants one every block — the post IS part of the bar
     * rhythm. The grille does not: a post every block chopped the mesh into
     * one-block panels, so it posts only every {@link #postEvery} blocks and
     * the mesh runs unbroken between them.</p>
     */
    public static final BooleanProperty POST = BooleanProperty.of("post");

    /**
     * Where the run TURNS (fence logic, 2026-08-18). A cell with a
     * perpendicular gate section against its front or back stops being a flat
     * panel and becomes half-arms meeting at a square centre post - the way a
     * fence corners - so an L of dividing walls shows a real corner instead of
     * two closing posts standing half a block apart.
     *
     * <p>FRONT is toward {@link #FACING}, BACK away from it, BOTH is the
     * four-way cross (perpendicular sections on both sides). Straight cells
     * are {@code NONE} and render exactly as they always have; values saved
     * before BOTH existed stay valid.</p>
     *
     * <p>In a corner cell {@link #LEFT}/{@link #RIGHT} say which run arms
     * exist and no boundary post is drawn. In a straight cell the model reads
     * {@link #POST} (draw the post on the left edge) and {@link #RIGHT}
     * (false = draw the post on the right edge); see {@link GateSection} for
     * who owns a shared post.</p>
     */
    public static final EnumProperty<Bend> BEND = EnumProperty.of("bend", Bend.class);

    public enum Bend implements StringIdentifiable {
        NONE, FRONT, BACK, BOTH;

        public boolean front() {
            return this == FRONT || this == BOTH;
        }

        public boolean back() {
            return this == BACK || this == BOTH;
        }

        @Override
        public String asString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** Depth of the panel, in model pixels either side of the block centre. */
    private static final double HALF_THICKNESS = 2.0;

    private final VoxelShape[] outlines = new VoxelShape[Direction.values().length];
    /** L-shaped outlines for corner cells, [facing][bend ordinal]. */
    private final VoxelShape[][] bendOutlines = new VoxelShape[Direction.values().length][Bend.values().length];

    /** How many blocks of infill may run between uprights. */
    private final int postEvery;

    public GateWallBlock(Settings settings, int postEvery) {
        super(settings);
        this.postEvery = Math.max(1, postEvery);
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH)
                .with(UP, false).with(DOWN, false).with(LEFT, false).with(RIGHT, false)
                .with(POST, true).with(BEND, Bend.NONE));
        for (Direction facing : Direction.values()) {
            VoxelShape run = facing.getAxis() == Direction.Axis.X
                    ? createCuboidShape(8 - HALF_THICKNESS, 0, 0, 8 + HALF_THICKNESS, 16, 16)
                    : createCuboidShape(0, 0, 8 - HALF_THICKNESS, 16, 16, 8 + HALF_THICKNESS);
            outlines[facing.ordinal()] = run;
            bendOutlines[facing.ordinal()][Bend.NONE.ordinal()] = run;
            if (facing.getAxis().isHorizontal()) {
                VoxelShape front = arm(facing);
                VoxelShape back = arm(facing.getOpposite());
                bendOutlines[facing.ordinal()][Bend.FRONT.ordinal()] = VoxelShapes.union(run, front).simplify();
                bendOutlines[facing.ordinal()][Bend.BACK.ordinal()] = VoxelShapes.union(run, back).simplify();
                bendOutlines[facing.ordinal()][Bend.BOTH.ordinal()] = VoxelShapes.union(run, front, back).simplify();
            } else {
                for (Bend bend : Bend.values()) {
                    bendOutlines[facing.ordinal()][bend.ordinal()] = run;
                }
            }
        }
    }

    /** The perpendicular half-arm: centre out to the block edge in {@code arm}. */
    private static VoxelShape arm(Direction arm) {
        double x0 = arm == Direction.WEST ? 0 : 8 - HALF_THICKNESS;
        double x1 = arm == Direction.EAST ? 16 : 8 + HALF_THICKNESS;
        double z0 = arm == Direction.NORTH ? 0 : 8 - HALF_THICKNESS;
        double z1 = arm == Direction.SOUTH ? 16 : 8 + HALF_THICKNESS;
        return createCuboidShape(x0, 0, z0, x1, 16, z1);
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, UP, DOWN, LEFT, RIGHT, POST, BEND);
    }

    /**
     * Any section joins any other on the same axis - bars to grille to door,
     * whichever way each faces - so a run can change pattern or take a doorway
     * without breaking.
     */
    private BlockState withNeighbours(BlockState state, WorldAccess world, BlockPos pos) {
        Direction facing = state.get(FACING);
        Direction right = facing.rotateYClockwise();
        Direction left = right.getOpposite();
        // How far along the run this cell sits, so uprights land on a regular
        // spacing rather than wherever a block happens to have been placed.
        int distance = 0;
        BlockPos scan = pos;
        while (distance < 48 && GateSection.joins(world.getBlockState(scan.offset(left)), facing)) {
            scan = scan.offset(left);
            distance++;
        }
        // Fence corners: a perpendicular gate section against the front or
        // back turns this cell into arms about a centre post.
        boolean front = perpendicular(world.getBlockState(pos.offset(facing)), facing);
        boolean back = perpendicular(world.getBlockState(pos.offset(facing.getOpposite())), facing);
        Bend bend = front ? (back ? Bend.BOTH : Bend.FRONT) : back ? Bend.BACK : Bend.NONE;

        BlockState leftState = world.getBlockState(pos.offset(left));
        BlockState rightState = world.getBlockState(pos.offset(right));
        boolean drawLeft = drawsPost(facing, left, leftState, distance % postEvery == 0);
        boolean drawRight = drawsPost(facing, right, rightState, (distance + 1) % postEvery == 0);
        // A corner cell's RIGHT is "the run arm exists"; a straight cell's is
        // "no post on my right edge" (the two agree for every run laid before
        // sections of opposite facing could join).
        boolean rightFlag = bend == Bend.NONE ? !drawRight : runContinues(rightState, facing, right);
        return state.with(UP, GateSection.joins(world.getBlockState(pos.up()), facing))
                .with(DOWN, GateSection.joins(world.getBlockState(pos.down()), facing))
                .with(LEFT, runContinues(leftState, facing, left))
                .with(RIGHT, rightFlag)
                .with(POST, drawLeft)
                .with(BEND, bend);
    }

    /**
     * Whether a straight cell draws the post on its edge toward {@code toward}.
     * {@code spaced} is whether the post spacing puts an upright there.
     */
    private boolean drawsPost(Direction facing, Direction toward, BlockState neighbour, boolean spaced) {
        if (cornerArmReaches(neighbour, facing, toward)
                || (GateSection.joins(neighbour, facing) && neighbour.getBlock() instanceof GateWallBlock
                        && neighbour.get(BEND) != Bend.NONE)) {
            // Against a corner cell (which draws no boundary posts itself):
            // the bar fence keeps its upright rhythm, the grille lets the mesh
            // run on into the corner post. Same on every side of the corner.
            return postEvery == 1;
        }
        if (!GateSection.joins(neighbour, facing)) {
            return true; // the end of the run is always closed
        }
        if (!GateSection.ownsPost(false, facing, toward, neighbour)) {
            return false;
        }
        // The free end of a track gate's leaf always gets its latch post.
        return neighbour.getBlock() instanceof TrackWarningGateBlock || spaced;
    }

    /** A gate section whose panel runs across ours - what makes a corner. */
    private static boolean perpendicular(BlockState neighbour, Direction facing) {
        return neighbour.getBlock() instanceof GateSection
                && neighbour.contains(FACING)
                && neighbour.get(FACING).getAxis() != facing.getAxis();
    }

    /** A perpendicular corner cell in {@code toward} whose bend arm reaches back at us. */
    private static boolean cornerArmReaches(BlockState neighbour, Direction facing, Direction toward) {
        if (neighbour.getBlock() instanceof GateWallBlock
                && neighbour.get(FACING).getAxis() != facing.getAxis()) {
            Bend bend = neighbour.get(BEND);
            Direction front = neighbour.get(FACING);
            return (bend.front() && front == toward.getOpposite())
                    || (bend.back() && front == toward);
        }
        return false;
    }

    /**
     * Whether the run carries on through the neighbour in {@code toward}:
     * either a straight continuation (same axis) or a corner cell whose bend
     * arm reaches back at us.
     */
    private static boolean runContinues(BlockState neighbour, Direction facing, Direction toward) {
        return GateSection.joins(neighbour, facing) || cornerArmReaches(neighbour, facing, toward);
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        // Stacking onto an existing run adopts its facing, so a tall wall never
        // ends up half-turned because the player walked round it.
        Direction facing = context.getHorizontalPlayerFacing().getOpposite();
        for (Direction side : Direction.values()) {
            BlockState neighbour = context.getWorld().getBlockState(context.getBlockPos().offset(side));
            if (neighbour.getBlock() instanceof GateSection && neighbour.contains(FACING)) {
                facing = neighbour.get(FACING);
                break;
            }
        }
        return withNeighbours(getDefaultState().with(FACING, facing),
                context.getWorld(), context.getBlockPos());
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return withNeighbours(state, world, pos);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return bendOutlines[state.get(FACING).ordinal()][state.get(BEND).ordinal()];
    }

    /** /fill, pastes and creator tools never call getPlacementState: settle from the neighbours. */
    @Override
    public void onBlockAdded(BlockState state, net.minecraft.world.World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        com.stationannouncer.block.SelfSettle.settle(state, world, pos, Direction.DOWN);
        if (!oldState.isOf(this)) {
            GateSection.respace(world, pos);
        }
    }

    @Override
    public void onStateReplaced(BlockState state, net.minecraft.world.World world, BlockPos pos, BlockState newState, boolean moved) {
        super.onStateReplaced(state, world, pos, newState, moved);
        if (!newState.isOf(this)) {
            GateSection.respace(world, pos);
        }
    }
}

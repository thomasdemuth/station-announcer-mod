package com.stationannouncer.block;

import com.stationannouncer.rail.RailBlock;
import com.stationannouncer.rail.RailHint;
import com.stationannouncer.rail.RailModes;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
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
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * NYC subway handrail: a 2x2 px square steel tube. FOUR BLOCKS, one per
 * mounting STYLE (wall / standing / double / floating), six shapes each:
 * flat, the 45° stair run, the stair-to-floor transitions at a run's bottom
 * and top (on the double style these cap the twin rails in a U), and both
 * corner turns.
 *
 * <p><b>Placing (2026-10-31 rework).</b> In the item's Auto mode a rail picks
 * its own shape ({@link #autoState}): over a stair it is the slope (the top
 * end over the highest stair), at the foot of a flight the bottom transition,
 * otherwise flat — or a corner where rails meet it from two sides. A new rail
 * continues the side of the run it joins; a first rail goes on the half of the
 * cell that was clicked. Placing or breaking a rail lets the rails beside it
 * turn or straighten ({@link #refreshTurn}). Run mode lays a whole run with
 * two clicks ({@link com.stationannouncer.rail.RailRun}); the forced shapes
 * after that place exactly the shape picked. Sneaking ignores neighbours.</p>
 *
 * <p>Flat/sloped rails run along FACING's axis, slopes ascending toward
 * FACING; corners enter from behind (against FACING) and turn left or right.
 * WALL's facing points INTO the wall for the flat/corner shapes; its sloped
 * shapes use FACING = ascent and MIRROR for the side the wall is on.</p>
 *
 * <p>ALIGN is the side of the cell the rail runs along, seen walking toward
 * FACING (left / right edge; centre only on old placements). Floating and
 * standing rails snap to an edge; wall and double rails ignore it. A corner's
 * align is the side of the walker coming in from behind, so a run keeps its
 * side round the turn (the corner models put the turn point at the matching
 * edge — inside or outside of the turn).</p>
 */
public class HandrailBlock extends Block implements RailBlock {
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<Variant> VARIANT = EnumProperty.of("variant", Variant.class);
    /** Mirrors the wall style's sloped rail + brackets to the other side. */
    public static final BooleanProperty MIRROR = BooleanProperty.of("mirror");
    /** Which side of the block the rail sits on, viewed along FACING. */
    public static final EnumProperty<Alignment> ALIGN = EnumProperty.of("align", Alignment.class);

    public enum Style {
        WALL, STANDING, DOUBLE, FLOATING
    }

    public enum Alignment implements StringIdentifiable {
        LEFT("left"), CENTER("center"), RIGHT("right");

        private final String name;

        Alignment(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }

        public Alignment flip() {
            return this == LEFT ? RIGHT : this == RIGHT ? LEFT : CENTER;
        }
    }

    public enum Variant implements StringIdentifiable {
        FLAT("flat"), SLOPE("slope"), SLOPE_BOTTOM("slope_bottom"),
        SLOPE_TOP("slope_top"), CORNER_LEFT("corner_left"), CORNER_RIGHT("corner_right");

        private final String name;

        Variant(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }

        public boolean sloped() {
            return this == SLOPE || this == SLOPE_BOTTOM || this == SLOPE_TOP;
        }

        public boolean corner() {
            return this == CORNER_LEFT || this == CORNER_RIGHT;
        }
    }

    /** The left/right models shift the rail by this many model px off centre. */
    public static final double ALIGN_SHIFT = 5.5;

    private final Style style;
    private final VoxelShape[] alongShapes;
    private final VoxelShape[] alongLeft;
    private final VoxelShape[] alongRight;
    private final VoxelShape[] doubleShapes;
    private final VoxelShape[] wallShapes;
    private final VoxelShape[] wallSlope;
    private final VoxelShape[] wallSlopeMirror;
    /** [left/right corner][align ordinal][facing] */
    private final VoxelShape[][][] corners = new VoxelShape[2][3][];

    public HandrailBlock(Settings settings, Style style) {
        super(settings);
        this.style = style;
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH)
                .with(VARIANT, Variant.FLAT).with(MIRROR, false).with(ALIGN, Alignment.CENTER));
        this.alongShapes = FacingDecorBlock.rotations(createCuboidShape(6.5, 0, 0, 9.5, 16, 16));
        this.alongLeft = FacingDecorBlock.rotations(
                createCuboidShape(6.5 - ALIGN_SHIFT, 0, 0, 9.5 - ALIGN_SHIFT, 16, 16));
        this.alongRight = FacingDecorBlock.rotations(
                createCuboidShape(6.5 + ALIGN_SHIFT, 0, 0, 9.5 + ALIGN_SHIFT, 16, 16));
        this.doubleShapes = FacingDecorBlock.rotations(createCuboidShape(2.5, 0, 0, 13.5, 16, 16));
        this.wallShapes = FacingDecorBlock.rotations(createCuboidShape(0, 0, 0.5, 16, 16, 5.5));
        // Sloped wall rails hug the east side (mirror: west) — the outline
        // matches the rail at x 13..15 plus its brackets reaching x16.
        this.wallSlope = FacingDecorBlock.rotations(createCuboidShape(12, 0, 0, 16, 16, 16));
        this.wallSlopeMirror = FacingDecorBlock.rotations(createCuboidShape(0, 0, 0, 4, 16, 16));
        for (int lr = 0; lr < 2; lr++) {
            for (Alignment a : Alignment.values()) {
                double[] p = cornerPoint(lr == 0, a);
                VoxelShape in = createCuboidShape(p[0] - 1.5, 0, p[1] - 1.5, p[0] + 1.5, 16, 16);
                VoxelShape out = lr == 0
                        ? createCuboidShape(0, 0, p[1] - 1.5, p[0] + 1.5, 16, p[1] + 1.5)
                        : createCuboidShape(p[0] - 1.5, 0, p[1] - 1.5, 16, 16, p[1] + 1.5);
                corners[lr][a.ordinal()] = FacingDecorBlock.rotations(VoxelShapes.union(in, out).simplify());
            }
        }
    }

    /**
     * Turn point (x, z) of a corner in the north frame, entering from the
     * south: the rail keeps the walker's side, so a left-hand rail turning
     * left meets in the inside corner, turning right on the outside.
     * Shared with tools/gen_stair_assets.py (corner models).
     */
    public static double[] cornerPoint(boolean turnLeft, Alignment align) {
        double s = align == Alignment.LEFT ? ALIGN_SHIFT : align == Alignment.RIGHT ? -ALIGN_SHIFT : 0;
        return new double[]{8 - s, turnLeft ? 8 + s : 8 - s};
    }

    public Style style() {
        return style;
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, VARIANT, MIRROR, ALIGN);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        Variant variant = state.get(VARIANT);
        int f = state.get(FACING).getHorizontal();
        if (variant.corner()) {
            Alignment a = style == Style.FLOATING || style == Style.STANDING ? state.get(ALIGN) : Alignment.CENTER;
            return corners[variant == Variant.CORNER_LEFT ? 0 : 1][a.ordinal()][f];
        }
        VoxelShape[] shapes;
        if (style == Style.WALL) {
            shapes = variant.sloped() ? (state.get(MIRROR) ? wallSlopeMirror : wallSlope) : wallShapes;
        } else if (style == Style.DOUBLE) {
            shapes = doubleShapes;
        } else {
            shapes = switch (state.get(ALIGN)) {
                case LEFT -> alongLeft;
                case RIGHT -> alongRight;
                case CENTER -> alongShapes;
            };
        }
        return shapes[f];
    }

    // ------------------------------------------------------------ placement

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        RailHint hint = RailHint.of(context);
        int manual = RailModes.manual(context.getStack(), this);
        if (manual < 0) {
            return autoState(context.getWorld(), context.getBlockPos(), hint);
        }
        return manualState(context, Variant.values()[manual], hint);
    }

    /** A forced shape: direction from the flight / wall / look, side as in Auto. */
    private BlockState manualState(ItemPlacementContext context, Variant variant, RailHint hint) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        Direction facing;
        if (style == Style.WALL && !variant.sloped()) {
            facing = wallFacing(world, pos, null, hint);
        } else {
            facing = variant.sloped() ? StairFamily.placementAscent(context) : context.getHorizontalPlayerFacing();
        }
        return finish(world, pos, variant, facing, hint);
    }

    @Override
    public BlockState autoState(BlockView view, BlockPos pos, RailHint hint) {
        Direction stair = RailBlock.stairAscent(view.getBlockState(pos.down()));
        if (stair != null) {
            boolean more = RailBlock.stairAscent(view.getBlockState(pos.offset(stair))) == stair;
            return finish(view, pos, more ? Variant.SLOPE : Variant.SLOPE_TOP, stair, hint);
        }
        Direction foot = flightAhead(view, pos, hint);
        if (foot != null) {
            return finish(view, pos, Variant.SLOPE_BOTTOM, foot, hint);
        }
        return turnState(view, pos, hint);
    }

    /** A flight whose lowest stair is right beside {@code pos} (we stand at its foot). */
    @Nullable
    private static Direction flightAhead(BlockView view, BlockPos pos, RailHint hint) {
        List<Direction> order = new ArrayList<>(4);
        if (hint.walk() != null) {
            order.add(hint.walk());
            order.add(hint.walk().getOpposite());
        }
        order.add(hint.look());
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (!order.contains(d)) {
                order.add(d);
            }
        }
        for (Direction d : order) {
            if (RailBlock.stairAscent(view.getBlockState(pos.offset(d))) == d) {
                return d;
            }
        }
        return null;
    }

    /** Flat or corner, from the rails beside the cell. */
    private BlockState turnState(BlockView view, BlockPos pos, RailHint hint) {
        List<Direction> sides = hint.forced() ? List.of() : linkSides(view, pos);
        Direction pref = hint.walk() != null ? hint.walk().getOpposite() : null;
        Direction back = null, other = null;
        int best = -1;
        for (Direction a : sides) {
            for (Direction b : sides) {
                if (a.getAxis() == b.getAxis()) {
                    continue;
                }
                int score = (a == pref ? 2 : 0) + (links(view.getBlockState(pos.offset(a))).contains(a.getOpposite()) ? 1 : 0);
                if (score > best) {
                    best = score;
                    back = a;
                    other = b;
                }
            }
        }
        if (back != null) {
            Direction f = back.getOpposite();
            // corner_left turns left (west of a north-facing rail); the wall's
            // corner_left instead joins east + south, hugging the north and west walls
            Direction leftTurn = style == Style.WALL ? f.rotateYClockwise() : f.rotateYCounterclockwise();
            Variant v = other == leftTurn ? Variant.CORNER_LEFT : Variant.CORNER_RIGHT;
            return finish(view, pos, v, f, hint);
        }
        Direction travel;
        if (!sides.isEmpty()) {
            Direction along = sides.get(0);
            if (hint.walk() != null && hint.walk().getAxis() == along.getAxis()) {
                travel = hint.walk();
            } else {
                BlockState n = view.getBlockState(pos.offset(along));
                Direction nf = style == Style.WALL || n.get(VARIANT).corner() ? null : n.get(FACING);
                travel = nf != null && nf.getAxis() == along.getAxis() ? nf : along.getOpposite();
            }
        } else {
            travel = hint.walk() != null ? hint.walk() : null;
        }
        Direction f;
        if (style == Style.WALL) {
            f = wallFacing(view, pos, travel, hint);
        } else {
            f = travel != null ? travel : hint.look();
        }
        return finish(view, pos, Variant.FLAT, f, hint);
    }

    /** Wall flat rail: FACING points into the wall beside a run going {@code travel} (or as clicked). */
    private Direction wallFacing(BlockView view, BlockPos pos, @Nullable Direction travel, RailHint hint) {
        if (travel == null) {
            Direction clicked = hint.clickedFace();
            if (clicked != null && clicked.getAxis().isHorizontal()) {
                return clicked.getOpposite(); // clicked a wall: rail onto it
            }
            // floor/ceiling click: hug whichever neighbour actually is a wall,
            // trying the look direction first, then beside, then behind
            Direction look = hint.look();
            for (Direction side : new Direction[]{look, look.rotateYClockwise(),
                    look.rotateYCounterclockwise(), look.getOpposite()}) {
                if (solidWall(view, pos, side)) {
                    return side;
                }
            }
            return look;
        }
        Direction right = travel.rotateYClockwise(), left = travel.rotateYCounterclockwise();
        boolean wallRight = solidWall(view, pos, right), wallLeft = solidWall(view, pos, left);
        if (wallRight != wallLeft) {
            return wallRight ? right : left;
        }
        if (hint.walkRight() != null && hint.walk() != null && hint.walk().getAxis() == travel.getAxis()) {
            boolean r = hint.walk() == travel ? hint.walkRight() : !hint.walkRight();
            return r ? right : left;
        }
        Boolean click = hint.clickRight(travel);
        return click != null && !click ? left : right;
    }

    /** Variant + facing decided: add the wall mirror or the edge the rail runs along. */
    private BlockState finish(BlockView view, BlockPos pos, Variant variant, Direction facing, RailHint hint) {
        boolean mirror = false;
        Alignment align = Alignment.CENTER;
        if (style == Style.WALL) {
            if (variant.sloped()) {
                Direction right = facing.rotateYClockwise();
                boolean wallRight = solidWall(view, pos, right);
                boolean wallLeft = solidWall(view, pos, right.getOpposite());
                if (wallRight != wallLeft) {
                    mirror = wallLeft;
                } else {
                    Alignment side = walkerSide(hint, facing);
                    if (side == null) {
                        Boolean click = hint.clickRight(facing);
                        mirror = click != null && !click;
                    } else {
                        mirror = side == Alignment.LEFT;
                    }
                }
            }
        } else if (style != Style.DOUBLE) {
            align = resolveAlign(view, pos, variant, facing, hint);
        }
        return getDefaultState().with(VARIANT, variant).with(FACING, facing).with(MIRROR, mirror).with(ALIGN, align);
    }

    /** The hint's side converted to {@code facing}, when the hint walks along that axis. */
    @Nullable
    private static Alignment walkerSide(RailHint hint, Direction facing) {
        Direction w = hint.walk();
        if (w == null || hint.walkRight() == null || w.getAxis() != facing.getAxis()) {
            return null;
        }
        Alignment side = hint.walkRight() ? Alignment.RIGHT : Alignment.LEFT;
        return w == facing ? side : side.flip();
    }

    /** Edge for a floating/standing rail: the run's side, the inherited side, else the clicked half. */
    private Alignment resolveAlign(BlockView view, BlockPos pos, Variant variant, Direction facing, RailHint hint) {
        Alignment side = walkerSide(hint, facing);
        if (side != null) {
            return side;
        }
        if (!hint.forced()) {
            Alignment inherited = inherited(view, pos, variant, facing);
            if (inherited != null) {
                return inherited;
            }
        }
        Boolean click = hint.clickRight(facing);
        return click != null && click ? Alignment.RIGHT : Alignment.LEFT;
    }

    /** The side of a rail this one continues (along its run, one level up or down for stairs). */
    @Nullable
    private Alignment inherited(BlockView view, BlockPos pos, Variant variant, Direction facing) {
        List<Direction> dirs = new ArrayList<>(2);
        dirs.add(facing.getOpposite());
        if (variant.corner()) {
            dirs.add(variant == Variant.CORNER_LEFT ? facing.rotateYCounterclockwise() : facing.rotateYClockwise());
        } else {
            dirs.add(facing);
        }
        for (Direction d : dirs) {
            for (int dy : new int[]{0, 1, -1}) {
                BlockState n = view.getBlockState(pos.offset(d).up(dy));
                if (!n.isOf(this)) {
                    continue;
                }
                Direction w = d.getOpposite(); // walking from the neighbour into this cell
                Alignment s = sideToward(n, w);
                // straight on: same side; from behind a flat / round a corner's turn: mirrored
                return w == facing ? s : s.flip();
            }
        }
        return null;
    }

    /** The side of rail {@code n} for a walker leaving it in direction {@code w}. */
    private static Alignment sideToward(BlockState n, Direction w) {
        Direction f = n.get(FACING);
        Alignment a = n.get(ALIGN);
        Variant v = n.get(VARIANT);
        if (v.corner()) {
            Direction exit = v == Variant.CORNER_LEFT ? f.rotateYCounterclockwise() : f.rotateYClockwise();
            return w == exit ? a : a.flip();
        }
        return w == f.getOpposite() ? a.flip() : a;
    }

    /** Sides with a rail of this block that runs into this cell (or a loose end that can turn into it). */
    private List<Direction> linkSides(BlockView view, BlockPos pos) {
        List<Direction> out = new ArrayList<>(4);
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos np = pos.offset(d);
            BlockState n = view.getBlockState(np);
            if (!n.isOf(this)) {
                continue;
            }
            if (links(n).contains(d.getOpposite()) || (n.get(VARIANT) == Variant.FLAT && looseEnd(view, np, n))) {
                out.add(d);
            }
        }
        return out;
    }

    /** A flat rail with a free end (or two): it can still turn a corner. */
    private boolean looseEnd(BlockView view, BlockPos pos, BlockState state) {
        for (Direction d : links(state)) {
            if (!view.getBlockState(pos.offset(d)).isOf(this)) {
                return true;
            }
        }
        return false;
    }

    /** The horizontal sides a rail state runs out of. */
    private Set<Direction> links(BlockState state) {
        if (!state.isOf(this)) {
            return Set.of();
        }
        Direction f = state.get(FACING);
        return switch (state.get(VARIANT)) {
            case CORNER_LEFT -> style == Style.WALL ? EnumSet.of(f.rotateYClockwise(), f.getOpposite())
                    : EnumSet.of(f.getOpposite(), f.rotateYCounterclockwise());
            case CORNER_RIGHT -> style == Style.WALL ? EnumSet.of(f.rotateYCounterclockwise(), f.getOpposite())
                    : EnumSet.of(f.getOpposite(), f.rotateYClockwise());
            case FLAT -> style == Style.WALL ? EnumSet.of(f.rotateYClockwise(), f.rotateYCounterclockwise())
                    : EnumSet.of(f, f.getOpposite());
            default -> EnumSet.of(f, f.getOpposite());
        };
    }

    /** Is the neighbour toward {@code side} presenting a solid wall face back at us? */
    private static boolean solidWall(BlockView world, BlockPos pos, Direction side) {
        BlockPos neighbour = pos.offset(side);
        return world.getBlockState(neighbour).isSideSolidFullSquare(world, neighbour, side.getOpposite());
    }

    // ------------------------------------------------------------ RailBlock

    @Override
    public BlockState provisional(Direction walk) {
        return getDefaultState().with(FACING, style == Style.WALL ? walk.rotateYCounterclockwise() : walk);
    }

    @Override
    public int manualShapes() {
        return Variant.values().length;
    }

    @Override
    public String shapeKey(int index) {
        return "gui.station_announcer.handrail_variant." + Variant.values()[index].asString();
    }

    @Override
    public void refreshTurn(World world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!state.isOf(this)) {
            return;
        }
        Variant v = state.get(VARIANT);
        if (v != Variant.FLAT && !v.corner()) {
            return; // stair shapes come from the stairs, not the neighbours
        }
        Direction f = state.get(FACING);
        Direction walk = style == Style.WALL && v == Variant.FLAT ? f.rotateYClockwise() : f;
        Alignment a = state.get(ALIGN);
        Boolean right = a == Alignment.CENTER ? null : a == Alignment.RIGHT;
        BlockState next = turnState(world, pos, new RailHint(f, null, null, walk, right, false));
        if (a == Alignment.CENTER) {
            next = next.with(ALIGN, Alignment.CENTER); // an old centred rail stays centred
        }
        if (next != state) {
            world.setBlockState(pos, next, Block.NOTIFY_ALL);
        }
    }

    @Override
    public void onPlaced(World world, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack stack) {
        super.onPlaced(world, pos, state, placer, stack);
        if (placer == null || !placer.isSneaking()) {
            RailBlock.refreshAround(world, pos);
        }
    }

    @Override
    public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        super.onStateReplaced(state, world, pos, newState, moved);
        if (!newState.isOf(this)) {
            RailBlock.refreshAround(world, pos);
        }
    }
}

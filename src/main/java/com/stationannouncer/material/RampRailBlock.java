package com.stationannouncer.material;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import com.stationannouncer.rail.RailBlock;
import com.stationannouncer.rail.RailHint;
import com.stationannouncer.rail.RailModes;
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
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handrails and railings for the 1:12 {@link MaterialRampBlock}: four MTA
 * stainless styles (standing on posts with a guard rail, wall brackets, the
 * twin-rail centre divider, floating) and two Station Decoration styles
 * (glass panel on a base shoe, metal pickets). A slope of 4.76° is beyond
 * JSON models, so like the ramp itself the geometry is computed client-side
 * ({@code client.material.RampRailGeometry}).
 *
 * <p><b>The rail follows the ramp.</b> {@link #AT} holds the ramp segment the
 * rail measures from ({@link #seg}) and where that ramp is ({@link #mode}): ON = directly
 * below (the rail stands in the lane, at its edge — "in the ramp's cell"),
 * BESIDE = the next cell over (the rail hugs the shared edge at the ramp's
 * height), FLOOR = no ramp (a level rail on the floor: the run-up before a
 * ramp, a landing made of ordinary blocks). FACING is the ramp's uphill
 * direction (look direction when there is no ramp). Rail centre = ramp
 * surface + {@link #RAIL_HEIGHT}, the subway handrails' height, so ramp and
 * stair rails line up.</p>
 *
 * <p>{@link #SHAPE}: in the item's Auto mode (2026-10-31) the rail works it
 * out ({@link #autoState}) — SLOPE on a sloped segment, START / END at the foot
 * / top of a ramp, FLAT on a floor or landing, a corner where rails meet it
 * from two sides; Run mode lays a whole run with two clicks; the item's other
 * modes force one shape. START is the level ADA extension at the bottom of a run (the ramp is
 * ahead, uphill), END the one at the top (the ramp is behind); both finish in
 * a post / return. The corners turn on a level landing: OUTER runs along the
 * rail's own edge and turns across the front of the cell (around the outside
 * of a landing), INNER turns out through the side edge (the inside of a
 * turn). {@link #RIGHT} is the side of the lane the rail is on, viewed
 * along FACING — the side of the run it continues, else where you click;
 * toward the ramp when BESIDE, toward a solid wall for the wall style; the
 * double rail is always centred.</p>
 */
public class RampRailBlock extends Block implements RailBlock {
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<Shape> SHAPE = EnumProperty.of("shape", Shape.class);
    /**
     * Mode and segment in ONE property: a FLOOR rail has no ramp, so its segment
     * is always 0 — two separate properties (3 × 13) carried 12 FLOOR states per
     * shape and side that never occur, and every state costs memory. Saves from
     * before 2026-10-29 ({@code mode} + {@code seg}) are converted as they load
     * ({@link com.stationannouncer.LegacyStates}).
     */
    public static final EnumProperty<At> AT = EnumProperty.of("at", At.class);
    public static final BooleanProperty RIGHT = BooleanProperty.of("right");

    /** Rail centre above the walking surface, px (the subway handrails' 14.5). */
    public static final float RAIL_HEIGHT = 14.5f;
    /** Lateral offset of an edge rail's centre line from its edge, px. */
    public static final float EDGE = 2.5f;
    /** The ADA level extension past each end of a run, px (≈ 12 in.). */
    public static final float EXTENSION = 6f;

    public enum Style {
        STANDING, WALL, DOUBLE, FLOATING, GLASS, PICKETS
    }

    public enum Shape implements StringIdentifiable {
        FLAT("flat"), START("start"), SLOPE("slope"), END("end"), CORNER_OUTER("corner_outer"), CORNER_INNER("corner_inner");

        private final String name;

        Shape(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }

        public Shape next() {
            Shape[] values = values();
            return values[(ordinal() + 1) % values.length];
        }

        public boolean corner() {
            return this == CORNER_OUTER || this == CORNER_INNER;
        }
    }

    public enum Mode implements StringIdentifiable {
        FLOOR("floor"), ON("on"), BESIDE("beside");

        private final String name;

        Mode(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    /** The {@link #AT} values: floor, then on_0..on_12, then beside_0..beside_12. */
    public enum At implements StringIdentifiable {
        FLOOR,
        ON_0, ON_1, ON_2, ON_3, ON_4, ON_5, ON_6, ON_7, ON_8, ON_9, ON_10, ON_11, ON_12,
        BESIDE_0, BESIDE_1, BESIDE_2, BESIDE_3, BESIDE_4, BESIDE_5, BESIDE_6, BESIDE_7, BESIDE_8, BESIDE_9,
        BESIDE_10, BESIDE_11, BESIDE_12;

        private static final At[] VALUES = values();
        private static final int SEGS = MaterialRampBlock.RUN + 1;

        static {
            if (VALUES.length != 1 + 2 * SEGS) {
                throw new IllegalStateException("ramp rail AT does not cover the ramp's segments");
            }
        }

        public static At of(Mode mode, int seg) {
            if (mode == Mode.FLOOR) {
                return FLOOR;
            }
            int s = Math.max(0, Math.min(SEGS - 1, seg));
            return VALUES[1 + (mode == Mode.BESIDE ? SEGS : 0) + s];
        }

        public Mode mode() {
            return this == FLOOR ? Mode.FLOOR : ordinal() <= SEGS ? Mode.ON : Mode.BESIDE;
        }

        public int seg() {
            return this == FLOOR ? 0 : (ordinal() - 1) % SEGS;
        }

        @Override
        public String asString() {
            return this == FLOOR ? "floor" : mode().asString() + "_" + seg();
        }
    }

    /** Where the ramp is: on / beside / none (floor). */
    public static Mode mode(BlockState state) {
        return state.get(AT).mode();
    }

    /** The ramp segment the rail measures from (0 on the floor). */
    public static int seg(BlockState state) {
        return state.get(AT).seg();
    }

    private final Style style;
    private final Map<BlockState, VoxelShape> outlines = new ConcurrentHashMap<>();
    private final Map<BlockState, VoxelShape> collisions = new ConcurrentHashMap<>();

    public RampRailBlock(Settings settings, Style style) {
        super(settings);
        this.style = style;
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH).with(SHAPE, Shape.FLAT)
                .with(AT, At.FLOOR).with(RIGHT, false));
    }

    public Style style() {
        return style;
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, SHAPE, AT, RIGHT);
    }

    // ------------------------------------------------------------ heights (shared with the client geometry)

    /** Walking-surface height under the rail at north-frame z (16 = downhill end), in this cell's px. */
    public static float surface(BlockState state, float z) {
        int seg = seg(state);
        float base = mode(state) == Mode.ON ? -16f : 0f;
        if (state.get(SHAPE) != Shape.SLOPE || seg >= MaterialRampBlock.RUN) {
            return base + MaterialRampBlock.lowPx(seg);
        }
        float low = MaterialRampBlock.lowPx(seg);
        float high = MaterialRampBlock.highPx(seg);
        return base + low + (high - low) * (16f - z) / 16f;
    }

    /** Where posts and panels stand: the ramp surface, or this cell's floor when BESIDE the ramp. */
    public static float bottom(BlockState state, float z) {
        return mode(state) == Mode.BESIDE ? 0f : surface(state, z);
    }

    // ------------------------------------------------------------ shapes

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return outlines.computeIfAbsent(state, s -> buildShape(s, 16.5f));
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        // fence height above the surface, so nobody hops the rail
        return collisions.computeIfAbsent(state, s -> buildShape(s, 24f));
    }

    /** Strips along the rail line(s), from the post foot to {@code above} over the surface. */
    private VoxelShape buildShape(BlockState state, float above) {
        float x0, x1;
        if (style == Style.DOUBLE) {
            x0 = 2.5f;
            x1 = 13.5f;
        } else if (style == Style.WALL) {
            x0 = 0f;
            x1 = EDGE + 1.7f;
        } else {
            x0 = EDGE - 1.7f;
            x1 = EDGE + 1.7f;
        }
        Shape shape = state.get(SHAPE);
        VoxelShape out = VoxelShapes.empty();
        switch (shape) {
            case FLAT, SLOPE -> out = strips(state, x0, x1, 0, 16, above);
            case START -> out = strips(state, x0, x1, 0, EXTENSION + 1.5f, above);
            case END -> out = strips(state, x0, x1, 16 - EXTENSION - 1.5f, 16, above);
            case CORNER_OUTER, CORNER_INNER -> {
                // level: one leg along the rail's edge, one across the cell
                float lo = bottom(state, 8), hi = clampTop(surface(state, 8) + above);
                boolean outer = shape == Shape.CORNER_OUTER;
                if (style == Style.DOUBLE) {
                    // two concentric Ls: cover the band they sweep
                    out = VoxelShapes.union(box(state, 2.5f, lo, 2.5f, 13.5f, hi, 16),
                            outer ? box(state, 2.5f, lo, 2.5f, 16, hi, 13.5f)
                                    : box(state, 0, lo, 2.5f, 13.5f, hi, 13.5f));
                } else {
                    float cz = outer ? EDGE : 16 - EDGE;
                    out = VoxelShapes.union(box(state, x0, lo, cz - 1.7f, x1, hi, 16),
                            outer ? box(state, x0, lo, cz - 1.7f, 16, hi, cz + 1.7f)
                                    : box(state, 0, lo, cz - 1.7f, x1, hi, cz + 1.7f));
                }
            }
        }
        return out.simplify();
    }

    private VoxelShape strips(BlockState state, float x0, float x1, float z0, float z1, float above) {
        VoxelShape out = VoxelShapes.empty();
        int n = state.get(SHAPE) == Shape.SLOPE ? 4 : 1;
        for (int k = 0; k < n; k++) {
            float za = z0 + (z1 - z0) * k / n;
            float zb = z0 + (z1 - z0) * (k + 1) / n;
            // uphill (smaller z) end is the higher one
            float top = clampTop(surface(state, za) + above);
            float lo = Math.min(bottom(state, za), bottom(state, zb));
            out = VoxelShapes.union(out, box(state, x0, lo, za, x1, top, zb));
        }
        return out;
    }

    private static float clampTop(float top) {
        return Math.min(32f, top);
    }

    /** A north-frame left-side box, mirrored for RIGHT and turned to FACING. */
    private static VoxelShape box(BlockState state, float x0, float y0, float z0, float x1, float y1, float z1) {
        if (state.get(RIGHT)) {
            float t = 16 - x1;
            x1 = 16 - x0;
            x0 = t;
        }
        y0 = Math.max(-16f, y0);
        y1 = Math.max(y0 + 1f, y1);
        float[] a = MaterialRampBlock.rotateXZ(state.get(FACING), x0, z0);
        float[] b = MaterialRampBlock.rotateXZ(state.get(FACING), x1, z1);
        return Block.createCuboidShape(Math.min(a[0], b[0]), y0, Math.min(a[1], b[1]),
                Math.max(a[0], b[0]), y1, Math.max(a[1], b[1]));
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
        return manualState(context, Shape.values()[manual], hint);
    }

    /** A forced shape: height and direction from the ramp, side as in Auto. */
    private BlockState manualState(ItemPlacementContext context, Shape shape, RailHint hint) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        BlockState state = getDefaultState().with(SHAPE, shape);
        BlockState below = world.getBlockState(pos.down());
        Direction look = context.getHorizontalPlayerFacing();
        Direction beside = null;
        if (below.getBlock() instanceof MaterialRampBlock) {
            // On a sloped segment the rail climbs with it; on a landing the rail can turn,
            // so it follows the player's look (cross rails, corners)
            Direction facing = below.get(MaterialRampBlock.SEG) < MaterialRampBlock.RUN || followsRamp(state)
                    ? below.get(MaterialRampBlock.FACING) : look;
            state = state.with(AT, At.of(Mode.ON, below.get(MaterialRampBlock.SEG))).with(FACING, facing);
        } else if ((beside = rampBeside(world, pos, hint)) != null) {
            BlockState ramp = world.getBlockState(pos.offset(beside));
            Direction facing = ramp.get(MaterialRampBlock.FACING);
            if (ramp.get(MaterialRampBlock.SEG) >= MaterialRampBlock.RUN && !followsRamp(state)
                    && look.getAxis() != beside.getAxis()) {
                facing = look; // beside a landing: run along whichever edge you face
            }
            state = state.with(AT, At.of(Mode.BESIDE, ramp.get(MaterialRampBlock.SEG))).with(FACING, facing)
                    .with(RIGHT, beside == facing.rotateYClockwise());
        } else {
            Direction facing = floorFacing(world, pos, hint);
            state = state.with(AT, At.FLOOR).with(FACING, facing != null ? facing : look);
        }
        if (beside == null) {
            state = state.with(RIGHT, resolveRight(world, pos, state, hint));
        }
        return state;
    }

    @Override
    public BlockState autoState(BlockView view, BlockPos pos, RailHint hint) {
        BlockState below = view.getBlockState(pos.down());
        if (below.getBlock() instanceof MaterialRampBlock) {
            int seg = below.get(MaterialRampBlock.SEG);
            At at = At.of(Mode.ON, seg);
            if (seg < MaterialRampBlock.RUN) {
                BlockState s = getDefaultState().with(AT, at).with(SHAPE, Shape.SLOPE)
                        .with(FACING, below.get(MaterialRampBlock.FACING));
                return s.with(RIGHT, resolveRight(view, pos, s, hint));
            }
            // a landing right after the slope carries the top extension
            Direction top = slopeArriving(view, pos.down(), hint);
            if (top != null) {
                BlockState s = getDefaultState().with(AT, at).with(SHAPE, Shape.END).with(FACING, top);
                return s.with(RIGHT, resolveRight(view, pos, s, hint));
            }
            return turnState(view, pos, hint, at, null);
        }
        Direction beside = rampBeside(view, pos, hint);
        if (beside != null) {
            BlockState ramp = view.getBlockState(pos.offset(beside));
            int seg = ramp.get(MaterialRampBlock.SEG);
            At at = At.of(Mode.BESIDE, seg);
            if (seg < MaterialRampBlock.RUN) {
                Direction f = ramp.get(MaterialRampBlock.FACING);
                return getDefaultState().with(AT, at).with(SHAPE, Shape.SLOPE).with(FACING, f)
                        .with(RIGHT, beside == f.rotateYClockwise());
            }
            return turnState(view, pos, hint, at, beside);
        }
        for (Direction d : order(hint)) {
            BlockState ahead = view.getBlockState(pos.offset(d));
            if (ahead.getBlock() instanceof MaterialRampBlock && ahead.get(MaterialRampBlock.FACING) == d) {
                BlockState s = getDefaultState().with(AT, At.FLOOR).with(SHAPE, Shape.START).with(FACING, d);
                return s.with(RIGHT, resolveRight(view, pos, s, hint));
            }
        }
        Direction top = slopeArriving(view, pos.down(), hint);
        if (top != null) {
            BlockState s = getDefaultState().with(AT, At.FLOOR).with(SHAPE, Shape.END).with(FACING, top);
            return s.with(RIGHT, resolveRight(view, pos, s, hint));
        }
        return turnState(view, pos, hint, At.FLOOR, null);
    }

    /** Uphill direction of a SLOPED ramp segment ending at {@code level} (a ramp beside it climbing toward it). */
    @Nullable
    private static Direction slopeArriving(BlockView view, BlockPos level, RailHint hint) {
        for (Direction d : order(hint)) {
            BlockState arriving = view.getBlockState(level.offset(d));
            if (arriving.getBlock() instanceof MaterialRampBlock
                    && arriving.get(MaterialRampBlock.SEG) < MaterialRampBlock.RUN
                    && arriving.get(MaterialRampBlock.FACING) == d.getOpposite()) {
                return d.getOpposite();
            }
        }
        return null;
    }

    /** Level rail (floor or landing): flat, or a corner where rails meet it from two sides. */
    private BlockState turnState(BlockView view, BlockPos pos, RailHint hint, At at, @Nullable Direction rampSide) {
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
            boolean turnRight = other == f.rotateYClockwise();
            BlockState s = getDefaultState().with(AT, at).with(FACING, f).with(SHAPE, Shape.CORNER_OUTER);
            boolean right = rampSide != null ? rampSide == f.rotateYClockwise() : resolveRight(view, pos, s, hint);
            // a left-hand rail turning right goes round the outside of the turn
            return s.with(RIGHT, right).with(SHAPE, turnRight != right ? Shape.CORNER_OUTER : Shape.CORNER_INNER);
        }
        Direction travel = null;
        if (!sides.isEmpty()) {
            Direction along = sides.get(0);
            if (hint.walk() != null && hint.walk().getAxis() == along.getAxis()) {
                travel = hint.walk();
            } else {
                BlockState n = view.getBlockState(pos.offset(along));
                Direction nf = n.get(SHAPE).corner() ? null : n.get(FACING);
                travel = nf != null && nf.getAxis() == along.getAxis() ? nf : along.getOpposite();
            }
        } else if (hint.walk() != null) {
            travel = hint.walk();
        }
        if (travel == null) {
            travel = hint.look();
        }
        if (rampSide != null && travel.getAxis() == rampSide.getAxis()) {
            travel = view.getBlockState(pos.offset(rampSide)).get(MaterialRampBlock.FACING);
        }
        BlockState s = getDefaultState().with(AT, at).with(FACING, travel).with(SHAPE, Shape.FLAT);
        boolean right = rampSide != null && rampSide.getAxis() != travel.getAxis()
                ? rampSide == travel.rotateYClockwise() : resolveRight(view, pos, s, hint);
        return s.with(RIGHT, right);
    }

    /** Side of the lane (viewed along FACING): the run's side, a wall, the inherited side, else the clicked half. */
    private boolean resolveRight(BlockView view, BlockPos pos, BlockState state, RailHint hint) {
        if (style == Style.DOUBLE) {
            return false;
        }
        Direction facing = state.get(FACING);
        Direction right = facing.rotateYClockwise();
        if (style == Style.WALL) {
            boolean wallRight = solidWall(view, pos, right);
            boolean wallLeft = solidWall(view, pos, right.getOpposite());
            if (wallRight != wallLeft) {
                return wallRight;
            }
        }
        Direction w = hint.walk();
        if (w != null && hint.walkRight() != null && w.getAxis() == facing.getAxis()) {
            return w == facing ? hint.walkRight() : !hint.walkRight();
        }
        if (!hint.forced()) {
            Boolean inherited = inherited(view, pos, state);
            if (inherited != null) {
                return inherited;
            }
        }
        Boolean click = hint.clickRight(facing);
        return click != null && click;
    }

    /** The side of a rail this one continues (along its run, one level up or down at a ramp's ends). */
    @Nullable
    private Boolean inherited(BlockView view, BlockPos pos, BlockState state) {
        Direction facing = state.get(FACING);
        Shape shape = state.get(SHAPE);
        List<Direction> dirs = new ArrayList<>(2);
        dirs.add(facing.getOpposite());
        dirs.add(shape.corner() ? cornerExit(state) : facing);
        for (Direction d : dirs) {
            for (int dy : new int[]{0, 1, -1}) {
                BlockState n = view.getBlockState(pos.offset(d).up(dy));
                if (!n.isOf(this)) {
                    continue;
                }
                Direction w = d.getOpposite(); // walking from the neighbour into this cell
                boolean s = sideToward(n, w);
                return w == facing ? s : !s;
            }
        }
        return null;
    }

    /** The side (right?) of rail {@code n} for a walker leaving it in direction {@code w}. */
    private static boolean sideToward(BlockState n, Direction w) {
        boolean right = n.get(RIGHT);
        if (n.get(SHAPE).corner()) {
            return w == cornerExit(n) ? right : !right;
        }
        return w == n.get(FACING).getOpposite() ? !right : right;
    }

    /** The side a corner's second leg leaves through (its first enters from behind FACING). */
    private static Direction cornerExit(BlockState state) {
        Direction f = state.get(FACING);
        boolean outer = state.get(SHAPE) == Shape.CORNER_OUTER;
        // north frame, left rail: the outer corner turns east, the inner one west; RIGHT mirrors
        return outer != state.get(RIGHT) ? f.rotateYClockwise() : f.rotateYCounterclockwise();
    }

    /** Sides with a rail of this block that runs into this cell (or a loose level end that can turn into it). */
    private List<Direction> linkSides(BlockView view, BlockPos pos) {
        List<Direction> out = new ArrayList<>(4);
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos np = pos.offset(d);
            BlockState n = view.getBlockState(np);
            if (!n.isOf(this)) {
                continue;
            }
            if (links(n).contains(d.getOpposite()) || (n.get(SHAPE) == Shape.FLAT && looseEnd(view, np, n))) {
                out.add(d);
            }
        }
        return out;
    }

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
        return switch (state.get(SHAPE)) {
            case START -> EnumSet.of(f);
            case END -> EnumSet.of(f.getOpposite());
            case CORNER_OUTER, CORNER_INNER -> EnumSet.of(f.getOpposite(), cornerExit(state));
            default -> EnumSet.of(f, f.getOpposite());
        };
    }

    private static List<Direction> order(RailHint hint) {
        List<Direction> order = new ArrayList<>(4);
        if (hint.walk() != null) {
            order.add(hint.walk());
            order.add(hint.walk().getOpposite());
        }
        if (!order.contains(hint.look())) {
            order.add(hint.look());
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (!order.contains(d)) {
                order.add(d);
            }
        }
        return order;
    }

    /** Shapes whose direction is the ramp's own (they extend or climb the run). */
    private static boolean followsRamp(BlockState state) {
        Shape shape = state.get(SHAPE);
        return shape == Shape.SLOPE || shape == Shape.START || shape == Shape.END;
    }

    /** A ramp in a horizontal neighbour running ALONG this cell (not into it); the clicked one first. */
    @Nullable
    private static Direction rampBeside(BlockView world, BlockPos pos, RailHint hint) {
        Direction clickedFace = hint.clickedFace();
        if (clickedFace != null) {
            Direction clicked = clickedFace.getOpposite();
            if (clicked.getAxis().isHorizontal() && runsAlong(world.getBlockState(pos.offset(clicked)), clicked)) {
                return clicked;
            }
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (runsAlong(world.getBlockState(pos.offset(d)), d)) {
                return d;
            }
        }
        return null;
    }

    private static boolean runsAlong(BlockState state, Direction toward) {
        return state.getBlock() instanceof MaterialRampBlock
                && state.get(MaterialRampBlock.FACING).getAxis() != toward.getAxis();
    }

    /**
     * No ramp below or beside: a ramp starting just ahead (we are its run-up,
     * START), or one arriving from behind one level down (we are on its top,
     * END) sets the direction; null otherwise.
     */
    @Nullable
    private static Direction floorFacing(BlockView world, BlockPos pos, RailHint hint) {
        for (Direction d : order(hint)) {
            BlockState ahead = world.getBlockState(pos.offset(d));
            if (ahead.getBlock() instanceof MaterialRampBlock && ahead.get(MaterialRampBlock.FACING) == d) {
                return d;
            }
            BlockState arriving = world.getBlockState(pos.down().offset(d));
            if (arriving.getBlock() instanceof MaterialRampBlock
                    && arriving.get(MaterialRampBlock.FACING) == d.getOpposite()) {
                return d.getOpposite();
            }
        }
        return null;
    }

    private static boolean solidWall(BlockView world, BlockPos pos, Direction side) {
        BlockPos neighbour = pos.offset(side);
        return world.getBlockState(neighbour).isSideSolidFullSquare(world, neighbour, side.getOpposite());
    }

    // ------------------------------------------------------------ RailBlock

    @Override
    public BlockState provisional(Direction walk) {
        return getDefaultState().with(FACING, walk);
    }

    @Override
    public int manualShapes() {
        return Shape.values().length;
    }

    @Override
    public String shapeKey(int index) {
        return "gui.station_announcer.ramp_rail_shape." + Shape.values()[index].asString();
    }

    @Override
    public void refreshTurn(World world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!state.isOf(this)) {
            return;
        }
        Shape shape = state.get(SHAPE);
        if (shape != Shape.FLAT && !shape.corner()) {
            return; // ramp shapes come from the ramp, not the neighbours
        }
        At at = state.get(AT);
        if (at.mode() != Mode.FLOOR && at.seg() < MaterialRampBlock.RUN) {
            return;
        }
        Direction rampSide = null;
        if (at.mode() == Mode.BESIDE) {
            Direction f = state.get(FACING);
            rampSide = state.get(RIGHT) ? f.rotateYClockwise() : f.rotateYCounterclockwise();
            if (!(world.getBlockState(pos.offset(rampSide)).getBlock() instanceof MaterialRampBlock)) {
                rampSide = null;
            }
        }
        Direction f = state.get(FACING);
        BlockState next = turnState(world, pos, new RailHint(f, null, null, f, state.get(RIGHT), false), at, rampSide);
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

    /**
     * Keep measuring from the ramp when its segment changes (or one is built
     * under a floor rail). Never re-aims the rail: on a landing it may run
     * across the ramp on purpose — and /setblock runs this for every side.
     */
    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (!(neighborState.getBlock() instanceof MaterialRampBlock)) {
            return state;
        }
        Mode mode = mode(state);
        if (direction == Direction.DOWN && mode != Mode.BESIDE) {
            return state.with(AT, At.of(Mode.ON, neighborState.get(MaterialRampBlock.SEG)));
        }
        if (mode == Mode.BESIDE && direction.getAxis().isHorizontal()) {
            Direction facing = state.get(FACING);
            Direction toward = state.get(RIGHT) ? facing.rotateYClockwise() : facing.rotateYCounterclockwise();
            if (direction == toward) {
                return state.with(AT, At.of(Mode.BESIDE, neighborState.get(MaterialRampBlock.SEG)));
            }
        }
        return state;
    }

    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, net.minecraft.entity.player.PlayerEntity player) {
        MaterialBlocks.clientRemesh(world, pos);
        return super.onBreak(world, pos, state, player);
    }
}

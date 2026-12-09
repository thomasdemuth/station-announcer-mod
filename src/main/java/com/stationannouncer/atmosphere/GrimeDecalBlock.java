package com.stationannouncer.atmosphere;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.LichenGrower;
import net.minecraft.block.MultifaceGrowthBlock;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;

import java.util.Collection;

/**
 * A grime decal (ATMOSPHERE_PLAN.md §2.2): a vanilla multiface block, like glow lichen and sculk
 * vein. The six booleans {@code north east south west up down} come from
 * {@link MultifaceGrowthBlock} and name the SIDE OF THE CELL the decal is stuck to:
 * {@code down} = on the floor (the top of the block below), {@code up} = on the ceiling,
 * {@code north} = on the wall to the north, and so on. One air cell can carry a decal on every
 * face it touches, so a corner cell holds floor dust, wall dust and a ceiling stain at once.
 *
 * <p>No collision, replaceable (building over a decal overwrites it, like glow lichen),
 * drops nothing. It never grows: {@link #getGrower()} exists only because the superclass asks.
 *
 * <p><b>Which faces a kind allows</b> is decided by {@link #surfaces()}. The superclass calls
 * {@link #canHaveDirection} from {@code appendProperties}, i.e. from inside the
 * {@code Block} constructor, before any field of this class is assigned. So the answer cannot be
 * a constructor argument stored in a field; it is a constant returned by one of the three small
 * subclasses below ({@link AnySurface}, {@link FloorOnly}, {@link WallsAndCeiling}). A kind that
 * disallows a face has NO property for it at all (the superclass only adds properties for
 * allowed faces) - a floor-only decal's only property is {@code down}.
 *
 * <p>Variety comes from the generated multipart blockstate (weighted model lists per face), so
 * there is no variant property and nothing position-dependent in Java.
 */
public abstract class GrimeDecalBlock extends MultifaceGrowthBlock {
    /** Which faces of the cell a decal kind may sit on. */
    public enum Surfaces {
        /** floor, ceiling and all four walls */
        ANY,
        /** floor only ({@code down}) */
        FLOOR,
        /** the four walls and the ceiling ({@code up}); never the floor */
        WALLS_AND_CEILING;

        public boolean allows(Direction face) {
            return switch (this) {
                case ANY -> true;
                case FLOOR -> face == Direction.DOWN;
                case WALLS_AND_CEILING -> face != Direction.DOWN;
            };
        }
    }

    private final LichenGrower grower = new LichenGrower(this);

    protected GrimeDecalBlock(Settings settings) {
        super(settings);
    }

    /** Must return a constant: it is consulted from the superclass constructor. */
    public abstract Surfaces surfaces();

    @Override
    protected boolean canHaveDirection(Direction direction) {
        return surfaces().allows(direction);
    }

    @Override
    public LichenGrower getGrower() {
        return grower;
    }

    /** Another item builds over the decal; the same item adds a face (glow lichen's rule). */
    @Override
    public boolean canReplace(BlockState state, ItemPlacementContext context) {
        return !context.getStack().isOf(asItem()) || super.canReplace(state, context);
    }

    // ------------------------------------------------------------------ helpers for tools

    /** True if this kind may carry a decal on that face of its cell. */
    public boolean allows(Direction face) {
        return surfaces().allows(face);
    }

    /**
     * {@code base} (or this block's default state when {@code base} is not this block) with the
     * given faces switched on. Faces this kind does not allow are skipped. Returns null if no face
     * ended up on. Does NOT check support - see {@link #canStickTo}.
     */
    public BlockState withFaces(BlockState base, Collection<Direction> faces) {
        BlockState state = base != null && base.isOf(this) ? base : getDefaultState();
        boolean any = false;
        for (Direction face : faces) {
            if (allows(face)) {
                state = state.with(getProperty(face), true);
                any = true;
            }
        }
        for (Direction face : DIRECTIONS) {
            if (allows(face) && state.get(getProperty(face))) {
                any = true;
            }
        }
        return any ? state : null;
    }

    /** True if a decal on {@code face} of the cell at {@code pos} would have something to stick to. */
    public boolean canStickTo(BlockView world, BlockPos pos, Direction face) {
        return allows(face) && canGrowOn(world, face, pos.offset(face), world.getBlockState(pos.offset(face)));
    }

    // ------------------------------------------------------------------ the three shapes of kind

    /** Floor, walls and ceiling. */
    public static final class AnySurface extends GrimeDecalBlock {
        public static final MapCodec<AnySurface> CODEC = createCodec(AnySurface::new);

        public AnySurface(Settings settings) {
            super(settings);
        }

        @Override
        public Surfaces surfaces() {
            return Surfaces.ANY;
        }

        @Override
        protected MapCodec<AnySurface> getCodec() {
            return CODEC;
        }
    }

    /** Floor only: puddles, gum, oil. */
    public static final class FloorOnly extends GrimeDecalBlock {
        public static final MapCodec<FloorOnly> CODEC = createCodec(FloorOnly::new);

        public FloorOnly(Settings settings) {
            super(settings);
        }

        @Override
        public Surfaces surfaces() {
            return Surfaces.FLOOR;
        }

        @Override
        protected MapCodec<FloorOnly> getCodec() {
            return CODEC;
        }
    }

    /**
     * Whether the same grime carries on into the horizontal neighbour on that side: {@code on} = it
     * does (the decal runs to the cell edge to meet it), {@code end} = the patch or band ends here
     * (the decal tapers out before the edge). Only {@link Tapered} kinds (dust, soot) have these.
     */
    public enum Run implements StringIdentifiable {
        /** default: also what saves from before the taper see (unknown property = default) */
        ON("on"),
        END("end");

        private final String name;

        Run(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    public static final EnumProperty<Run> RUN_NORTH = EnumProperty.of("run_north", Run.class);
    public static final EnumProperty<Run> RUN_EAST = EnumProperty.of("run_east", Run.class);
    public static final EnumProperty<Run> RUN_SOUTH = EnumProperty.of("run_south", Run.class);
    public static final EnumProperty<Run> RUN_WEST = EnumProperty.of("run_west", Run.class);

    /** The run property for a horizontal direction. */
    public static EnumProperty<Run> runProperty(Direction d) {
        return switch (d) {
            case NORTH -> RUN_NORTH;
            case EAST -> RUN_EAST;
            case SOUTH -> RUN_SOUTH;
            case WEST -> RUN_WEST;
            default -> throw new IllegalArgumentException("no run property for " + d);
        };
    }

    /**
     * Floor/wall/ceiling grime that TAPERS where a patch or band ends (dust, soot). Like
     * {@link AnySurface} plus four {@code run_<side>} properties ({@link Run}): a blockstate cannot see
     * neighbours and Sodium without Indium never calls the Fabric renderer API, so "does the same grime
     * continue next door" has to live in the state; the generated multipart picks textures that run to
     * the cell edge on {@code on} sides and fade out toward {@code end} sides.
     *
     * <p><b>When two cells join</b> ({@link #joins}): same block, and the same set of faces among those
     * that touch the shared edge (floor, ceiling and the two walls perpendicular to it), at least one on.
     * Equal face sets mean both cells draw the SAME profile along the shared edge, so the seam vanishes.
     * Any mismatch counts as an end, on purpose: then both sides fade (a soft dip), never a hard cut.
     *
     * <p><b>Kept up to date</b> by {@link #getPlacementState} (item), {@link #getStateForNeighborUpdate}
     * (normal block updates), and {@link #onBlockAdded}/{@link #onStateReplaced} for writes that skip
     * shape updates (the Weathering Tool sets with FORCE_STATE, /fill pastes): the cell fixes its own
     * runs and refreshes the same-block horizontal neighbours. Old saves load with every run {@code on}
     * (the missing property's default), i.e. exactly as they looked before, until something updates them.
     */
    public static final class Tapered extends GrimeDecalBlock {
        public static final MapCodec<Tapered> CODEC = createCodec(Tapered::new);

        public Tapered(Settings settings) {
            super(settings);
        }

        @Override
        public Surfaces surfaces() {
            return Surfaces.ANY;
        }

        @Override
        protected MapCodec<Tapered> getCodec() {
            return CODEC;
        }

        @Override
        protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
            super.appendProperties(builder);
            builder.add(RUN_NORTH, RUN_EAST, RUN_SOUTH, RUN_WEST);
        }

        /** True if {@code other} (the neighbour on side {@code d}) continues this cell's grime. */
        public boolean joins(BlockState self, BlockState other, Direction d) {
            if (!other.isOf(this) || !self.isOf(this)) {
                return false;
            }
            boolean any = false;
            for (Direction f : DIRECTIONS) {
                if (f.getAxis() == d.getAxis()) {
                    continue;
                }
                BooleanProperty p = getProperty(f);
                boolean a = self.get(p);
                if (a != other.get(p)) {
                    return false;
                }
                any |= a;
            }
            return any;
        }

        /** {@code state} with its four runs recomputed from the world. */
        public BlockState withRuns(BlockView world, BlockPos pos, BlockState state) {
            if (!state.isOf(this)) {
                return state;
            }
            for (Direction d : Direction.Type.HORIZONTAL) {
                boolean on = joins(state, world.getBlockState(pos.offset(d)), d);
                state = state.with(runProperty(d), on ? Run.ON : Run.END);
            }
            return state;
        }

        @Override
        public BlockState getPlacementState(ItemPlacementContext ctx) {
            BlockState s = super.getPlacementState(ctx);
            return s == null ? null : withRuns(ctx.getWorld(), ctx.getBlockPos(), s);
        }

        @Override
        public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                    WorldAccess world, BlockPos pos, BlockPos neighborPos) {
            BlockState s = super.getStateForNeighborUpdate(state, direction, neighborState, world, pos, neighborPos);
            return withRuns(world, pos, s);
        }

        @Override
        public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
            super.onBlockAdded(state, world, pos, oldState, notify);
            if (world.isClient) {
                return;
            }
            BlockState fixed = withRuns(world, pos, state);
            if (fixed != state) {
                // re-enters here with oldState = state (same faces), which then does nothing
                world.setBlockState(pos, fixed, Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            }
            if (!oldState.isOf(this) || !sameFaces(oldState, state)) {
                refreshNeighbours(world, pos);
            }
        }

        @Override
        public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
            super.onStateReplaced(state, world, pos, newState, moved);
            if (!world.isClient && !newState.isOf(this)) {
                refreshNeighbours(world, pos);
            }
        }

        private void refreshNeighbours(World world, BlockPos pos) {
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos n = pos.offset(d);
                BlockState ns = world.getBlockState(n);
                if (ns.isOf(this)) {
                    BlockState fixed = withRuns(world, n, ns);
                    if (fixed != ns) {
                        world.setBlockState(n, fixed, Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                    }
                }
            }
        }

        private static boolean sameFaces(BlockState a, BlockState b) {
            for (Direction f : DIRECTIONS) {
                if (a.get(getProperty(f)) != b.get(getProperty(f))) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public BlockState rotate(BlockState state, BlockRotation rotation) {
            BlockState s = super.rotate(state, rotation);
            for (Direction d : Direction.Type.HORIZONTAL) {
                s = s.with(runProperty(rotation.rotate(d)), state.get(runProperty(d)));
            }
            return s;
        }

        @Override
        public BlockState mirror(BlockState state, BlockMirror mirror) {
            BlockState s = super.mirror(state, mirror);
            for (Direction d : Direction.Type.HORIZONTAL) {
                s = s.with(runProperty(mirror.apply(d)), state.get(runProperty(d)));
            }
            return s;
        }
    }

    /** Walls and ceiling: rust streaks, efflorescence. */
    public static final class WallsAndCeiling extends GrimeDecalBlock {
        public static final MapCodec<WallsAndCeiling> CODEC = createCodec(WallsAndCeiling::new);

        public WallsAndCeiling(Settings settings) {
            super(settings);
        }

        @Override
        public Surfaces surfaces() {
            return Surfaces.WALLS_AND_CEILING;
        }

        @Override
        protected MapCodec<WallsAndCeiling> getCodec() {
            return CODEC;
        }
    }
}

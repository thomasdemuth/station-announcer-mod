package com.stationannouncer.block;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.MapColor;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A 90 degree corner for the MTR London Underground addon's ceiling "Station
 * Light" (same rails, lamp strip and light level 15). FACING is the first arm;
 * the second arm is FACING turned clockwise, so the four states are the four
 * corners (north+east, east+south, south+west, west+north).
 *
 * Placement turns toward the neighbours a light run already reaches from (an
 * LU station light lying along that axis, or another corner pointing back);
 * otherwise the corner bends toward the quarter of the cell that was clicked.
 * Sneaking skips the neighbour check. Works without the LU addon installed —
 * it only looks the LU block up by id.
 *
 * Assets: tools/gen_station_light_corner.py.
 */
public class StationLightCornerBlock extends FacingDecorBlock {
    private static final Identifier LU_STATION_LIGHT = new Identifier("londonunderground", "station_light");

    public static final StationLightCornerBlock BLOCK = new StationLightCornerBlock(
            AbstractBlock.Settings.create().mapColor(MapColor.WHITE).strength(1.0f)
                    .sounds(BlockSoundGroup.METAL).luminance(state -> 15).nonOpaque());
    public static final Item ITEM = new BlockItem(BLOCK, new Item.Settings());

    public static void register() {
        Registry.register(Registries.BLOCK, StationAnnouncer.id("station_light_corner"), BLOCK);
        Registry.register(Registries.ITEM, StationAnnouncer.id("station_light_corner"), ITEM);
        ModContent.DECORATION_ENTRIES.add(ITEM);
    }

    public StationLightCornerBlock(Settings settings) {
        // NORTH = arms north and east: rails x 6..10 down the north arm, z 6..10 along the east arm.
        super(settings, VoxelShapes.union(
                Block.createCuboidShape(6, 14.5, 0, 10, 16, 10),
                Block.createCuboidShape(6, 14.5, 6, 16, 16, 10)));
    }

    /** True when this state's corner has an arm pointing toward {@code dir}. */
    public static boolean hasArm(BlockState state, Direction dir) {
        Direction first = state.get(FACING);
        return dir == first || dir == first.rotateYClockwise();
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        Vec3d hit = context.getHitPos();
        double fx = clamp01(hit.x - pos.getX()) - 0.5;
        double fz = clamp01(hit.z - pos.getZ()) - 0.5;

        boolean[] linked = new boolean[4]; // by Direction.getHorizontal()
        if (!context.shouldCancelInteraction()) {
            for (Direction dir : Direction.Type.HORIZONTAL) {
                linked[dir.getHorizontal()] = reachesFrom(world.getBlockState(pos.offset(dir)), dir.getOpposite());
            }
        }

        // Best of the four corners: linked arms first, then the clicked quarter.
        Direction best = Direction.NORTH;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Direction first : Direction.Type.HORIZONTAL) {
            Direction second = first.rotateYClockwise();
            double score = 0;
            if (linked[first.getHorizontal()]) score += 10;
            if (linked[second.getHorizontal()]) score += 10;
            score += toward(first, fx, fz) + toward(second, fx, fz);
            if (score > bestScore) {
                bestScore = score;
                best = first;
            }
        }
        return getDefaultState().with(FACING, best);
    }

    /** Does the block in a neighbouring cell carry a light run up to the face that looks {@code back} at us? */
    private boolean reachesFrom(BlockState neighbor, Direction back) {
        if (neighbor.isOf(this)) {
            return hasArm(neighbor, back);
        }
        if (Registries.BLOCK.getId(neighbor.getBlock()).equals(LU_STATION_LIGHT)) {
            // LU "facing": false = runs north-south, true = runs east-west.
            Property<?> p = neighbor.getBlock().getStateManager().getProperty("facing");
            boolean eastWest = p instanceof BooleanProperty b && neighbor.get(b);
            return eastWest == (back.getAxis() == Direction.Axis.X);
        }
        return false;
    }

    private static double toward(Direction dir, double fx, double fz) {
        return dir.getOffsetX() * fx + dir.getOffsetZ() * fz;
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }
}

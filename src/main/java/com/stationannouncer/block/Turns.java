package com.stationannouncer.block;

import com.stationannouncer.StationAnnouncer;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.Direction;

import java.util.HashMap;
import java.util.Map;

/**
 * Turning and flipping for every block of ours, so Axiom, structure blocks, /place and anything
 * else that calls the game's own {@code BlockState.rotate} / {@code mirror} turns our blocks
 * instead of leaving them facing the old way. Most of our blocks never wrote those methods; this
 * fills them in from the properties ({@code mixin/AbstractBlockStateTurnMixin} calls it with the
 * state before and after the block's own answer):
 * <ul>
 * <li>a horizontal direction (facing) and a horizontal axis turn; {@code rotation} 0–15 turns;</li>
 * <li>four properties named for north / east / south / west (also with a prefix, {@code edge_north})
 * trade values;</li>
 * <li>flipping a block that has a facing swaps its {@code left} / {@code right} properties and
 * values (seen from the block, a mirror image has them the other way round).</li>
 * </ul>
 * A property the block's own method already changed is left alone, and a block that changed
 * anything other than a direction is taken to know what it is doing.
 */
public final class Turns {
    private static final String[] CARDINALS = {"north", "east", "south", "west"};
    private static final BlockRotation[] QUARTERS = {BlockRotation.NONE, BlockRotation.CLOCKWISE_90, BlockRotation.CLOCKWISE_180,
            BlockRotation.COUNTERCLOCKWISE_90};
    /** How many ways a block can be turned and flipped about the vertical: 4 quarter turns × flipped or not. */
    public static final int WAYS = 8;

    private Turns() {
    }

    public static boolean ours(Block block) {
        return StationAnnouncer.MOD_ID.equals(Registries.BLOCK.getId(block).getNamespace());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState with(BlockState state, Property property, Object value) {
        return property.getValues().contains(value) ? state.with(property, (Comparable) value) : state;
    }

    /** True when the block's own method changed something that is not a plain direction: it handles itself. */
    private static boolean selfHandled(BlockState before, BlockState after) {
        if (before == after) {
            return false;
        }
        if (before.getBlock() != after.getBlock()) {
            return true;
        }
        for (Property<?> property : before.getProperties()) {
            Object was = before.get(property);
            if (was != after.get(property) && !(was instanceof Direction) && !(was instanceof Direction.Axis)) {
                return true;
            }
        }
        return false;
    }

    /** The four properties of each north/east/south/west family, by the name with the direction cut out. */
    private static Map<String, Property<?>[]> families(BlockState state) {
        Map<String, Property<?>[]> families = null;
        for (Property<?> property : state.getProperties()) {
            String name = property.getName();
            for (int i = 0; i < 4; i++) {
                String cardinal = CARDINALS[i];
                boolean whole = name.equals(cardinal);
                if (whole || name.endsWith("_" + cardinal) || name.startsWith(cardinal + "_")) {
                    if (families == null) {
                        families = new HashMap<>();
                    }
                    String key = whole ? "" : name.endsWith("_" + cardinal) ? name.substring(0, name.length() - cardinal.length()) + "*"
                            : "*" + name.substring(cardinal.length());
                    families.computeIfAbsent(key, k -> new Property<?>[4])[i] = property;
                    break;
                }
            }
        }
        return families;
    }

    /** Moves each family's values: what was at side {@code i} goes to side {@code to[i]}. */
    private static BlockState shuffle(BlockState before, BlockState after, BlockState out, int[] to) {
        Map<String, Property<?>[]> families = families(before);
        if (families == null) {
            return out;
        }
        for (Property<?>[] family : families.values()) {
            boolean usable = true;
            for (int i = 0; i < 4 && usable; i++) {
                usable = family[i] != null && family[i].getType() == family[0].getType() && before.get(family[i]) == after.get(family[i]);
            }
            if (!usable) {
                continue;
            }
            for (int i = 0; i < 4; i++) {
                out = with(out, family[to[i]], before.get(family[i]));
            }
        }
        return out;
    }

    public static BlockState rotate(BlockState before, BlockState after, BlockRotation rotation) {
        if (rotation == BlockRotation.NONE || selfHandled(before, after)) {
            return after;
        }
        BlockState out = after;
        boolean quarter = rotation == BlockRotation.CLOCKWISE_90 || rotation == BlockRotation.COUNTERCLOCKWISE_90;
        for (Property<?> property : before.getProperties()) {
            Object value = before.get(property);
            if (value != after.get(property)) {
                continue;
            }
            if (value instanceof Direction direction && direction.getAxis().isHorizontal()) {
                out = with(out, property, rotation.rotate(direction));
            } else if (value instanceof Direction.Axis axis && axis != Direction.Axis.Y && quarter) {
                out = with(out, property, axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X);
            } else if (value instanceof ElRun run && quarter) {
                out = with(out, property, run == ElRun.XZ ? ElRun.ZX : run == ElRun.ZX ? ElRun.XZ : run);
            } else if (property == Properties.ROTATION) {
                out = with(out, property, rotation.rotate((Integer) value, 16));
            }
        }
        int steps = rotation == BlockRotation.CLOCKWISE_90 ? 1 : rotation == BlockRotation.CLOCKWISE_180 ? 2 : 3;
        return shuffle(before, after, out, new int[]{steps % 4, (1 + steps) % 4, (2 + steps) % 4, (3 + steps) % 4});
    }

    public static BlockState mirror(BlockState before, BlockState after, BlockMirror mirror) {
        if (mirror == BlockMirror.NONE || selfHandled(before, after)) {
            return after;
        }
        BlockState out = after;
        boolean facing = false;
        for (Property<?> property : before.getProperties()) {
            Object value = before.get(property);
            if (value instanceof Direction direction && direction.getAxis().isHorizontal()) {
                facing = true;
                if (value == after.get(property)) {
                    out = with(out, property, mirror.apply(direction));
                }
            } else if (property == Properties.ROTATION && value == after.get(property)) {
                out = with(out, property, mirror.mirror((Integer) value, 16));
            }
        }
        // LEFT_RIGHT turns north into south, FRONT_BACK east into west.
        out = shuffle(before, after, out, mirror == BlockMirror.LEFT_RIGHT ? new int[]{2, 1, 0, 3} : new int[]{0, 3, 2, 1});
        if (!facing) {
            return out;
        }
        for (Property<?> property : before.getProperties()) {
            Object value = before.get(property);
            if (value != after.get(property)) {
                continue;
            }
            String name = property.getName();
            String other = swapSides(name);
            if (other != null) {
                Property<?> partner = before.getBlock().getStateManager().getProperty(other);
                if (partner != null && partner.getType() == property.getType() && before.get(partner) == after.get(partner)) {
                    out = with(out, property, before.get(partner));
                }
            } else if (value instanceof Enum<?> named) {
                String swapped = swapSides(named.name().toLowerCase(java.util.Locale.ROOT));
                if (swapped != null) {
                    for (Object candidate : property.getValues()) {
                        if (candidate instanceof Enum<?> e && e.name().toLowerCase(java.util.Locale.ROOT).equals(swapped)) {
                            out = with(out, property, candidate);
                            break;
                        }
                    }
                }
            }
        }
        return out;
    }

    /** "left_post" ↔ "right_post", "wall_left" ↔ "wall_right"; null when the name has neither. */
    private static String swapSides(String name) {
        if (name.contains("left")) {
            return name.replace("left", "right");
        }
        if (name.contains("right")) {
            return name.replace("right", "left");
        }
        return null;
    }

    /**
     * {@code /turnaudit} (level 2): every state of every block of ours is turned and flipped; reports the
     * blocks where four quarter turns, a turn and back, or two flips do not give the state back, and
     * the ones no turn changes at all (the full lists go to the log).
     */
    public static void register() {
        net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                net.minecraft.server.command.CommandManager.literal("turnaudit").requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> {
                            java.util.List<String> broken = new java.util.ArrayList<>();
                            java.util.List<String> fixed = new java.util.ArrayList<>();
                            java.util.List<String> unflipped = new java.util.ArrayList<>();
                            int blocks = 0, turning = 0, states = 0;
                            for (Block block : Registries.BLOCK) {
                                if (!ours(block)) {
                                    continue;
                                }
                                blocks++;
                                boolean turns = false, flips = false;
                                String problem = null;
                                for (BlockState state : block.getStateManager().getStates()) {
                                    states++;
                                    BlockState cw = state.rotate(BlockRotation.CLOCKWISE_90);
                                    BlockState lr = state.mirror(BlockMirror.LEFT_RIGHT);
                                    BlockState fb = state.mirror(BlockMirror.FRONT_BACK);
                                    turns |= cw != state;
                                    flips |= lr != state || fb != state;
                                    if (problem != null) {
                                        continue;
                                    }
                                    if (cw.rotate(BlockRotation.CLOCKWISE_90).rotate(BlockRotation.CLOCKWISE_90).rotate(BlockRotation.CLOCKWISE_90) != state) {
                                        problem = "4 quarter turns";
                                    } else if (cw.rotate(BlockRotation.COUNTERCLOCKWISE_90) != state) {
                                        problem = "turn and back";
                                    } else if (cw.rotate(BlockRotation.CLOCKWISE_90) != state.rotate(BlockRotation.CLOCKWISE_180)) {
                                        problem = "half turn";
                                    } else if (lr.mirror(BlockMirror.LEFT_RIGHT) != state || fb.mirror(BlockMirror.FRONT_BACK) != state) {
                                        problem = "two flips";
                                    } else if (lr.rotate(BlockRotation.CLOCKWISE_180) != fb) {
                                        problem = "flip + half turn is not the other flip";
                                    }
                                    if (problem != null) {
                                        problem += " at " + state;
                                    }
                                }
                                String id = Registries.BLOCK.getId(block).getPath();
                                if (problem != null) {
                                    broken.add(id + " (" + problem + ")");
                                }
                                if (turns) {
                                    turning++;
                                    if (!flips) {
                                        unflipped.add(id);
                                    }
                                } else if (!block.getStateManager().getProperties().isEmpty()) {
                                    fixed.add(id);
                                }
                            }
                            StationAnnouncer.LOGGER.info("turnaudit: broken {}", broken);
                            StationAnnouncer.LOGGER.info("turnaudit: have properties but never turn {}", fixed);
                            StationAnnouncer.LOGGER.info("turnaudit: turn but never flip {}", unflipped);
                            String line = blocks + " blocks, " + states + " states: " + turning + " turn, " + fixed.size()
                                    + " have properties but never turn, " + unflipped.size() + " turn but never flip, " + broken.size() + " broken"
                                    + (broken.isEmpty() ? "" : " " + broken.subList(0, Math.min(6, broken.size())));
                            context.getSource().sendFeedback(() -> net.minecraft.text.Text.literal(line), false);
                            return broken.size();
                        })));
    }

    // ------------------------------------------------- the 8 ways, for things that carry a direction of their own

    /** {@code state} flipped east–west first (ways 4–7), then turned {@code way & 3} quarter turns clockwise. */
    public static BlockState apply(BlockState state, int way) {
        BlockState out = way >= 4 ? state.mirror(BlockMirror.FRONT_BACK) : state;
        return out.rotate(QUARTERS[way & 3]);
    }

    /** A packed pixel offset ({@link Nudge#pack} without the block) put through the same way. */
    public static int apply(int packed, int way) {
        int dx = (byte) (packed >> 16);
        int dy = (byte) (packed >> 8);
        int dz = (byte) packed;
        if (way >= 4) {
            dx = -dx;
        }
        for (int i = way & 3; i > 0; i--) {
            int x = dx;
            dx = -dz;
            dz = x;
        }
        return (dx & 0xFF) << 16 | (dy & 0xFF) << 8 | (dz & 0xFF);
    }

    /** The way a FACING + FLIPPED pair stands for (north, not flipped = 0 = as stored). */
    public static int way(Direction facing, boolean flipped) {
        int quarters = switch (facing) {
            case EAST -> 1;
            case SOUTH -> 2;
            case WEST -> 3;
            default -> 0;
        };
        return (flipped ? 4 : 0) | quarters;
    }
}

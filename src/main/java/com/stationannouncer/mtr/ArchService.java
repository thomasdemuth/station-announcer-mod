package com.stationannouncer.mtr;

import com.stationannouncer.StationAnnouncer;
import net.minecraft.block.BlockState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.simulation.Simulator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Server side of the Arch Bridge Creator: two clicked nodes PICK the track
 * (plus, in Auto, its parallel tracks — the bridge creator's detection), the
 * pick goes to the client for the ghost, and Build plans it with
 * {@link ArchBuilder} against the real world and hands it to the shared
 * sliced applier with its own undo slot.
 */
public final class ArchService {
    public static final String SLOT = "arch";

    /** A picked track: the reference line (first node first) and the sideways span of all its tracks. */
    public record Pick(ServerWorld world, SweepGeometry.Polyline path, double trackMin, double trackMax) {
    }

    private static final Map<UUID, Pick> PENDING = new HashMap<>();

    private ArchService() {
    }

    public static boolean allowed(ServerPlayerEntity player) {
        return player.isCreative() || player.hasPermissionLevel(2);
    }

    /** Two nodes clicked: find the companions, remember the pick, send it to the client. */
    public static void pickRail(ServerPlayerEntity player, Rail rail, BlockPos firstNode, ArchSpec spec) {
        if (!allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.sweep.not_allowed"), true);
            return;
        }
        ServerWorld world = player.getServerWorld();
        SweepGeometry.PathFn path = SweepService.railPath(rail, firstNode);
        if (path.length() / SweepService.SAMPLE_STEP + 1 > SweepService.MAX_POINTS) {
            player.sendMessage(Text.translatable("msg.station_announcer.sweep.track_too_long",
                    (int) ((SweepService.MAX_POINTS - 1) * SweepService.SAMPLE_STEP)), true);
            return;
        }
        SweepGeometry.Polyline line = SweepGeometry.Polyline.sample(path, SweepService.SAMPLE_STEP);
        RailMath reference = rail.railMath;
        Simulator simulator = spec.trackMode == ArchSpec.TrackMode.AUTO ? BridgeService.simulatorFor(world) : null;
        if (simulator == null) {
            finishPick(player, new Pick(world, line, 0, 0));
            return;
        }
        String selfId = rail.getHexId();
        int reach = spec.trackReach;
        MinecraftServer server = world.getServer();
        UUID owner = player.getUuid();
        simulator.run(() -> {
            List<RailMath> nearby = new ArrayList<>();
            try {
                for (Rail other : simulator.railIdMap.values()) {
                    if (!other.getHexId().equals(selfId) && BridgeService.boxesOverlap(reference, other.railMath, reach)) {
                        nearby.add(other.railMath);
                    }
                }
            } catch (Throwable t) {
                StationAnnouncer.LOGGER.warn("Arch bridge: rail scan failed", t);
            }
            server.execute(() -> {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(owner);
                if (p == null) {
                    return;
                }
                List<BridgeBuilder.Path> candidates = new ArrayList<>();
                for (RailMath rm : nearby) {
                    candidates.add(new BridgeService.RailPath(rm));
                }
                List<BridgeBuilder.Path> companions = BridgeBuilder.detectCompanions(
                        new BridgeService.RailPath(reference), candidates, reach);
                double[] range = lateralRange(line, companions);
                finishPick(p, new Pick(world, line, range[0], range[1]));
            });
        });
    }

    private static void finishPick(ServerPlayerEntity player, Pick pick) {
        PENDING.put(player.getUuid(), pick);
        ArchBridge.sendPick(player, pick);
    }

    /**
     * Sideways extent of the companion tracks around the reference, + = right
     * of travel: each companion's median offset over the stretch beside it.
     */
    static double[] lateralRange(SweepGeometry.Polyline ref, List<BridgeBuilder.Path> companions) {
        double min = 0, max = 0;
        double length = ref.length();
        for (BridgeBuilder.Path c : companions) {
            SweepGeometry.Polyline other = SweepGeometry.Polyline.sample(SweepMapper.pathOf(c), 1.0);
            List<Double> offsets = new ArrayList<>();
            for (double d = 0; d <= length; d += 1.0) {
                double[] a = ref.at(d);
                double[] b = ref.at(Math.min(length, d + 0.5));
                double[] a0 = ref.at(Math.max(0, d - 0.5));
                double tx = b[0] - a0[0], tz = b[2] - a0[2];
                double len = Math.sqrt(tx * tx + tz * tz);
                if (len < 1e-9) {
                    continue;
                }
                tx /= len;
                tz /= len;
                double bestD = Double.MAX_VALUE, lat = 0, lon = 0;
                for (int i = 0; i < other.size(); i++) {
                    double dx = other.x[i] - a[0], dz = other.z[i] - a[2];
                    double dd = dx * dx + dz * dz;
                    if (dd < bestD) {
                        bestD = dd;
                        lon = dx * tx + dz * tz;
                        lat = dx * -tz + dz * tx;
                    }
                }
                if (Math.abs(lon) <= 1.5) {
                    offsets.add(lat);
                }
            }
            if (offsets.isEmpty()) {
                continue;
            }
            double[] sorted = offsets.stream().mapToDouble(Double::doubleValue).toArray();
            Arrays.sort(sorted);
            double median = sorted[sorted.length / 2];
            min = Math.min(min, median);
            max = Math.max(max, median);
        }
        return new double[]{min, max};
    }

    public static void cancelPending(UUID owner) {
        PENDING.remove(owner);
    }

    /** Build pressed: plan against the real world along the pick the client previewed. */
    public static void buildPending(ServerPlayerEntity player, ArchSpec spec) {
        if (!allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.sweep.not_allowed"), true);
            return;
        }
        Pick pick = PENDING.get(player.getUuid());
        if (pick == null || pick.world() != player.getServerWorld()) {
            player.sendMessage(Text.translatable("msg.station_announcer.sweep.no_track"), true);
            return;
        }
        if (build(player, pick, spec)) {
            PENDING.remove(player.getUuid());
            ArchBridge.sendClear(player);
        }
    }

    /** {@code /archbridge line}: a straight test track, optionally with a second track {@code spacing} to its right. */
    public static void pickLine(ServerPlayerEntity player, BlockPos from, BlockPos to, double spacing) {
        SweepGeometry.Polyline line = SweepGeometry.Polyline.sample(new SweepGeometry.Line(
                from.getX() + 0.5, from.getY(), from.getZ() + 0.5, to.getX() + 0.5, to.getY(), to.getZ() + 0.5),
                SweepService.SAMPLE_STEP);
        finishPick(player, new Pick(player.getServerWorld(), line, Math.min(0, spacing), Math.max(0, spacing)));
    }

    static boolean build(ServerPlayerEntity player, Pick pick, ArchSpec spec) {
        if (EarthworksService.isBusy(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.earthworks.busy"), true);
            return false;
        }
        long started = System.nanoTime();
        ArchBuilder.Result r;
        try {
            r = ArchBuilder.plan(new EarthworksService.WorldView(pick.world()), pick.path(), pick.trackMin(),
                    pick.trackMax(), spec.copy());
        } catch (Throwable t) {
            StationAnnouncer.LOGGER.error("Arch bridge: planning failed", t);
            player.sendMessage(Text.translatable("msg.station_announcer.earthworks.failed"), true);
            return false;
        }
        if (r.tooBig()) {
            player.sendMessage(Text.literal("Arch too big — over " + ArchBuilder.MAX_CHANGES + " blocks"), false);
            return false;
        }
        Map<BlockPos, BlockState> changes = r.changes();
        if (changes.isEmpty()) {
            player.sendMessage(Text.literal(r.warnings().isEmpty() ? "Nothing to build here" : r.warnings().get(0)), true);
            return false;
        }
        String summary = String.format(java.util.Locale.ROOT, "Arch bridge: %d blocks · span %.0f · crown %+d over the rail",
                changes.size(), r.span(), r.crown() - r.railMid());
        if (r.kept() > 0) {
            summary += " · kept " + r.kept() + " existing blocks";
        }
        StationAnnouncer.LOGGER.info("Arch bridge: {} planned {} blocks (span {}, feet {}/{}, crown {}) in {} ms",
                player.getName().getString(), changes.size(), Math.round(r.span()), r.footA(), r.footB(), r.crown(),
                (System.nanoTime() - started) / 1_000_000);
        EarthworksService.submit(player.getUuid(), pick.world(), changes, summary, true, SLOT);
        return true;
    }

    public static void undo(ServerPlayerEntity player) {
        EarthworksService.undo(player, SLOT);
    }
}

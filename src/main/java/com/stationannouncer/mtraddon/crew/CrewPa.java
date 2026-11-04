package com.stationannouncer.mtraddon.crew;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.AbstractPaBlockEntity;
import com.stationannouncer.mixin.SidingVehiclesAccessor;
import com.stationannouncer.mtraddon.disruption.MtrSimulators;
import com.stationannouncer.net.AnnouncerNetworking;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Vehicle;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CONDUCTOR PA MIC (CONDUCTOR_PLAN.md §3.5): a crew member picks a phrase on the client
 * ({@code client.mtraddon.crew.ConductorPaScreen}, tokens already filled there) and it is
 * spoken + shown to every player riding the train, plus — while the train stands — players
 * within {@link #PLATFORM_RADIUS} blocks of any of its cars (the platform).
 *
 * <h2>Wire</h2>
 * {@link #PA_C2S} {@code crew_pa}: {@code String text} (≤ {@link #MAX_TEXT}).
 *
 * <h2>Threads</h2>
 * The packet is validated on the SERVER thread (crew membership: {@link CrewService#isCrewAboard},
 * rate limit). The vehicle (riders, moving, car positions) is read on its dimension's SIMULATOR
 * thread through {@code simulator.run}, only plain values cross back, and the announcement packets
 * go out on the server thread again. Delivery reuses the PA announce packet
 * ({@link AnnouncerNetworking#sendAnnouncement}): no chime, not queued (a conductor talks now).
 */
public final class CrewPa {
    public static final Identifier PA_C2S = StationAnnouncer.id("crew_pa");
    public static final int MAX_TEXT = 256;
    private static final long COOLDOWN_MILLIS = 3_000;
    private static final double PLATFORM_RADIUS = 24;

    private static final Map<UUID, Long> LAST_SENT = new ConcurrentHashMap<>();

    private CrewPa() {
    }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(PA_C2S, (server, player, handler, buf, sender) -> {
            String text = buf.readString(MAX_TEXT).trim();
            server.execute(() -> speak(server, player, text));
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> LAST_SENT.remove(handler.player.getUuid()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_SENT.clear());
    }

    private static void speak(MinecraftServer server, ServerPlayerEntity player, String text) {
        UUID uuid = player.getUuid();
        if (text.isEmpty() || !CrewService.isCrewAboard(uuid)) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_SENT.get(uuid);
        if (last != null && now - last < COOLDOWN_MILLIS) {
            return;
        }
        LAST_SENT.put(uuid, now);
        String capped = text.length() > AbstractPaBlockEntity.MAX_TEXT_LENGTH
                ? text.substring(0, AbstractPaBlockEntity.MAX_TEXT_LENGTH) : text;
        long vehicleId = CrewService.vehicleOf(uuid);
        ServerWorld world = player.getServerWorld();
        Simulator simulator = simulatorFor(world);
        if (simulator == null || vehicleId == 0) {
            deliver(server, world, player, capped, List.of(uuid), true, List.of());
            return;
        }
        simulator.run(() -> {
            List<UUID> riders = new ArrayList<>();
            List<double[]> cars = new ArrayList<>();
            boolean[] moving = {true};
            try {
                Vehicle vehicle = find(simulator, vehicleId);
                if (vehicle != null) {
                    vehicle.vehicleExtraData.iterateRidingEntities(entity -> riders.add(entity.uuid));
                    moving[0] = vehicle.isMoving();
                    if (!moving[0]) {
                        vehicle.getVehicleCarsAndPositions().forEach(car -> car.right().forEach(bogies -> {
                            Vector a = bogies.left();
                            Vector b = bogies.right();
                            cars.add(new double[]{(a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2});
                        }));
                    }
                }
            } catch (Exception e) {
                // MTR data changing under us: deliver to whoever we found
            }
            if (!riders.contains(uuid)) {
                riders.add(uuid);
            }
            server.execute(() -> deliver(server, world, player, capped, riders, moving[0], cars));
        });
    }

    /** Server thread: riders at full volume, platform players (train standing) a little quieter. */
    private static void deliver(MinecraftServer server, ServerWorld world, ServerPlayerEntity speaker, String text,
                                List<UUID> riders, boolean moving, List<double[]> cars) {
        for (UUID rider : riders) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(rider);
            if (player != null) {
                AnnouncerNetworking.sendAnnouncement(player, text, 1.0f, player.getBlockPos(), true, false, "", false);
            }
        }
        if (moving || cars.isEmpty()) {
            return;
        }
        double r2 = PLATFORM_RADIUS * PLATFORM_RADIUS;
        for (ServerPlayerEntity player : world.getPlayers()) {
            if (riders.contains(player.getUuid())) {
                continue;
            }
            for (double[] car : cars) {
                double dx = player.getX() - car[0];
                double dy = player.getY() - car[1];
                double dz = player.getZ() - car[2];
                if (dx * dx + dy * dy + dz * dz <= r2) {
                    AnnouncerNetworking.sendAnnouncement(player, text, 0.8f, speaker.getBlockPos(), true, false, "", false);
                    break;
                }
            }
        }
    }

    /** Simulator thread. */
    private static Vehicle find(Simulator simulator, long vehicleId) {
        for (Siding siding : simulator.sidings) {
            for (Vehicle vehicle : ((SidingVehiclesAccessor) (Object) siding).stationAnnouncer$getVehicles()) {
                if (vehicle.getId() == vehicleId) {
                    return vehicle;
                }
            }
        }
        return null;
    }

    private static Simulator simulatorFor(ServerWorld world) {
        ObjectImmutableList<Simulator> simulators = MtrSimulators.get();
        if (simulators == null) {
            return null;
        }
        String id;
        try {
            id = org.mtr.mod.Init.getWorldId(new org.mtr.mapping.holder.World(world));
        } catch (Throwable t) {
            return null;
        }
        for (Simulator simulator : simulators) {
            if (simulator.dimension.equals(id)) {
                return simulator;
            }
        }
        return null;
    }
}

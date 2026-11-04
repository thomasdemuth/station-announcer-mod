package com.stationannouncer.client.mtraddon.crew;

import com.stationannouncer.block.ZebraBoardBlock;
import com.stationannouncer.client.StationAnnouncerKeys;
import com.stationannouncer.client.mtraddon.cab.CabCamera;
import com.stationannouncer.client.mtraddon.cab.CabHud;
import com.stationannouncer.client.mtraddon.cab.CabSnapshot;
import com.stationannouncer.mtraddon.crew.CrewProtocol;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.Camera;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.util.InputUtil;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;
import java.util.HashMap;
import java.util.Map;

/**
 * Client half of the conductor (CONDUCTOR_PLAN.md §3.2), the guard's NYCT ritual at a station:
 *
 * <ol>
 *   <li><b>Window.</b> The first lean (CabCamera) as guard pulls the window down (trapdoor sound,
 *       {@link CrewProtocol#ACT_WINDOW_DOWN}); the head goes out a moment later. The window goes back
 *       up by itself once the train is under way (and not leaning). The server's door rule
 *       ({@code crew.doorsNeedWindow}) reads it.</li>
 *   <li><b>Zebra board.</b> Once stopped at a platform, the blocks around the guard are scanned for a
 *       {@link ZebraBoardBlock}: none = no check ({@link CrewProtocol#ACT_BERTH_NONE}); one = it must be
 *       pointed at before the doors open — looking straight at it (from the leaned camera) for
 *       {@link #POINT_TICKS} ticks points (off-hand swing, click, {@link CrewProtocol#ACT_POINTED}).</li>
 *   <li><b>Doors.</b> MTR's own door key (open, then close REAR part, then FRONT part — the server
 *       counts the presses), and the reopen key here (default Right arrow, beside MTR's Left-arrow
 *       door key).</li>
 * </ol>
 *
 * <p>Also mirrors the closed door parts of every nearby train ({@link CrewProtocol#DOOR_PARTS_S2C})
 * for {@code RenderVehiclesDoorPartsMixin}. Client thread only; cleared on disconnect.</p>
 */
@Environment(EnvType.CLIENT)
public final class ConductorClient {
    /** Ticks of looking at the zebra board that count as pointing. */
    private static final int POINT_TICKS = 8;
    /** Ticks stopped at a platform before the berth scan runs. */
    private static final int SETTLE_TICKS = 10;
    private static final int BERTH_RADIUS = 12;
    private static final int BERTH_HEIGHT = 4;
    private static final double POINT_REACH = 24;
    /** A door-part mask not refreshed for this long is forgotten (the server resends every second). */
    private static final long PARTS_STALE_MILLIS = 3000;

    private static KeyBinding reopenKey;
    /** Guard last tick: on (re)gaining the role the window state is sent again (the server keeps the old one). */
    private static boolean wasGuard;

    private static boolean windowDown;
    private static long windowVehicle;
    private static int movingTicks;

    private static int stoppedTicks;
    /** Berth report for the current stop: 0 not yet, else the ACT_* sent. */
    private static byte berth;
    private static int pointTicks;

    private record Parts(int split, int mask, long at) {
    }

    private static final Map<Long, Parts> PARTS = new HashMap<>();

    private ConductorClient() {
    }

    public static void register() {
        reopenKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.station_announcer.crew_reopen", InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT, StationAnnouncerKeys.CATEGORY));
        ClientPlayNetworking.registerGlobalReceiver(CrewProtocol.DOOR_PARTS_S2C, (client, handler, buf, sender) -> {
            long vehicleId = buf.readLong();
            int split = buf.readVarInt();
            int mask = buf.readByte();
            client.execute(() -> {
                if (mask == 0) {
                    PARTS.remove(vehicleId);
                } else {
                    PARTS.put(vehicleId, new Parts(split, mask, System.currentTimeMillis()));
                }
            });
        });
        ClientTickEvents.END_CLIENT_TICK.register(ConductorClient::tick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(ConductorClient::clear));
    }

    private static void clear() {
        windowDown = false;
        windowVehicle = 0;
        wasGuard = false;
        movingTicks = 0;
        stoppedTicks = 0;
        berth = 0;
        pointTicks = 0;
        PARTS.clear();
    }

    public static Text reopenKeyName() {
        return reopenKey == null ? Text.literal("?") : reopenKey.getBoundKeyLocalizedText();
    }

    // ---------------------------------------------------------------- doors

    /** Any train nearby has a closed door part (cheap gate for the render mixin). */
    public static boolean anyPartsClosed() {
        return !PARTS.isEmpty();
    }

    /**
     * Whether this car's doors are drawn shut: cars BEHIND the guard's car (in the direction of
     * travel: not reversed, car 0 leads) form the rear part; the guard's car and those ahead the front.
     */
    public static boolean carClosed(long vehicleId, int car, boolean reversed) {
        Parts parts = PARTS.get(vehicleId);
        if (parts == null) {
            return false;
        }
        if (System.currentTimeMillis() - parts.at > PARTS_STALE_MILLIS) {
            PARTS.remove(vehicleId);
            return false;
        }
        boolean rear = reversed ? car < parts.split : car > parts.split;
        return (parts.mask & (rear ? CrewProtocol.PART_REAR : CrewProtocol.PART_FRONT)) != 0;
    }

    // --------------------------------------------------------------- window

    /**
     * Called by CabCamera when a lean starts: as guard with the window up, pull it down now and
     * return true (the head waits a moment); otherwise false.
     */
    public static boolean pullWindowIfUp(MinecraftClient client) {
        if (!CrewView.isGuard() || windowDown) {
            return false;
        }
        setWindow(client, true);
        return true;
    }

    public static boolean windowDown() {
        return windowDown && CrewView.isGuard();
    }

    private static void setWindow(MinecraftClient client, boolean down) {
        windowDown = down;
        windowVehicle = down ? CrewView.vehicleId() : 0;
        send(down ? CrewProtocol.ACT_WINDOW_DOWN : CrewProtocol.ACT_WINDOW_UP);
        client.getSoundManager().play(PositionedSoundInstance.master(
                down ? SoundEvents.BLOCK_IRON_TRAPDOOR_OPEN : SoundEvents.BLOCK_IRON_TRAPDOOR_CLOSE,
                down ? 1.25f : 1.15f, 0.5f));
    }

    // ----------------------------------------------------------------- tick

    private static void tick(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            return;
        }
        boolean guard = CrewView.isGuard();
        if (guard && !wasGuard) {
            send(windowDown ? CrewProtocol.ACT_WINDOW_DOWN : CrewProtocol.ACT_WINDOW_UP);
            if (windowDown) {
                windowVehicle = CrewView.vehicleId();
            }
        }
        wasGuard = guard;
        boolean reopen = false;
        while (reopenKey.wasPressed()) {
            reopen = true;
        }
        if (!guard) {
            if (windowDown) {
                windowDown = false; // role gone: the next role starts with the window up
                windowVehicle = 0;
            }
            stoppedTicks = 0;
            berth = 0;
            return;
        }
        if (windowDown && windowVehicle != CrewView.vehicleId()) {
            setWindow(client, false);
        }
        if (reopen) {
            send(CrewProtocol.ACT_REOPEN);
        }
        CabSnapshot snap = CabHud.current();
        double speed = snap == null ? 0 : snap.speedKph;
        // Window back up once under way (NYCT: after the train clears the platform).
        movingTicks = speed > 15 && !CabCamera.isLeaning() ? movingTicks + 1 : 0;
        if (windowDown && movingTicks > 40) {
            setWindow(client, false);
        }
        // Berth check at each platform stop.
        boolean stopped = snap != null && snap.atPlatform && speed < 0.5;
        if (!stopped) {
            if (speed > 3) {
                stoppedTicks = 0;
                berth = 0;
                pointTicks = 0;
            }
            return;
        }
        stoppedTicks++;
        if (stoppedTicks == SETTLE_TICKS && berth == 0) {
            berth = zebraBoardNear(client) ? CrewProtocol.ACT_BERTH_BOARD : CrewProtocol.ACT_BERTH_NONE;
            send(berth);
        }
        if (berth == CrewProtocol.ACT_BERTH_BOARD) {
            pointTicks = lookingAtZebraBoard(client) ? pointTicks + 1 : 0;
            if (pointTicks >= POINT_TICKS) {
                berth = CrewProtocol.ACT_POINTED;
                send(berth);
                client.player.swingHand(Hand.OFF_HAND); // the point
                client.getSoundManager().play(PositionedSoundInstance.master(SoundEvents.UI_BUTTON_CLICK.value(), 1.6f, 0.35f));
                Text text = Text.translatable("msg.station_announcer.crew.pointed");
                if (!CabHud.notice(text)) {
                    client.player.sendMessage(text, true);
                }
            }
        }
    }

    /** A zebra board within reach of the conductor's spot (blocks around the player). */
    private static boolean zebraBoardNear(MinecraftClient client) {
        BlockPos center = client.player.getBlockPos();
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int dy = -BERTH_HEIGHT; dy <= BERTH_HEIGHT; dy++) {
            for (int dx = -BERTH_RADIUS; dx <= BERTH_RADIUS; dx++) {
                for (int dz = -BERTH_RADIUS; dz <= BERTH_RADIUS; dz++) {
                    pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (client.world.getBlockState(pos).getBlock() instanceof ZebraBoardBlock) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The camera (leaned out or not) looks straight at a zebra board. */
    private static boolean lookingAtZebraBoard(MinecraftClient client) {
        Camera camera = client.gameRenderer.getCamera();
        Vec3d from = camera.getPos();
        Vec3d to = from.add(Vec3d.fromPolar(camera.getPitch(), camera.getYaw()).multiply(POINT_REACH));
        BlockHitResult hit = client.world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE, client.player));
        return hit.getType() == HitResult.Type.BLOCK
                && client.world.getBlockState(hit.getBlockPos()).getBlock() instanceof ZebraBoardBlock;
    }

    private static void send(byte action) {
        if (ClientPlayNetworking.canSend(CrewProtocol.CONDUCTOR_C2S)) {
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeByte(action);
            ClientPlayNetworking.send(CrewProtocol.CONDUCTOR_C2S, buf);
        }
    }
}

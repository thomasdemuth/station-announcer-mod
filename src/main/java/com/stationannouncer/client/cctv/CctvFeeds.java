package com.stationannouncer.client.cctv;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.cctv.CctvCameraBlockEntity;
import com.stationannouncer.client.cctv.mixin.CameraAccessor;
import com.stationannouncer.client.cctv.mixin.MinecraftClientAccessor;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.option.GraphicsMode;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.MarkerEntity;
import net.minecraft.util.Util;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Live CCTV pictures. Every camera a monitor (or the camera's own settings
 * screen) asked for in the last second gets its own small framebuffer, and
 * at the very start of a frame — before the player's world pass — at most
 * ONE of them is re-rendered: the main framebuffer is swapped for the
 * feed's, the camera entity becomes a client-only marker at the lens, and
 * {@code GameRenderer.renderWorld} draws the world from there (projection
 * and viewport kept on the feed's size by CctvGameRendererMixin and
 * CctvFramebufferMixin; the window size is never touched). Everything is put
 * back in a finally block.
 *
 * <p>Each feed refreshes at the rate its monitors ask for (2–4 Hz), so the
 * cost is a handful of extra world renders a second, spread one per frame.
 * With an Iris shader pack or Fabulous graphics the feeds are off (both
 * render through screen-sized buffers of their own); monitors then show
 * NO SIGNAL.</p>
 *
 */
@Environment(EnvType.CLIENT)
public final class CctvFeeds {
    public static final int WIDTH = 320;
    public static final int HEIGHT = 240;
    /** Upper bound on feed renders per second, however many monitors ask. */
    private static final int MAX_RENDERS_PER_SECOND = 16;
    private static final long WANT_MILLIS = 1000;
    private static final long FORGET_MILLIS = 6000;

    private static final class Feed {
        Framebuffer framebuffer;
        long wantedUntil;
        long lastRendered;
        int hz = 3;
        boolean hasImage;
    }

    /** Unsaved settings from an open camera screen: the preview (and the head) follow them. */
    public record View(float yaw, float tilt, float fov) {
    }

    private static final Map<BlockPos, Feed> FEEDS = new HashMap<>();
    private static final Map<BlockPos, View> OVERRIDES = new HashMap<>();
    private static final long[] RECENT = new long[MAX_RENDERS_PER_SECOND];
    private static int recentIndex;

    private static BlockPos renderingCamera;
    private static double renderingFov = 70;
    private static MarkerEntity marker;
    private static boolean failed;
    private static boolean busy;

    private CctvFeeds() {
    }

    private static Framebuffer active;

    /** The feed framebuffer being drawn right now, or null outside a feed pass. */
    @Nullable
    public static Framebuffer activeFramebuffer() {
        return active;
    }

    public static boolean isRendering() {
        return renderingCamera != null;
    }

    @Nullable
    public static BlockPos renderingCamera() {
        return renderingCamera;
    }

    public static double renderingFov() {
        return renderingFov;
    }

    /** Why there is no picture right now, or null when feeds can run. */
    @Nullable
    public static String unavailableReason() {
        if (failed) {
            return "FEED ERROR";
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.options.getGraphicsMode().getValue() == GraphicsMode.FABULOUS) {
            return "FABULOUS GFX";
        }
        if (IrisCheck.shaderPackInUse()) {
            return "SHADERS ON";
        }
        return null;
    }

    /** A monitor (or settings screen) shows this camera now; keep its picture fresh. */
    public static void want(BlockPos camera, int hz) {
        Feed feed = FEEDS.computeIfAbsent(camera.toImmutable(), p -> new Feed());
        long now = Util.getMeasuringTimeMs();
        if (feed.wantedUntil < now) {
            feed.hz = hz;
        } else {
            feed.hz = Math.max(feed.hz, hz);
        }
        feed.wantedUntil = now + WANT_MILLIS;
    }

    /** The feed's GL texture, or -1 before its first picture. */
    public static int texture(BlockPos camera) {
        Feed feed = FEEDS.get(camera);
        return feed != null && feed.hasImage && feed.framebuffer != null ? feed.framebuffer.getColorAttachment() : -1;
    }

    public static void setOverride(BlockPos camera, @Nullable View view) {
        if (view == null) {
            OVERRIDES.remove(camera);
        } else {
            OVERRIDES.put(camera.toImmutable(), view);
        }
    }

    /** The view a camera shows: an open settings screen's draft, else its saved settings. */
    public static View view(CctvCameraBlockEntity camera) {
        View override = OVERRIDES.get(camera.getPos());
        return override != null ? override : new View(camera.yaw(), camera.getTilt(), camera.getFov());
    }

    public static void clear() {
        for (Feed feed : FEEDS.values()) {
            if (feed.framebuffer != null) {
                feed.framebuffer.delete();
            }
        }
        FEEDS.clear();
        OVERRIDES.clear();
        marker = null;
        failed = false;
    }

    // ----------------------------------------------------------------- frame

    /** Called at the head of GameRenderer.render: renders at most one due feed. */
    public static void beforeFrame(float tickDelta) {
        if (busy || FEEDS.isEmpty()) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        ClientWorld world = client.world;
        if (world == null || client.player == null || client.skipGameRender) {
            return;
        }
        long now = Util.getMeasuringTimeMs();
        // Forget feeds nobody has looked at for a while (their GPU buffers too).
        Iterator<Map.Entry<BlockPos, Feed>> it = FEEDS.entrySet().iterator();
        while (it.hasNext()) {
            Feed feed = it.next().getValue();
            if (now - feed.wantedUntil > FORGET_MILLIS) {
                if (feed.framebuffer != null) {
                    feed.framebuffer.delete();
                }
                it.remove();
            }
        }
        if (unavailableReason() != null) {
            return;
        }
        if (now - RECENT[recentIndex] < 1000) {
            return; // render budget for this second is spent
        }
        BlockPos due = null;
        long mostLate = 0;
        for (Map.Entry<BlockPos, Feed> e : FEEDS.entrySet()) {
            Feed feed = e.getValue();
            if (feed.wantedUntil < now) {
                continue;
            }
            long late = now - feed.lastRendered - 1000L / Math.max(1, feed.hz);
            if (late >= 0 && (due == null || late > mostLate)) {
                due = e.getKey();
                mostLate = late;
            }
        }
        if (due == null) {
            return;
        }
        Feed feed = FEEDS.get(due);
        feed.lastRendered = now;
        if (world.getBlockEntity(due) instanceof CctvCameraBlockEntity camera) {
            RECENT[recentIndex] = now;
            recentIndex = (recentIndex + 1) % RECENT.length;
            render(client, world, feed, camera, tickDelta);
        } else {
            feed.hasImage = false; // camera gone or its chunk not loaded: NO SIGNAL
        }
    }

    private static void render(MinecraftClient client, ClientWorld world, Feed feed, CctvCameraBlockEntity camera,
                               float tickDelta) {
        GameRenderer gameRenderer = client.gameRenderer;
        Framebuffer main = client.getFramebuffer();
        Entity previousCamera = client.cameraEntity;
        Perspective previousPerspective = client.options.getPerspective();
        HitResult previousTarget = client.crosshairTarget;
        Entity previousTargeted = client.targetedEntity;

        View view = view(camera);
        if (marker == null || marker.getWorld() != world) {
            marker = new MarkerEntity(EntityType.MARKER, world);
        }
        Vec3d eye = eye(camera, view);
        // The camera adds its tick-lerped eye height (the player's) to the entity's y: take it back out.
        CameraAccessor cam = (CameraAccessor) gameRenderer.getCamera();
        double eyeOffset = MathHelper.lerp(tickDelta, cam.stationannouncer$getLastCameraY(), cam.stationannouncer$getCameraY());
        place(marker, eye.x, eye.y - eyeOffset, eye.z, view.yaw(), -view.tilt());

        busy = true;
        renderingCamera = camera.getPos();
        renderingFov = view.fov();
        try {
            if (feed.framebuffer == null) {
                feed.framebuffer = new SimpleFramebuffer(WIDTH, HEIGHT, true, MinecraftClient.IS_SYSTEM_MAC);
                feed.framebuffer.setTexFilter(GL11.GL_LINEAR);
            }
            active = feed.framebuffer;
            ((MinecraftClientAccessor) client).stationannouncer$setFramebuffer(feed.framebuffer);
            client.options.setPerspective(Perspective.FIRST_PERSON);
            client.cameraEntity = marker;
            gameRenderer.setRenderHand(false);
            gameRenderer.setBlockOutlineEnabled(false);
            feed.framebuffer.setClearColor(0, 0, 0, 1);
            feed.framebuffer.clear(MinecraftClient.IS_SYSTEM_MAC);
            feed.framebuffer.beginWrite(true);
            // MTR draws rails, trains and lifts from one client-only entity it parks at the
            // camera, and only moves it when the camera wanders far. For the feed it has to sit
            // at the CCTV camera, or everything MTR draws comes out offset.
            Entity mtr = mtrRenderingEntity(world);
            double[] mtrSaved = mtr == null ? null : saveAt(mtr, eye);
            try {
                gameRenderer.renderWorld(tickDelta, Util.getMeasuringTimeNano(), new MatrixStack());
            } finally {
                if (mtr != null) {
                    restore(mtr, mtrSaved);
                }
            }
            feed.hasImage = true;
        } catch (Throwable t) {
            failed = true;
            StationAnnouncer.LOGGER.error("CCTV feed render failed; live feeds are off until you rejoin", t);
        } finally {
            active = null;
            ((MinecraftClientAccessor) client).stationannouncer$setFramebuffer(main);
            client.options.setPerspective(previousPerspective);
            client.cameraEntity = previousCamera;
            client.crosshairTarget = previousTarget;
            client.targetedEntity = previousTargeted;
            gameRenderer.setRenderHand(true);
            gameRenderer.setBlockOutlineEnabled(true);
            main.beginWrite(true);
            renderingCamera = null;
            busy = false;
        }
    }

    /** MTR's rendering entity (added to ClientWorld.getEntities by MTR's own mixin), or null. */
    @Nullable
    private static Entity mtrRenderingEntity(ClientWorld world) {
        for (Entity e : world.getEntities()) {
            if (e instanceof org.mtr.mod.entity.EntityRendering) {
                return e;
            }
        }
        return null;
    }

    /** Moves {@code e} so its eye is at {@code eye} (all interpolation fields too); returns what to put back. */
    private static double[] saveAt(Entity e, Vec3d eye) {
        double[] saved = {e.getX(), e.getY(), e.getZ(), e.prevX, e.prevY, e.prevZ,
                e.lastRenderX, e.lastRenderY, e.lastRenderZ};
        place(e, eye.x, eye.y - e.getStandingEyeHeight(), eye.z, e.getYaw(), e.getPitch());
        return saved;
    }

    private static void restore(Entity e, double[] s) {
        e.setPos(s[0], s[1], s[2]);
        e.prevX = s[3];
        e.prevY = s[4];
        e.prevZ = s[5];
        e.lastRenderX = s[6];
        e.lastRenderY = s[7];
        e.lastRenderZ = s[8];
    }

    /** Just in front of the lens along the view, so the housing never shows in its own picture. */
    public static Vec3d eye(CctvCameraBlockEntity camera, View view) {
        Vec3d look = Vec3d.fromPolar(-view.tilt(), view.yaw());
        return camera.headCentre().add(look.multiply(5.2 / 16.0));
    }

    private static void place(Entity e, double x, double y, double z, float yaw, float pitch) {
        e.setPos(x, y, z);
        e.prevX = x;
        e.prevY = y;
        e.prevZ = z;
        e.lastRenderX = x;
        e.lastRenderY = y;
        e.lastRenderZ = z;
        e.setYaw(yaw);
        e.setPitch(pitch);
        e.prevYaw = yaw;
        e.prevPitch = pitch;
    }

    /** Iris is optional: ask its public API by reflection, once per second at most. */
    private static final class IrisCheck {
        private static long checkedAt;
        private static boolean inUse;
        private static java.lang.reflect.Method isInUse;
        private static Object api;
        private static boolean missing;

        static boolean shaderPackInUse() {
            if (missing) {
                return false;
            }
            long now = Util.getMeasuringTimeMs();
            if (now - checkedAt < 1000) {
                return inUse;
            }
            checkedAt = now;
            try {
                if (api == null) {
                    Class<?> cls = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                    api = cls.getMethod("getInstance").invoke(null);
                    isInUse = cls.getMethod("isShaderPackInUse");
                }
                inUse = (Boolean) isInUse.invoke(api);
            } catch (Throwable t) {
                missing = true;
                inUse = false;
            }
            return inUse;
        }
    }
}

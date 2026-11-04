package com.stationannouncer.mtraddon.crew;

import com.stationannouncer.mixin.VehicleExtraDataAccessor;
import com.stationannouncer.mixin.VehicleExtraDataCrewInvoker;
import com.stationannouncer.mtraddon.AddonServerConfig;
import org.mtr.core.data.Data;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.data.VehicleRidingEntity;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.UUID;

/**
 * Crew rules enforced on the vehicle's SIMULATOR thread, called from
 * {@link com.stationannouncer.mixin.VehicleCrewMixin}:
 *
 * <ul>
 *   <li><b>Who is aboard.</b> A claimed role only counts while that player is in the
 *       vehicle's riding list ({@link CrewState#driverAboard} / {@link CrewState#guardAboard}).
 *       Driver without guard = OPTO: no interlocks, the driver works everything.</li>
 *   <li><b>Guard works the doors</b> ({@code crew.guardOwnsDoors}): with a guard aboard,
 *       the driver's door toggle is removed from the riding update before MTR applies it.</li>
 *   <li><b>Guard waits for the driver</b> ({@code crew.guardWaitsForDriver}): the guard's
 *       door CLOSE is removed until the driver has buzzed at this stop.</li>
 *   <li><b>Driver waits for the guard</b> ({@code crew.driverWaitsForGuard}): at a stop where
 *       the doors were opened, power is held at neutral until the guard buzzes after closing
 *       the doors. A stopped manual train only departs when power &gt; 0 (MTR's
 *       {@code simulateStopped} then calls {@code startUp}), so clamping power before that
 *       check is the whole interlock — no startUp cancel, no door re-opening.</li>
 *   <li><b>Vigilance</b> ({@code crew.vigilance}): while a driven manual train moves, any
 *       driver control input or the acknowledge key resets the timer; a warning runs for the
 *       last {@code vigilanceWarningSeconds}, then the emergency brake (EB) is applied and held
 *       until the train has stopped and the driver acknowledges.</li>
 * </ul>
 *
 * <p><b>Conductor</b> (CONDUCTOR_PLAN.md): the guard's door key needs the window down
 * ({@code crew.doorsNeedWindow}); opening waits for the zebra-board point where a board is in
 * sight ({@code crew.zebraPointing}); closing goes REAR part first, then FRONT part
 * ({@code crew.twoPartDoors}, split at the guard's car — the rear close only marks the cars,
 * clients draw them shut, MTR's real close runs with the front part); the reopen key reopens
 * everything. <b>Solo conductor</b> ({@code crew.soloConductor}): a guard alone on an AUTOMATIC
 * train — MTR's own door opening waits for the guard ({@link #soloMayOpen}), and departure waits
 * for the guard's close + buzz ({@link #soloHoldsDeparture}), with a backstop.</p>
 *
 * <p>Zero work when no vehicle has a crew: one {@code isEmpty()} on a concurrent map.
 * Clientside vehicles (the integrated client shares this JVM) are ignored by the
 * {@code Simulator} check.</p>
 */
public final class CrewEngine {
    private static final int EMERGENCY_BRAKE = -Vehicle.MAX_POWER_LEVEL - 1;
    private static final long FEED_MILLIS = 500;

    private CrewEngine() {
    }

    private static CrewState stateFor(long vehicleId, Data data) {
        if (CrewService.VEHICLES.isEmpty() || !(data instanceof Simulator) || !CrewService.enabled()) {
            return null;
        }
        return CrewService.VEHICLES.get(vehicleId);
    }

    /** HEAD of {@code updateRidingEntities}: notes driver activity and removes door inputs the rules forbid. */
    public static void filterInputs(long vehicleId, VehicleExtraData extra, Data data,
                                    ObjectArrayList<VehicleRidingEntity> entities, boolean reversed) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null) {
            return;
        }
        AddonServerConfig.Crew config = AddonServerConfig.get().crew;
        long now = System.currentTimeMillis();
        for (int i = 0; i < entities.size(); i++) {
            VehicleRidingEntity entity = entities.get(i);
            boolean crew = entity.uuid.equals(state.driver) || entity.uuid.equals(state.guard);
            if (crew && entity.manualToggleDoors() && IncidentEngine.onCrewDoorKey(state)) {
                entities.set(i, withoutDoorToggle(entity)); // the press cut the faulty door out
                entity = entities.get(i);
            }
            if (entity.uuid.equals(state.driver)) {
                if (entity.manualAccelerate() || entity.manualBrake() || entity.manualToggleDoors() || entity.manualToggleAto()) {
                    state.lastDriverInput = now;
                }
                if (entity.manualToggleDoors() && config.guardOwnsDoors && state.guardAboard) {
                    entities.set(i, withoutDoorToggle(entity));
                    notice(state.driver, CrewProtocol.MSG_GUARD_HAS_DOORS);
                }
                if (entity.manualAccelerate()) {
                    if (needsStartup(state, extra, config)) {
                        notice(state.driver, CrewProtocol.MSG_STARTUP_NEEDED);
                    } else if (state.vigilanceState == CrewProtocol.VIGIL_TRIPPED) {
                        notice(state.driver, CrewProtocol.MSG_VIGIL_TRIPPED);
                    } else if (powerHeldForGuard(state, config)) {
                        notice(state.driver, CrewProtocol.MSG_WAIT_FOR_GUARD);
                    }
                }
            } else if (entity.uuid.equals(state.guard)) {
                updateGuardCar(state, extra, (int) entity.getRidingCar(), reversed);
                if (entity.manualToggleDoors() && !guardDoorPress(state, extra, config)) {
                    entities.set(i, withoutDoorToggle(entity));
                }
            }
        }
    }

    /** TAIL of {@code updateRidingEntities}: undo any power step the rules forbid. */
    public static void afterInputs(long vehicleId, VehicleExtraData extra, Data data) {
        CrewState state = stateFor(vehicleId, data);
        if (state != null) {
            clampPower(state, extra, AddonServerConfig.get().crew);
        }
    }

    /** HEAD of {@code simulateStopped}, every tick a vehicle stands still. */
    public static void tickStopped(long vehicleId, VehicleExtraData extra, double railProgress, double speed, Data data,
                                   boolean reversed) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null) {
            return;
        }
        AddonServerConfig.Crew config = AddonServerConfig.get().crew;
        long now = System.currentTimeMillis();
        updateAboard(state, extra, reversed);
        updateSolo(state, extra, config);
        if (state.moving) {
            state.moving = false;
            state.stopStart = now;
            state.doorsThisStop = false;
            state.doorFaultRolled = false;
            state.partsMask = 0;
            state.soloDoorsWanted = false;
            state.soloOpenOffered = false;
            state.soloDepartWanted = 0;
            state.soloTimeoutTold = false;
            state.reopenHandled = Math.max(state.reopenHandled, state.reopenRequest); // a press from the last stop is stale
        }
        int doors = extra.getDoorMultiplier();
        if (doors > 0 && state.lastDoorMultiplier <= 0) {
            state.partsMask = 0; // freshly opened: every door follows MTR again
        }
        long reopen = state.reopenRequest;
        if (reopen > state.reopenHandled) {
            state.reopenHandled = reopen;
            reopen(state, extra, config);
            doors = extra.getDoorMultiplier();
        }
        // The startup ritual's door test (before this driver has started up) is not a stop: no
        // incidents, and no "doors opened here" that would make the driver wait for a guard buzz.
        boolean doorTest = state.driverAboard && !state.startedUp;
        if (doors > 0 && !state.doorsThisStop && !doorTest) {
            state.doorsThisStop = true;
            IncidentEngine.onArrival(state, now); // doors opened at a stop: held / sick passenger
        }
        if (state.lastDoorMultiplier > 0 && doors < 0) {
            state.closeCommandAt = now;
            if (!doorTest) {
                IncidentEngine.onDoorClose(state, extra, now);
            }
        }
        state.lastDoorMultiplier = extra.getDoorMultiplier();
        IncidentEngine.tickStopped(state, extra, now);
        publishFeed(state, vehicleId, extra, railProgress, 0, data, now);

        if (state.vigilanceState == CrewProtocol.VIGIL_TRIPPED) {
            // Reset only by an acknowledgement given once the train is at a stand.
            if (state.lastVigilAck > Math.max(state.trippedAt, state.stopStart)) {
                state.vigilanceState = CrewProtocol.VIGIL_OK;
                notice(state.driver, CrewProtocol.MSG_VIGIL_RESET);
            }
        } else {
            state.vigilanceState = vigilanceSeconds(state, config) > 0 && state.driverAboard
                    ? CrewProtocol.VIGIL_OK : CrewProtocol.VIGIL_OFF;
        }
        clampPower(state, extra, config);
    }

    /** HEAD of {@code simulateInDepot}, every tick a vehicle waits in its siding: keeps "aboard" current there. */
    public static void tickInDepot(long vehicleId, VehicleExtraData extra, double railProgress, Data data) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null) {
            return;
        }
        updateAboard(state, extra, false);
        state.solo = false;
        publishFeed(state, vehicleId, extra, railProgress, 0, data, System.currentTimeMillis());
        state.moving = false;
        AddonServerConfig.Crew config = AddonServerConfig.get().crew;
        if (state.vigilanceState != CrewProtocol.VIGIL_TRIPPED) {
            state.vigilanceState = vigilanceSeconds(state, config) > 0 && state.driverAboard
                    ? CrewProtocol.VIGIL_OK : CrewProtocol.VIGIL_OFF;
        }
        // Before MTR's own "manual and power > 0 → leave the siding" check: no startup, no power.
        clampPower(state, extra, config);
    }

    /** HEAD of {@code simulateMoving}, every tick a vehicle moves. */
    public static void tickMoving(long vehicleId, VehicleExtraData extra, double railProgress, double speed, Data data,
                                  boolean reversed) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null) {
            return;
        }
        AddonServerConfig.Crew config = AddonServerConfig.get().crew;
        long now = System.currentTimeMillis();
        updateAboard(state, extra, reversed);
        updateSolo(state, extra, config);
        state.partsMask = 0;
        if (!state.moving) {
            state.moving = true;
            state.movingSince = now;
        }
        state.lastDoorMultiplier = extra.getDoorMultiplier();
        publishFeed(state, vehicleId, extra, railProgress, speed, data, now);
        IncidentEngine.tickMoving(state, now);
        if (IncidentEngine.forcesEmergencyBrake(state)) {
            clampPower(state, extra, config);
        }

        if (state.vigilanceState == CrewProtocol.VIGIL_TRIPPED) {
            clampPower(state, extra, config);
            return;
        }
        int seconds = vigilanceSeconds(state, config);
        if (seconds <= 0 || !state.driverAboard || !extra.getIsCurrentlyManual()) {
            state.vigilanceState = seconds > 0 && state.driverAboard ? CrewProtocol.VIGIL_OK : CrewProtocol.VIGIL_OFF;
            return;
        }
        long last = Math.max(state.movingSince, Math.max(state.lastDriverInput, state.lastVigilAck));
        long deadline = last + seconds * 1000L;
        long warning = Math.max(1, config.vigilanceWarningSeconds) * 1000L;
        if (now >= deadline) {
            state.vigilanceState = CrewProtocol.VIGIL_TRIPPED;
            state.trippedAt = now;
            clampPower(state, extra, config);
            notice(state.driver, CrewProtocol.MSG_VIGIL_TRIPPED);
        } else if (now >= deadline - warning) {
            state.vigilanceDeadline = deadline;
            state.vigilanceState = CrewProtocol.VIGIL_WARNING;
        } else {
            state.vigilanceState = CrewProtocol.VIGIL_OK;
        }
    }

    // ------------------------------------------------------------- internals

    /** Twice a second: the line ahead and the slot, for the crew's cab HUD (sent by CrewService). */
    private static void publishFeed(CrewState state, long vehicleId, VehicleExtraData extra, double railProgress,
                                    double speed, Data data, long wallNow) {
        if (wallNow - state.feedAt < FEED_MILLIS) {
            return;
        }
        state.feedAt = wallNow;
        state.feed = FeedBuilder.build(vehicleId, extra, railProgress, speed, data,
                SlotEngine.view(extra.getSidingId(), data.getCurrentMillis()));
    }

    private static void clampPower(CrewState state, VehicleExtraData extra, AddonServerConfig.Crew config) {
        int power = extra.getPowerLevel();
        if (state.vigilanceState == CrewProtocol.VIGIL_TRIPPED || IncidentEngine.forcesEmergencyBrake(state)) {
            if (power != EMERGENCY_BRAKE) {
                ((VehicleExtraDataCrewInvoker) (Object) extra).stationAnnouncer$crewSetPowerLevel(EMERGENCY_BRAKE);
            }
        } else if (power > 0 && (powerHeldForGuard(state, config) || needsStartup(state, extra, config)
                || IncidentEngine.holdsPower(state))) {
            ((VehicleExtraDataCrewInvoker) (Object) extra).stationAnnouncer$crewSetPowerLevel(0);
        }
    }

    /** A manual train whose current driver has not started it up yet may not take power. */
    private static boolean needsStartup(CrewState state, VehicleExtraData extra, AddonServerConfig.Crew config) {
        return config.startupRequired && state.driverAboard && !state.startedUp && extra.getIsManualAllowed();
    }

    private static boolean powerHeldForGuard(CrewState state, AddonServerConfig.Crew config) {
        return config.driverWaitsForGuard && state.driverAboard && state.guardAboard
                && !state.moving && state.doorsThisStop && !state.guardReady();
    }

    private static int vigilanceSeconds(CrewState state, AddonServerConfig.Crew config) {
        int seconds = switch (config.vigilance) {
            case "off" -> 0;
            case "required" -> state.driverVigilance > 0 ? state.driverVigilance : config.vigilanceDefaultSeconds;
            default -> state.driverVigilance;
        };
        return seconds <= 0 ? 0 : Math.max(CrewProtocol.MIN_VIGIL_SECONDS, Math.min(CrewProtocol.MAX_VIGIL_SECONDS, seconds));
    }

    private static void updateAboard(CrewState state, VehicleExtraData extra, boolean reversed) {
        UUID driver = state.driver;
        UUID guard = state.guard;
        boolean[] aboard = new boolean[2];
        int[] guardCar = {-1};
        extra.iterateRidingEntities(entity -> {
            if (entity.uuid.equals(driver)) {
                aboard[0] = true;
            } else if (entity.uuid.equals(guard)) {
                aboard[1] = true;
                guardCar[0] = (int) entity.getRidingCar();
            }
        });
        state.driverAboard = aboard[0];
        state.guardAboard = aboard[1];
        if (aboard[1]) {
            updateGuardCar(state, extra, guardCar[0], reversed);
        }
    }

    /** The guard's car and whether cars run behind it (in the direction of travel). */
    private static void updateGuardCar(CrewState state, VehicleExtraData extra, int car, boolean reversed) {
        int cars = extra.immutableVehicleCars.size();
        if (car < 0 || car >= cars) {
            return;
        }
        state.guardCar = car;
        // Not reversed: car 0 leads, so the rear is car+1 … ; reversed: the last car leads.
        state.hasRear = reversed ? car > 0 : car < cars - 1;
    }

    // ------------------------------------------------------------- conductor

    /**
     * Solo conductor = a guard aboard an AUTOMATIC train with no driver, or a manual train running a
     * run in CONDUCTOR MODE (the computer drives it — {@link SlotEngine#computerDrives}; that one is
     * the guard's own choice, so it does not depend on {@code crew.soloConductor}). Told once when it starts.
     */
    private static void updateSolo(CrewState state, VehicleExtraData extra, AddonServerConfig.Crew config) {
        boolean guardAlone = state.guardAboard && !state.driverAboard;
        boolean solo = guardAlone && ((config.soloConductor && !extra.getIsManualAllowed())
                || SlotEngine.computerDrives(state.vehicleId));
        if (solo && !state.solo) {
            notice(state.guard, CrewProtocol.MSG_SOLO_START);
        }
        state.solo = solo;
    }

    /**
     * The guard pressed MTR's door key at a stand. True = let MTR apply the toggle (manual trains);
     * false = it was handled here or refused. Simulator thread (riding update).
     */
    private static boolean guardDoorPress(CrewState state, VehicleExtraData extra, AddonServerConfig.Crew config) {
        if (state.moving) {
            return true; // MTR ignores door presses on the move anyway
        }
        boolean open = extra.getDoorMultiplier() > 0;
        if (config.doorsNeedWindow && !state.windowDown) {
            notice(state.guard, CrewProtocol.MSG_WINDOW_FIRST);
            return false;
        }
        if (!open) {
            if (config.zebraPointing && state.pointNeeded()) {
                notice(state.guard, CrewProtocol.MSG_POINT_FIRST);
                return false;
            }
            state.partsMask = 0;
            if (state.solo) {
                // MTR never applies a guard's toggle on an automatic train: open them ourselves.
                state.soloDoorsWanted = true;
                ((VehicleExtraDataAccessor) (Object) extra).stationAnnouncer$openDoors();
                return false;
            }
            return true;
        }
        if (config.guardWaitsForDriver && state.driverAboard && !state.driverReady()) {
            notice(state.guard, CrewProtocol.MSG_WAIT_FOR_DRIVER);
            return false;
        }
        if (config.twoPartDoors && state.hasRear && (state.partsMask & CrewProtocol.PART_REAR) == 0) {
            state.partsMask |= CrewProtocol.PART_REAR; // rear part drawn shut; MTR's doors stay open
            notice(state.guard, CrewProtocol.MSG_REAR_CLOSED);
            return false;
        }
        state.partsMask = CrewProtocol.PART_REAR | CrewProtocol.PART_FRONT;
        if (state.solo) {
            state.soloDoorsWanted = false;
            ((VehicleExtraDataAccessor) (Object) extra).stationAnnouncer$closeDoors();
            return false;
        }
        return true; // MTR's own close: the whole train
    }

    /** The guard's reopen key: every door open again at this stop (and the part marks cleared). */
    private static void reopen(CrewState state, VehicleExtraData extra, AddonServerConfig.Crew config) {
        if (state.moving || !state.doorsThisStop) {
            return;
        }
        if (config.doorsNeedWindow && !state.windowDown) {
            notice(state.guard, CrewProtocol.MSG_WINDOW_FIRST);
            return;
        }
        state.partsMask = 0;
        if (state.solo) {
            state.soloDoorsWanted = true;
        }
        if (extra.getDoorMultiplier() <= 0) {
            ((VehicleExtraDataAccessor) (Object) extra).stationAnnouncer$openDoors();
        }
        notice(state.guard, CrewProtocol.MSG_REOPENED);
    }

    /**
     * Solo conductor, from the redirect of MTR's automatic {@code openDoors()} in
     * {@code simulateStopped}: false = not yet (the guard opens the doors). Also records that this
     * stop is a door stop, so departure then waits for the guard. Simulator thread.
     */
    public static boolean soloMayOpen(long vehicleId, Data data) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null || !state.solo) {
            return true;
        }
        state.soloOpenOffered = true;
        return state.soloDoorsWanted;
    }

    /**
     * Solo conductor, from the HEAD of {@code startUp}: true = cancel this departure attempt (the
     * guard has not closed up and buzzed yet). Backstop: {@code crew.soloMaxWaitSeconds} after the
     * first attempt the train goes anyway (MTR's startUp then closes every door). Simulator thread.
     */
    public static boolean soloHoldsDeparture(long vehicleId, Data data) {
        CrewState state = stateFor(vehicleId, data);
        if (state == null || !state.solo || !state.soloOpenOffered || state.moving) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (state.soloDepartWanted == 0) {
            state.soloDepartWanted = now;
        }
        if (state.doorsThisStop && state.guardReady()) {
            return false;
        }
        int wait = Math.max(10, AddonServerConfig.get().crew.soloMaxWaitSeconds);
        if (now - state.soloDepartWanted > wait * 1000L) {
            if (!state.soloTimeoutTold) {
                state.soloTimeoutTold = true;
                notice(state.guard, CrewProtocol.MSG_SOLO_TIMEOUT);
            }
            return false;
        }
        return true;
    }

    /** The same riding update minus its door toggle (every other field copied as sent). */
    private static VehicleRidingEntity withoutDoorToggle(VehicleRidingEntity entity) {
        return new VehicleRidingEntity(entity.uuid, entity.getRidingCar(), entity.getX(), entity.getY(), entity.getZ(),
                entity.getIsOnGangway(), entity.isDriver(), entity.manualAccelerate(), entity.manualBrake(),
                false, entity.manualToggleAto(), entity.getDoorOverride());
    }

    private static void notice(UUID player, byte code) {
        if (player != null) {
            CrewService.NOTICES.add(new CrewService.Notice(player, code));
        }
    }
}

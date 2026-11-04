package com.stationannouncer.mixin;

import com.stationannouncer.mtr.PaTrains;
import com.stationannouncer.mtraddon.DoorObstructionEngine;
import com.stationannouncer.mtraddon.GapFillerEngine;
import com.stationannouncer.mtraddon.HoldRuleEngine;
import com.stationannouncer.mtraddon.analytics.AnalyticsRecorder;
import org.mtr.core.data.Data;
import org.mtr.core.data.Position;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.data.VehiclePosition;
import org.mtr.core.data.VehicleRidingEntity;
import org.mtr.core.generated.data.VehicleSchema;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>What:</b> HEAD-cancels {@link Vehicle#startUp(long, long)} — the single choke
 * point through which every automatic (and manual) train begins moving — when
 * {@link HoldRuleEngine} says the vehicle must be held at its platform because a
 * connecting train is approaching a watched platform (Feature 1, platform hold
 * rules) — or when {@link DoorObstructionEngine} rolled that something got stuck
 * in the doors (random door obstructions; the same engine is also bracketed
 * around {@code updateRidingEntities} for manual driving, see below).
 *
 * <p><b>Why a mixin:</b> TSC has no departure event or hold API; {@code startUp}
 * is called from deep inside {@code simulateStopped} with no extension point.
 * Every hold-cancel also re-asserts {@code openDoors()} (via
 * {@link VehicleExtraDataAccessor}) — cancelling before {@code closeDoors()} is
 * not sufficient on its own, because the doors already closed on the first
 * un-held startUp attempt if the hold engaged mid-close. The vehicle re-tries
 * {@code startUp} every simulation tick, so releasing the hold simply means
 * letting the next attempt through, which closes the doors and waits out the
 * door animation before moving.</p>
 *
 * <p><b>Thread:</b> the SIMULATOR thread for the vehicle's dimension (or the
 * server thread when {@code useThreadedSimulation} is off). The engine therefore
 * touches only volatile immutable snapshots, the simulator's own data, and
 * concurrent runtime maps — never the Minecraft world.</p>
 *
 * <p><b>Toggle:</b> {@code holdRules.enabled} in
 * {@code config/station-announcer-addon.json}; when off (or when no rules exist)
 * the injected code bails out in O(1) with zero allocation.</p>
 *
 * <p><b>Also hosts the timetable-analytics event sources</b> (toggle:
 * {@code analytics.enabled}): the platform is captured at the HEAD of {@code startUp},
 * the DEPARTURE event is emitted at its TAIL (only reached when the call was not
 * cancelled and only counted when it actually committed), and the ARRIVAL event is
 * emitted from the single "vehicle came to rest" branch inside {@code simulateMoving}.
 * See {@link com.stationannouncer.mtraddon.analytics.AnalyticsRecorder} — every one of
 * those paths bails out on one volatile read when analytics is disabled.</p>
 *
 * <p>Target verified with javap against MTR FABRIC-4.0.1+1.20.4:
 * {@code public void startUp(long, long)}; {@code vehicleExtraData} is a public
 * final field on {@code Vehicle}; {@code railProgress} and {@code data} are
 * protected fields inherited from {@code VehicleSchema} /
 * {@code NameColorDataBaseSchema} (hence the mixin extends {@code VehicleSchema});
 * {@code getId()} is public final on {@code NameColorDataBase}.</p>
 */
@Mixin(value = Vehicle.class, remap = false)
public abstract class VehicleMixin extends VehicleSchema {
    @Shadow
    @Final
    public VehicleExtraData vehicleExtraData;

    protected VehicleMixin(TransportMode transportMode, Data data) {
        super(transportMode, data);
    }

    @Inject(method = "startUp(JJ)V", at = @At("HEAD"), cancellable = true)
    private void stationAnnouncer$holdAtPlatform(long newDepartureIndex, long newSidingDepartureTime, CallbackInfo ci) {
        // Analytics (toggle: analytics.enabled) — remember WHICH platform this attempt is
        // leaving before startUp nudges railProgress past the boundary on commit. Done
        // inside this existing callback rather than as a second HEAD @Inject because the
        // order of two HEAD callbacks is undefined and a cancel from the other one would
        // then non-deterministically skip this. O(1) bail-out when analytics is off.
        AnalyticsRecorder.beforeStartUp(getId(), vehicleExtraData, railProgress, elapsedDwellTime, data);

        if (HoldRuleEngine.shouldHold(getId(), vehicleExtraData, railProgress, data)) {
            // Gap fillers (toggle: a platform has filler blocks): never reopen onto a
            // gap — if the fillers already started back, they re-extend first and a
            // later held tick reopens. True for every stop without fillers.
            if (!GapFillerEngine.holdMayReopen(getId(), data)) {
                ci.cancel();
                return;
            }
            // Actively re-assert open doors for the held train. Cancelling alone is
            // not enough: stock flow already ran closeDoors() on the FIRST startUp
            // attempt (at doorCloseTime, ~4 s before real departure), so a hold that
            // engages after that point would otherwise sit with doors shut. This is
            // exactly what simulateStopped does during dwell — same thread, the
            // vehicle mutating its own VehicleExtraData — and it only happens on a
            // genuine platform-hold cancel (shouldHold's stopped-at-platform guard).
            // Bonus: reopening resets the door cooldown, so on release startUp
            // closes doors and waits the full door animation before moving. The
            // doorTarget flip reaches clients through the existing update flow
            // (writeVehiclePositions -> checkForUpdate -> client.update).
            ((VehicleExtraDataAccessor) (Object) vehicleExtraData).stationAnnouncer$openDoors();
            ci.cancel();
            return;
        }
        // Solo conductor (crew.soloConductor): a guard alone on an automatic train closes up
        // and buzzes before it may leave (CrewEngine; backstop crew.soloMaxWaitSeconds).
        if (com.stationannouncer.mtraddon.crew.CrewEngine.soloHoldsDeparture(getId(), data)) {
            ci.cancel();
            return;
        }
        // Gap fillers: the train may not move until its stop's fillers are home.
        // PROCEED returns before the obstruction roll — at a filler stop that roll
        // already happened at the door close, while the plates were still out.
        GapFillerEngine.Gate gate = GapFillerEngine.departureGate(getId(), vehicleExtraData, data);
        if (gate == GapFillerEngine.Gate.CANCEL) {
            ci.cancel();
            return;
        }
        if (gate == GapFillerEngine.Gate.PROCEED) {
            return;
        }
        // Random door obstructions (toggle: doorObstruction.enabled). Checked only
        // when no hold is active, so the once-per-stop roll lands on the first
        // attempt that would genuinely have departed; the engine cancels + reopens
        // exactly like a mini-hold. Same thread and safety story as above.
        if (DoorObstructionEngine.shouldObstructDeparture(getId(), vehicleExtraData, railProgress, data)) {
            ci.cancel();
        }
    }

    /**
     * <b>Analytics — DEPARTURE event.</b> The TAIL of {@code startUp} is only reached
     * when nothing cancelled the call (a hold-rule or door-obstruction cancel returns
     * from the HEAD callback), and {@code startUp} leaves {@code speed} at zero on the
     * attempts where the doors are still closing — so "reached here with speed != 0"
     * is exactly "this train really pulled out of the platform". Verified against the
     * 4.0.1 bytecode: {@code startUp(JJ)V} has a single RETURN, so TAIL is unambiguous
     * and {@code defaultRequire: 1} is satisfiable.
     *
     * <p><b>Thread:</b> the vehicle's SIMULATOR thread. <b>Toggle:</b>
     * {@code analytics.enabled} — the recorder returns on one volatile read when off.</p>
     */
    @Inject(method = "startUp(JJ)V", at = @At("TAIL"))
    private void stationAnnouncer$recordDeparture(long newDepartureIndex, long newSidingDepartureTime,
                                                  CallbackInfo ci) {
        AnalyticsRecorder.afterStartUp(getId(), speed, data,
                ((VehicleDeviationAccessor) (Object) this).stationAnnouncer$getDeviation());
        // PA "after departure" announcements (one volatile read when nothing listens).
        PaTrains.afterStartUp(getId(), speed, data);
    }

    /**
     * <b>Analytics — ARRIVAL event.</b> Injected at the one place inside
     * {@code simulateMoving} where a vehicle comes to rest: MTR clamps
     * {@code railProgress} to the stopping point, zeroes {@code speed} and calls the
     * private {@code updateDeviation()} (javap -c: exactly ONE such invoke inside
     * {@code simulateMoving}, at offset 726, so the injection point is unique). Landing
     * AFTER that call means the deviation we log is the freshly recomputed one.
     *
     * <p><b>Why here:</b> this branch runs only on the tick a train actually stops, so
     * unlike a TAIL/HEAD hook on the per-tick methods it costs nothing while trains are
     * moving. The recorder then filters out mid-route signal stops and the run back into
     * the siding with the shared stopped-at-a-platform test.</p>
     *
     * <p><b>Thread:</b> the vehicle's SIMULATOR thread (the same call also runs for
     * client-side vehicles; the recorder rejects those with its {@code Simulator} check).
     * <b>Toggle:</b> {@code analytics.enabled}.</p>
     */
    @Inject(method = "simulateMoving(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V",
            at = @At(value = "INVOKE", target = "Lorg/mtr/core/data/Vehicle;updateDeviation()V",
                    shift = At.Shift.AFTER))
    private void stationAnnouncer$recordArrival(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        AnalyticsRecorder.onVehicleStopped(getId(), vehicleExtraData, railProgress, data,
                ((VehicleDeviationAccessor) (Object) this).stationAnnouncer$getDeviation());
    }

    /**
     * <b>PA on-board announcements — "before arrival".</b> {@code simulateMoving} runs
     * every tick a vehicle moves (javap 4.0.1: {@code private void
     * simulateMoving(JLObjectArrayList;I)V}); HEAD reads the speed and progress before
     * this tick's move. Returns on one volatile read when no route has on-board
     * announcements, and at most once a second per vehicle otherwise.
     *
     * <p><b>Thread:</b> the vehicle's SIMULATOR thread (clientside vehicles are ignored).</p>
     */
    @Inject(method = "simulateMoving(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V",
            at = @At("HEAD"))
    private void stationAnnouncer$paApproach(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        PaTrains.tickMoving(getId(), vehicleExtraData, railProgress, speed, data);
    }

    /**
     * <b>Gap fillers — the per-tick sequencer.</b> {@code simulateStopped} runs
     * every tick a vehicle stands still (javap 4.0.1: {@code private void
     * simulateStopped(JLObjectArrayList;I)V}); HEAD lands before its own door and
     * departure logic, so the phase the redirect and the startUp gate read below
     * is this tick's. The engine returns on one volatile read when no platform
     * has fillers, and ignores clientside vehicles.
     *
     * <p><b>Thread:</b> the vehicle's SIMULATOR thread.</p>
     */
    @Inject(method = "simulateStopped(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V",
            at = @At("HEAD"))
    private void stationAnnouncer$gapFillerTick(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        GapFillerEngine.tickStopped(getId(), vehicleExtraData, railProgress, data);
        // PA train announcements: doors open / doors closing (after the filler engine,
        // whose planned close it reads). One volatile read when no PA source listens.
        PaTrains.tickStopped(getId(), vehicleExtraData, railProgress, elapsedDwellTime, data);
        if (GapFillerEngine.blocksDeparture(getId())) {
            // simulate() already ran this tick's decrement (javap: doorCooldown =
            // doorsOpen ? 4200 : max(0, doorCooldown - elapsed)), so 1 ms here holds
            // for exactly this tick and runs out on the first tick after retraction.
            doorCooldown = Math.max(doorCooldown, 1);
        }
    }

    /**
     * MTR's private door cooldown (javap 4.0.1: {@code private long doorCooldown}
     * on {@code Vehicle}): 4.2 s after the doors close before the train may move.
     * Gap fillers keep it from reaching zero until they are home — see
     * {@link GapFillerEngine#blocksDeparture}.
     */
    @Shadow
    private long doorCooldown;

    /**
     * <b>Gap fillers — delayed door opening.</b> MTR opens a stopped train's
     * doors from 1 s after it comes to rest through ONE {@code openDoors()} call
     * inside {@code simulateStopped} (javap 4.0.1, offset 527; the other
     * openDoors call is in {@code simulateMoving}, untouched). At a platform with
     * gap fillers the call only goes through once they are fully extended.
     * {@code openDoors} is protected, hence the invoker.
     */
    @Redirect(method = "simulateStopped(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V",
            at = @At(value = "INVOKE", target = "Lorg/mtr/core/data/VehicleExtraData;openDoors()V"))
    private void stationAnnouncer$openDoorsBehindGapFillers(VehicleExtraData extra) {
        // Solo conductor: MTR's automatic opening waits for the guard (also marks a door stop).
        boolean crewAllows = com.stationannouncer.mtraddon.crew.CrewEngine.soloMayOpen(getId(), data);
        if (crewAllows && GapFillerEngine.mayOpenDoors(getId())) {
            ((VehicleExtraDataAccessor) (Object) extra).stationAnnouncer$openDoors();
        }
    }

    /**
     * Door multiplier observed at the HEAD of {@code updateRidingEntities}, so the
     * TAIL can tell whether THIS call closed the doors (the driver's manual
     * door-close lands inside that method). Instance state is safe: each vehicle
     * is simulated by exactly one simulator thread.
     */
    @Unique
    private int stationAnnouncer$doorMultiplierBefore;

    /**
     * Manual-driving door obstructions (toggle: doorObstruction.enabled). The
     * driver's {@code manualToggleDoors} close is applied inside package-private
     * {@code updateRidingEntities(ObjectArrayList)V} (javap-verified against
     * 4.0.1) with no extension point, so we bracket it: HEAD records the door
     * state, TAIL hands the before/after pair to the engine, which — when a roll
     * says something got stuck — bounces the doors straight back open. Runs on
     * the SIMULATOR thread inside the vehicle's own simulate call; O(1) bail-out
     * in the engine when the feature is off.
     */
    @Inject(method = "updateRidingEntities(Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;)V",
            at = @At("HEAD"))
    private void stationAnnouncer$captureDoorState(ObjectArrayList<VehicleRidingEntity> vehicleRidingEntities,
                                                   CallbackInfo ci) {
        stationAnnouncer$doorMultiplierBefore = vehicleExtraData.getDoorMultiplier();
    }

    @Inject(method = "updateRidingEntities(Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;)V",
            at = @At("TAIL"))
    private void stationAnnouncer$bounceObstructedDoors(ObjectArrayList<VehicleRidingEntity> vehicleRidingEntities,
                                                        CallbackInfo ci) {
        DoorObstructionEngine.afterRidingUpdate(getId(), vehicleExtraData, railProgress, speed, data,
                stationAnnouncer$doorMultiplierBefore);
    }
}

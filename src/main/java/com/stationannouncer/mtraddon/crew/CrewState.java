package com.stationannouncer.mtraddon.crew;

import java.util.UUID;

/**
 * One vehicle's crew, shared between the server thread ({@link CrewService}: roles,
 * buzzes, acknowledgements) and the vehicle's simulator thread ({@link CrewEngine}:
 * who is really aboard, stop/door tracking, vigilance). Every field is volatile and
 * written by ONE side only, as marked. Times are wall-clock millis.
 */
final class CrewState {
    final long vehicleId;

    // ---- written on the server thread
    volatile UUID driver;
    volatile UUID guard;
    volatile long driverSeen;
    volatile long guardSeen;
    /** The driver's vigilance preference in seconds, 0 = off. */
    volatile int driverVigilance;
    /** Car 0's vehicle id as reported by a crew client; picks the horn. */
    volatile String trainType = "";
    volatile long lastDriverBuzz;
    volatile long lastGuardBuzz;
    volatile long lastVigilAck;
    /** The current driver has started the train up (reset whenever the driver changes). */
    volatile boolean startedUp;
    /** Conductor's window is down (reported by the guard's client; CONDUCTOR_PLAN.md §3.2). */
    volatile boolean windowDown;
    /** Wall-clock time of the guard's last reopen press (handled once by the simulator). */
    volatile long reopenRequest;
    /** Zebra-board berth report for this stop (CrewProtocol.ACT_BERTH_* / ACT_POINTED) and when it came. */
    volatile byte berth;
    volatile long berthAt;

    // ---- written on the simulator thread
    volatile boolean driverAboard;
    volatile boolean guardAboard;
    volatile boolean moving;
    /** The doors were opened at the current stop (the interlocks only apply then). */
    volatile boolean doorsThisStop;
    volatile long stopStart = System.currentTimeMillis();
    volatile long movingSince;
    /** When the doors were last commanded shut (open → closed target). */
    volatile long closeCommandAt;
    volatile int lastDoorMultiplier;
    /** Last accelerate / brake / doors / ATO input from the driver: any control input counts as vigilance. */
    volatile long lastDriverInput;
    volatile byte vigilanceState = CrewProtocol.VIGIL_OFF;
    volatile long vigilanceDeadline;
    volatile long trippedAt;
    /** The latest look-ahead + slot summary, and when it was built (wall clock). */
    volatile CabFeed feed;
    volatile long feedAt;
    /** Current incident ({@link IncidentEngine}), when it started and ends (0 = open-ended). */
    volatile byte incident;
    volatile long incidentStarted;
    volatile long incidentUntil;
    volatile int doorFaultPresses;
    volatile boolean doorFaultRolled;
    volatile long lastAlarmRoll;

    // ---- conductor, written on the simulator thread
    /** The guard's riding car (from MTR's riding list), −1 = unknown. */
    volatile int guardCar = -1;
    /** Cars exist behind the guard's car in the direction of travel (two-part doors apply). */
    volatile boolean hasRear;
    /** Closed door parts at this stop ({@link CrewProtocol#PART_REAR} | {@link CrewProtocol#PART_FRONT}). */
    volatile int partsMask;
    volatile long reopenHandled;
    /** Solo conductor: an automatic train with a guard and no driver; the guard works the doors. */
    volatile boolean solo;
    /** Solo conductor: the guard opened the doors at this stop and has not closed them all yet. */
    volatile boolean soloDoorsWanted;
    /** Solo conductor: MTR asked to depart (first held startUp) at this wall time, 0 = not yet. */
    /** Solo conductor: MTR wanted to open the doors at this stop (a door stop: departure waits for the guard). */
    volatile boolean soloOpenOffered;
    volatile long soloDepartWanted;
    volatile boolean soloTimeoutTold;

    CrewState(long vehicleId) {
        this.vehicleId = vehicleId;
    }

    /** The guard buzzed after closing the doors at this stop. */
    boolean guardReady() {
        return !moving && doorsThisStop && lastDoorMultiplier < 0 && lastGuardBuzz > closeCommandAt;
    }

    /** The driver buzzed since the train came to a stand. */
    boolean driverReady() {
        return !moving && lastDriverBuzz > stopStart;
    }

    /** A zebra board is in sight at this stop and has not been pointed at. */
    boolean pointNeeded() {
        return !moving && berth == CrewProtocol.ACT_BERTH_BOARD && berthAt >= stopStart;
    }

    /** The conductor pointed at the zebra board at this stop. */
    boolean pointed() {
        return !moving && berth == CrewProtocol.ACT_POINTED && berthAt >= stopStart;
    }

    long lastBuzzFrom(UUID uuid) {
        return uuid.equals(driver) ? lastDriverBuzz : uuid.equals(guard) ? lastGuardBuzz : 0;
    }
}

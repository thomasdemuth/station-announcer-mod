package com.stationannouncer.client.mtr.points;

import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

/**
 * One set of points as the client knows it. Has the members the ported
 * {@link RenderPoints} expects from the MTR pull request's core-side class
 * of the same name; filled by {@link PointsState} from our server's
 * {@code points_state} packet.
 */
public final class Points {
    /** Direction from the toe into the exits. */
    public static final class Angle {
        public final double cos;
        public final double sin;

        Angle(double cos, double sin) {
            this.cos = cos;
            this.sin = sin;
        }
    }

    public final Position position;
    public final Angle angle;
    public final ObjectArrayList<Rail> exits;
    final ObjectArrayList<Position> ends;
    int current;
    int target;
    /** Wall clock time the running throw finishes, and how long a throw takes. */
    long doneAt;
    int throwMillis;
    /** Saved settings ({@code -1} = default) and whether a point machine block controls this switch. */
    int setThrow = -1;
    int setPriority = -1;
    /** The branch chosen as straight for signals, -1 = automatic. */
    int setNormal = -1;
    boolean block;

    Points(Position position, Angle angle, ObjectArrayList<Rail> exits, ObjectArrayList<Position> ends) {
        this.position = position;
        this.angle = angle;
        this.exits = exits;
        this.ends = ends;
    }

    public Position getExitEnd(int exit) {
        return ends.get(exit);
    }

    public int getCurrentExit() {
        return current;
    }

    public int getTargetExit() {
        return target;
    }

    /** 0 = still at the current exit, 1 = at the target. */
    public double getThrowProgress(long millis) {
        if (current == target || throwMillis <= 0) {
            return 1;
        }
        return Math.max(0, Math.min(1, 1 - (doneAt - millis) / (double) throwMillis));
    }
}

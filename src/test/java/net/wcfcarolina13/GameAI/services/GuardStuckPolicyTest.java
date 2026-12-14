package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuardStuckPolicyTest {

    /** Replays the tracker over samples (x, y, z, settled) and returns the stuck count at the end. */
    private static int stuckCount(double[][] samples) {
        boolean hasLast = false;
        double lx = 0, ly = 0, lz = 0;
        int count = 0;
        for (double[] s : samples) {
            boolean settled = s[3] != 0;
            double y = GuardStuckPolicy.comparedY(settled, s[1], hasLast, ly);
            if (hasLast && !GuardStuckPolicy.moved(lx, ly, lz, s[0], y, s[2])) {
                count++;
            } else {
                count = 0;
            }
            lx = s[0];
            ly = y;
            lz = s[2];
            hasLast = true;
        }
        return count;
    }

    @Test
    void hoppingInPlaceAtTheBottomOfAShaftCountsAsStuck() {
        // The 1.1.310 sandbox trace: feet 117.00 on the ground, 118.17 and 118.02 mid-jump, repeat.
        double[][] hops = new double[12][];
        for (int i = 0; i < hops.length; i++) {
            int phase = i % 3;
            hops[i] = phase == 0 ? new double[]{7003.3, 117.0, 2400.5, 1}
                    : new double[]{7003.3, phase == 1 ? 118.17 : 118.02, 2400.5, 0};
        }
        assertEquals(11, stuckCount(hops));
    }

    @Test
    void walkingAndClimbingStillCountAsProgress() {
        assertEquals(0, stuckCount(new double[][]{{0, 120, 0, 1}, {0.9, 120, 0, 1}}));
        // a real climb: settled one block higher
        assertEquals(0, stuckCount(new double[][]{{0, 117, 0, 1}, {0, 118.2, 0, 0}, {0, 118, 0, 1}}));
        // horizontal travel mid-jump counts
        assertEquals(0, stuckCount(new double[][]{{0, 120, 0, 1}, {0.8, 121, 0, 0}}));
    }

    @Test
    void theFirstSampleUsesItsOwnHeight() {
        assertEquals(118.5, GuardStuckPolicy.comparedY(false, 118.5, false, 0.0));
        assertEquals(117.0, GuardStuckPolicy.comparedY(false, 118.5, true, 117.0));
        assertEquals(118.5, GuardStuckPolicy.comparedY(true, 118.5, true, 117.0));
    }

    @Test
    void stuckIsJudgedOnlyOnASettledSample() {
        assertTrue(GuardStuckPolicy.judgeStuckNow(true, true));
        assertFalse(GuardStuckPolicy.judgeStuckNow(true, false));
        assertFalse(GuardStuckPolicy.judgeStuckNow(false, true));
    }

    @Test
    void aBotOnAPitLipIsJudgedFromTheBlockHoldingItUp() {
        // feet column 7202 (the pit), held up by 7201
        assertTrue(GuardStuckPolicy.judgeFromSupport(true, 7202, 2399, 7201, 2399));
        assertFalse(GuardStuckPolicy.judgeFromSupport(true, 7201, 2399, 7201, 2399));
        assertFalse(GuardStuckPolicy.judgeFromSupport(false, 7202, 2399, 7201, 2399));
    }
}

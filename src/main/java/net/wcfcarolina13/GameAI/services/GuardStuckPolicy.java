package net.wcfcarolina13.GameAI.services;

/**
 * Guard and patrol stuck detection (1.1.311, pit fall lane). The tracker compares samples a few
 * ticks apart. A bot that jumps in place at the bottom of a 3-deep shaft rises about 1.2 blocks
 * on every hop, so a plain 3D distance saw "movement" on every sample, the stuck count never
 * filled, and the surface escape never started: the guard hopped in the pit for good.
 * Airborne samples therefore keep the last settled height; only feet on the ground (or in water,
 * where a bot floats without touching ground) move the compared Y.
 */
public final class GuardStuckPolicy {

    /** 0.5 blocks, squared. */
    public static final double MOVE_THRESHOLD_SQ = 0.25D;

    private GuardStuckPolicy() {}

    /** The Y to compare: the sample's own Y when settled (or with no history), else the last settled Y. */
    public static double comparedY(boolean settled, double y, boolean hasLast, double lastComparedY) {
        return settled || !hasLast ? y : lastComparedY;
    }

    /** True when the bot moved far enough between two compared samples to count as progress. */
    public static boolean moved(double lastX, double lastY, double lastZ, double x, double y, double z) {
        double dx = x - lastX;
        double dy = y - lastY;
        double dz = z - lastZ;
        return dx * dx + dy * dy + dz * dz >= MOVE_THRESHOLD_SQ;
    }

    /**
     * The surface test that decides between "escape" and "reset and retry" reads the feet block,
     * which is a block higher mid-jump; it is only trusted on a settled sample.
     */
    public static boolean judgeStuckNow(boolean stuck, boolean settled) {
        return stuck && settled;
    }

    /**
     * Judge the surface from the supporting block's column when the bot is on the ground and that
     * block is in another column than its feet: the bot stands on a pit's lip with its centre
     * over the hole.
     */
    public static boolean judgeFromSupport(boolean onGround, int feetX, int feetZ, int supportX, int supportZ) {
        return onGround && (feetX != supportX || feetZ != supportZ);
    }
}

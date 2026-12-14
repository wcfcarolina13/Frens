package net.wcfcarolina13.GameAI.services;

/**
 * Pure decisions for the iron-golem flee (tamed-animal defense spec, "Iron Golem Special Rules";
 * T7). An iron golem is never fought: one whose target is this bot within the scan box makes the
 * bot run, any other golem is ignored. The golem never enters the hostile list
 * ({@code EntityUtil.isHostile} stays as it is), so the flee runs from its own check in
 * {@code BotEventHandler.updateBehavior}.
 */
public final class GolemFleePolicy {

    /** Half-extents of the scan box around the bot (32 x 16 x 32, as engageHostiles always used). */
    public static final double SCAN_HALF_HORIZONTAL = 16.0D;
    public static final double SCAN_HALF_VERTICAL = 8.0D;
    /** Blocks the flee target sits away from the golem, measured from the bot. */
    public static final double FLEE_DISTANCE = 12.0D;
    /** One "Golem flee" log line per bot per this many ticks. */
    public static final long LOG_INTERVAL_TICKS = 100L;

    private GolemFleePolicy() {
    }

    /** True when a golem at this offset from the bot, targeting {@code targetsBot}, makes the bot run. */
    public static boolean shouldFlee(boolean targetsBot, double dx, double dy, double dz) {
        return targetsBot
                && Math.abs(dx) <= SCAN_HALF_HORIZONTAL
                && Math.abs(dz) <= SCAN_HALF_HORIZONTAL
                && Math.abs(dy) <= SCAN_HALF_VERTICAL;
    }

    /**
     * True when the flee log line may print again ({@code lastLogTick} &lt; 0 means never logged).
     * A tick ahead of now is from an earlier server in this JVM (ticks restart at 0), so it
     * counts as stale too. The same test prunes stale entries from the throttle map.
     */
    public static boolean shouldLog(long lastLogTick, long nowTick) {
        return lastLogTick < 0 || nowTick < lastLogTick || nowTick - lastLogTick >= LOG_INTERVAL_TICKS;
    }
}

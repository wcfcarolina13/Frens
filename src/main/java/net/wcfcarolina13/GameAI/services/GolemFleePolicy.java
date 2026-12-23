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
    /** Calm ticks after the last flee step before a paused job is taken up again (5 s). */
    public static final long RESUME_CALM_TICKS = 100L;
    /** A paused worker that is still running is interrupted again this often. */
    public static final long INTERRUPT_INTERVAL_TICKS = 20L;
    /** The flee check runs once per this many ticks ({@code AutoFaceEntity}, every 200 ms). */
    public static final long STEP_TICKS = 4L;
    /** Why the running job paused; the bot says it, so {@link StopFeedbackPolicy} does not repeat it. */
    public static final String PAUSE_REASON = "An iron golem is after me! I'm getting clear first.";

    /** What the flee does about the bot's running task this tick. */
    public enum TaskAction { NONE, PAUSE, INTERRUPT_AGAIN }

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
     * The flee owns the bot's movement, so a running task is paused, also one that starts mid-flee.
     * A paused task whose worker has not come out yet is interrupted again now and then.
     */
    public static TaskAction taskAction(boolean taskActive, boolean cancelRequested, long nowTick) {
        if (!taskActive) {
            return TaskAction.NONE;
        }
        if (!cancelRequested) {
            return TaskAction.PAUSE;
        }
        return nowTick % INTERRUPT_INTERVAL_TICKS < STEP_TICKS ? TaskAction.INTERRUPT_AGAIN : TaskAction.NONE;
    }

    /**
     * Carries out {@link #taskAction} on the bot's job. The interrupt brings its worker out of any
     * wait; without it the worker holds the slot, and steers, until that wait ends. A refused pause
     * (the job just ended) interrupts nothing: a pooled thread may be on its next task already.
     *
     * @return true when this call paused the job
     */
    public static boolean stopWorker(TaskAction action, TaskService.TaskTicket job, java.util.function.BooleanSupplier pause) {
        boolean paused = action == TaskAction.PAUSE && pause.getAsBoolean();
        if (paused || action == TaskAction.INTERRUPT_AGAIN) {
            job.interruptExecutingThread();
        }
        return paused;
    }

    /**
     * True while a job the flee paused must not start again: the golem was after the bot within
     * {@link #RESUME_CALM_TICKS}, or the paused worker is still on its way out (a resume then would be
     * refused as busy and lost). {@code lastFleeTick} &lt; 0 means no flee; a tick ahead of now is
     * from an earlier server.
     */
    public static boolean holdsResume(long lastFleeTick, long nowTick, boolean taskActive) {
        if (lastFleeTick < 0 || nowTick < lastFleeTick) {
            return false;
        }
        return taskActive || nowTick - lastFleeTick < RESUME_CALM_TICKS;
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

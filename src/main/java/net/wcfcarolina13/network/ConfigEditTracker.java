package net.wcfcarolina13.network;

import java.util.function.LongSupplier;

/**
 * Tells the server's answer to a settings save from a sync that came for another reason, such as a bot spawning. Every
 * save carries a number, and the server, accepting or refusing it, sends that number back with the settings as they are.
 * An open screen shows them once the answer to the last save is in. Settings made before the server saw the last click
 * are held back, because their old values would replace that click. If the answer never comes they are shown after all.
 * Render thread only.
 */
public final class ConfigEditTracker {
    /** How long after the last save, or the last answer to one, the next answer is still expected. */
    static final long ANSWER_WAIT_MS = 10_000L;

    private final LongSupplier clock;
    private int lastSent;
    private int waiting;
    private long waitingSince;
    private String held;

    public ConfigEditTracker() {
        this(() -> System.nanoTime() / 1_000_000L);
    }

    ConfigEditTracker(LongSupplier clock) {
        this.clock = clock;
    }

    /** The number for the save that goes out next. */
    public int next() {
        return lastSent + 1;
    }

    /** That save went out. */
    public void sent() {
        if (overdue()) {
            waiting = 0; // or an older server's next answers would all count as answers to earlier saves
        }
        lastSent++;
        waiting++;
        waitingSince = clock.getAsLong();
    }

    /**
     * May the settings in this sync be applied now? If not they are kept for {@link #takeOverdue()}. Ask before
     * {@link #synced}, which has to hear about every sync.
     *
     * @param answered the save it answers, or null
     * @param numbered whether this server sends numbers back, see {@link #synced}
     */
    public boolean accepts(String json, Integer answered, boolean numbered) {
        boolean outdated = isOutdated(answered, numbered);
        held = outdated ? json : null;
        return !outdated;
    }

    /**
     * A sync came in.
     *
     * @param answered the save it answers, or null
     * @param numbered whether this server sends numbers back. An older one answers each save with one sync, so they are counted.
     * @return true when no save is waiting for its answer, so what the server says is final
     */
    public boolean synced(Integer answered, boolean numbered) {
        if (!numbered) {
            waiting = Math.max(0, waiting - 1);
        } else if (answered != null) {
            waiting = Math.min(waiting, Math.max(0, lastSent - answered));
            waitingSince = clock.getAsLong();
        }
        return waiting == 0 || overdue();
    }

    /** Made before the server saw a click that is on its way. An answer says so by its number, however late it is. */
    public boolean isOutdated(Integer answered, boolean numbered) {
        if (!numbered) {
            return waiting > 1 && !overdue(); // one sync per save, so this answers an earlier one
        }
        return answered != null ? answered < lastSent : waiting > 0 && !overdue();
    }

    /** The newest settings held back for an answer that is not coming any more, once. Otherwise null. */
    public String takeOverdue() {
        if (held == null || !overdue()) {
            return null;
        }
        String json = held;
        held = null;
        return json;
    }

    private boolean overdue() {
        return waiting > 0 && clock.getAsLong() - waitingSince >= ANSWER_WAIT_MS;
    }

    /** Left the server: answers still owed will not come. */
    public void reset() {
        waiting = 0;
        held = null;
    }
}

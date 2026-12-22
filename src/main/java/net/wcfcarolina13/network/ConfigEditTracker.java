package net.wcfcarolina13.network;

/**
 * Tells the server's answer to a settings save from a sync that came for another reason, such as a bot spawning. Every
 * save carries a number, and the server, accepting or refusing it, sends that number back with the settings as they are.
 * An open screen shows them once the answer to the last save is in. Render thread only.
 */
public final class ConfigEditTracker {
    private int lastSent;
    private int waiting;

    /** The number for the save that goes out next. */
    public int next() {
        return lastSent + 1;
    }

    /** That save went out. */
    public void sent() {
        lastSent++;
        waiting++;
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
        }
        return waiting == 0;
    }

    /** A sync made before the server saw a click that is on its way. Its old values must not replace that click. */
    public boolean isOutdated(Integer answered, boolean numbered) {
        return numbered && answered == null && waiting > 0;
    }

    /** Left the server: answers still owed will not come. */
    public void reset() {
        waiting = 0;
    }
}

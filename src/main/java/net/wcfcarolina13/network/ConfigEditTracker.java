package net.wcfcarolina13.network;

/**
 * Counts the settings saves the server has not answered yet. It answers every save with a sync, accepted or refused, so
 * the sync that brings this to zero holds the settings as they really are, and an open screen can show them. An earlier
 * one may still miss a click that is on its way. Render thread only.
 */
public final class ConfigEditTracker {
    private int waiting;

    /** A save went out. */
    public void sent() {
        waiting++;
    }

    /** A sync came in. True when no save is waiting for its answer, so what the server says is final. */
    public boolean synced() {
        waiting = Math.max(0, waiting - 1);
        return waiting == 0;
    }

    /** Left the server: answers still owed will not come. */
    public void reset() {
        waiting = 0;
    }
}

package net.wcfcarolina13.GameAI.services;

import java.util.List;
import java.util.Locale;

/**
 * Pure-logic policy for the listening key ("talk to frens without saying a name").
 *
 * <p>No Minecraft imports so every rule (Hold vs Toggle activation, target priority
 * looked-at -> following -> nearest, and HUD marker formatting) is unit-tested directly
 * under JUnit.
 */
public final class ListeningKeyPolicy {

    /** Activation mode for the listening key. */
    public enum Mode {
        /** Press-to-talk: active while the bound key is held. */
        HOLD,
        /** Sticky toggle: press once to turn on, press again to turn off. */
        TOGGLE
    }

    /** Why the chosen fren will hear the next unaddressed chat line. */
    public enum Reason {
        NONE(""),
        LOOKED_AT("looking"),
        FOLLOWING("following"),
        NEAREST("nearest");

        private final String hudSuffix;

        Reason(String hudSuffix) {
            this.hudSuffix = hudSuffix;
        }

        public String hudSuffix() {
            return hudSuffix;
        }
    }

    /** Candidate fren evaluated for listening-key routing. */
    public record Candidate(
            String botId,
            String botName,
            boolean lookedAt,
            double lookRayDistSq,
            boolean followingPlayer,
            double distanceSq,
            boolean ownedOrAuthorized
    ) {
        public Candidate {
            botId = botId == null ? "" : botId.trim();
            botName = botName == null ? "" : botName.trim();
        }

        /** Back-compat constructor for tests where botId equals botName and access is owned. */
        public Candidate(String botName,
                         boolean lookedAt,
                         double lookRayDistSq,
                         boolean followingPlayer,
                         double distanceSq) {
            this(botName, botName, lookedAt, lookRayDistSq, followingPlayer, distanceSq, true);
        }
    }

    /** Resolved target for an active listening key. */
    public record Selection(String botId, String botName, Reason reason) {
        public static final Selection NONE = new Selection("", "", Reason.NONE);

        public Selection {
            botId = botId == null ? "" : botId.trim();
            botName = botName == null ? "" : botName.trim();
            reason = reason == null ? Reason.NONE : reason;
        }

        public Selection(String botName, Reason reason) {
            this(botName, botName, reason);
        }

        public boolean hasTarget() {
            return !botId.isEmpty() && !botName.isEmpty() && reason != Reason.NONE;
        }
    }

    /** Compact HUD marker display state. */
    public record HudState(boolean visible, String label, boolean hasTarget) {
        public static final HudState HIDDEN = new HudState(false, "", false);

        public HudState {
            label = label == null ? "" : label;
        }
    }

    /**
     * Default mode: Toggle so a first-time player using the default letter key can press once,
     * open chat, type or dictate, and press again when done without typing repeated characters.
     */
    public static final Mode DEFAULT_MODE = Mode.TOGGLE;

    /** Maximum distance (blocks) at which a fren can hear an active listening key. */
    public static final double MAX_RANGE_BLOCKS = 32.0D;

    /** Maximum distance (blocks) for the looked-at raycast (matches client look-at hints). */
    public static final double LOOK_RANGE_BLOCKS = 16.0D;

    public static final double MAX_RANGE_SQ = MAX_RANGE_BLOCKS * MAX_RANGE_BLOCKS;

    private ListeningKeyPolicy() {
    }

    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("hold".equals(normalized)) {
            return Mode.HOLD;
        }
        if ("toggle".equals(normalized)) {
            return Mode.TOGGLE;
        }
        return DEFAULT_MODE;
    }

    public static String toConfigValue(Mode mode) {
        return mode == Mode.HOLD ? "hold" : "toggle";
    }

    public static String chipLabel(Mode mode) {
        return mode == Mode.HOLD ? "HOLD" : "TOGGLE";
    }

    public static Mode toggleMode(Mode current) {
        return current == Mode.HOLD ? Mode.TOGGLE : Mode.HOLD;
    }

    public static Reason parseReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return Reason.NONE;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (Reason r : Reason.values()) {
            if (r.name().equals(normalized) || r.hudSuffix().equalsIgnoreCase(raw.trim())) {
                return r;
            }
        }
        return Reason.NONE;
    }

    /**
     * Computes whether listening should be active on this client tick.
     *
     * @param currentlyActive previous active state
     * @param mode            configured listening mode (Hold or Toggle)
     * @param holdDown        whether the bound key is currently held (physical or virtual press)
     * @param togglePressed   whether a fresh toggle press occurred (only when no screen captures typing)
     * @param allowHold       whether the current screen allows Hold activation (no screen or ChatScreen)
     */
    public static boolean nextActive(boolean currentlyActive,
                                     Mode mode,
                                     boolean holdDown,
                                     boolean togglePressed,
                                     boolean allowHold) {
        Mode effective = mode == null ? DEFAULT_MODE : mode;
        if (effective == Mode.HOLD) {
            return allowHold && holdDown;
        }
        return togglePressed ? !currentlyActive : currentlyActive;
    }

    /**
     * Picks which fren will receive an unaddressed chat line while listening is active.
     *
     * <p>Priority:
     * <ol>
     *   <li>The fren the player is looking at (closest ray intersection, within range).</li>
     *   <li>The fren following the player (nearest, within range).</li>
     *   <li>The nearest fren in range.</li>
     * </ol>
     */
    public static Selection pickTarget(List<Candidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Selection.NONE;
        }
        Candidate bestLookedAt = null;
        Candidate bestFollowing = null;
        Candidate bestNearest = null;

        for (Candidate c : candidates) {
            if (c == null || c.botId().isEmpty() || c.botName().isEmpty()) {
                continue;
            }
            if (!Double.isFinite(c.distanceSq()) || c.distanceSq() < 0.0D || c.distanceSq() > MAX_RANGE_SQ) {
                continue;
            }
            if (c.lookedAt() && Double.isFinite(c.lookRayDistSq()) && c.lookRayDistSq() >= 0.0D) {
                if (bestLookedAt == null || isBetterLookedAt(c, bestLookedAt)) {
                    bestLookedAt = c;
                }
            }
            if (c.followingPlayer()) {
                if (bestFollowing == null || isPreferredOver(c, bestFollowing)) {
                    bestFollowing = c;
                }
            }
            if (bestNearest == null || isPreferredOver(c, bestNearest)) {
                bestNearest = c;
            }
        }

        if (bestLookedAt != null) {
            return new Selection(bestLookedAt.botId(), bestLookedAt.botName(), Reason.LOOKED_AT);
        }
        if (bestFollowing != null) {
            return new Selection(bestFollowing.botId(), bestFollowing.botName(), Reason.FOLLOWING);
        }
        if (bestNearest != null) {
            return new Selection(bestNearest.botId(), bestNearest.botName(), Reason.NEAREST);
        }
        return Selection.NONE;
    }

    /** Builds the compact HUD marker state for the current listening status and resolved target. */
    public static HudState hudDisplay(boolean active, String botName, Reason reason) {
        return hudDisplay(active, true, botName, reason);
    }

    /**
     * Builds the compact HUD marker state. While {@code active} is true and the first server
     * target sync has not arrived yet ({@code !synced}), renders a neutral {@code "Listening..."}
     * marker instead of guessing from client-side player entities.
     */
    public static HudState hudDisplay(boolean active, boolean synced, String botName, Reason reason) {
        if (!active) {
            return HudState.HIDDEN;
        }
        String cleanName = botName == null ? "" : botName.trim();
        if (!synced && cleanName.isEmpty()) {
            return new HudState(true, "Listening...", false);
        }
        if (cleanName.isEmpty()) {
            return new HudState(true, "Listening: no fren nearby", false);
        }
        Reason effectiveReason = reason == null ? Reason.NONE : reason;
        String suffix = effectiveReason.hudSuffix();
        String label = suffix.isEmpty()
                ? ("Listening: " + cleanName)
                : ("Listening: " + cleanName + " (" + suffix + ")");
        return new HudState(true, label, true);
    }

    private static boolean isBetterLookedAt(Candidate a, Candidate b) {
        if (a.ownedOrAuthorized() != b.ownedOrAuthorized()) {
            return a.ownedOrAuthorized();
        }
        int rayCmp = Double.compare(a.lookRayDistSq(), b.lookRayDistSq());
        if (rayCmp != 0) {
            return rayCmp < 0;
        }
        return isCloser(a, b);
    }

    private static boolean isPreferredOver(Candidate a, Candidate b) {
        if (a.ownedOrAuthorized() != b.ownedOrAuthorized()) {
            return a.ownedOrAuthorized();
        }
        return isCloser(a, b);
    }

    private static boolean isCloser(Candidate a, Candidate b) {
        int distCmp = Double.compare(a.distanceSq(), b.distanceSq());
        if (distCmp != 0) {
            return distCmp < 0;
        }
        int nameCmp = a.botName().compareToIgnoreCase(b.botName());
        if (nameCmp != 0) {
            return nameCmp < 0;
        }
        return a.botId().compareTo(b.botId()) < 0;
    }
}

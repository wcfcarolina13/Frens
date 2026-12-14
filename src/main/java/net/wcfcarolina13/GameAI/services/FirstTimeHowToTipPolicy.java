package net.wcfcarolina13.GameAI.services;

/**
 * Pure-logic policy for the one-time, per-player per-world "ask a fren how to use Frens" tip.
 *
 * <p>No Minecraft imports so every rule (arming, delay/combat/speech-floor gating, and tip copy)
 * is unit-tested directly under JUnit.
 */
public final class FirstTimeHowToTipPolicy {

    /** Natural moment that armed the pending tip. */
    public enum Trigger {
        GREETING("greeting"),
        COMMAND("command");

        private final String label;

        Trigger(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Outcome of evaluating whether a pending first-time tip may be delivered now. */
    public enum GateVerdict {
        DELIVER,
        ALREADY_SEEN,
        WAITING_DELAY,
        PLAYER_UNAVAILABLE,
        BOT_UNAVAILABLE,
        IN_COMBAT,
        SPEECH_FLOOR_BUSY
    }

    /**
     * Split message parts around the listening keybind component so Minecraft can render
     * {@code Text.keybind("key.frens.listening")} dynamically while pure tests can inspect
     * the exact rendered string.
     */
    public record TipParts(String beforeKey, String afterKey) {
        public String format(String listeningKeyLabel) {
            String key = (listeningKeyLabel == null || listeningKeyLabel.isBlank()) ? "V" : listeningKeyLabel.trim();
            return beforeKey + key + afterKey;
        }
    }

    /** Short natural pause (ms) after a greeting or first command before the tip lands. */
    public static final long DELIVERY_DELAY_MS = 3_000L;

    /** Maximum distance (blocks) between speaker fren and player when delivering the tip. */
    public static final double MAX_RANGE_BLOCKS = 32.0D;

    public static final double MAX_RANGE_SQ = MAX_RANGE_BLOCKS * MAX_RANGE_BLOCKS;

    /** Keybind translation key referenced inside the chat tip. */
    public static final String LISTENING_KEY_TRANSLATION = "key.frens.listening";

    private FirstTimeHowToTipPolicy() {
    }

    /** True only when this player has never seen the tip in this world and has no pending tip armed. */
    public static boolean shouldArmPending(boolean alreadySeen,
                                           boolean alreadyPending,
                                           boolean validPlayer,
                                           boolean validBot) {
        return !alreadySeen && !alreadyPending && validPlayer && validBot;
    }

    /**
     * Evaluates whether a pending first-time tip may be delivered right now.
     *
     * <p>Never delivers during combat or while another bot is speaking (speech floor closed).
     * Non-DELIVER verdicts other than {@link GateVerdict#ALREADY_SEEN} defer until a calm moment.
     */
    public static GateVerdict evaluateGate(boolean alreadySeen,
                                           long nowMs,
                                           long eligibleAtMs,
                                           boolean playerAvailable,
                                           boolean botAvailable,
                                           boolean inCombat,
                                           boolean speechFloorOpen) {
        if (alreadySeen) {
            return GateVerdict.ALREADY_SEEN;
        }
        if (nowMs < eligibleAtMs) {
            return GateVerdict.WAITING_DELAY;
        }
        if (!playerAvailable) {
            return GateVerdict.PLAYER_UNAVAILABLE;
        }
        if (!botAvailable) {
            return GateVerdict.BOT_UNAVAILABLE;
        }
        if (inCombat) {
            return GateVerdict.IN_COMBAT;
        }
        if (!speechFloorOpen) {
            return GateVerdict.SPEECH_FLOOR_BUSY;
        }
        return GateVerdict.DELIVER;
    }

    /** Builds the message parts spoken by {@code botName} around the listening keybind label. */
    public static TipParts buildTipParts(String botName) {
        String speaker = (botName == null || botName.isBlank()) ? "Jake" : botName.trim();
        String before = speaker + ": By the way, you can ask me how anything in Frens works right in chat. "
                + "Say \"" + speaker + ", how do I fast travel?\", start with \"Bots, ...\" to ask everyone, "
                + "or use the listening key (";
        String after = ") to talk without saying a name.";
        return new TipParts(before, after);
    }

    /** Convenience formatter for tests and plain-text rendering. */
    public static String buildTipText(String botName, String listeningKeyLabel) {
        return buildTipParts(botName).format(listeningKeyLabel);
    }
}

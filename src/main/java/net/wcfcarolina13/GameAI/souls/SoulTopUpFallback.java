package net.wcfcarolina13.GameAI.souls;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * What a bot says in a party scene when the model answered its turn with another bot's line on every
 * try. That line is never given to it (#113 ruling), and staying silent looked like the bot ignored
 * the player, so it says one of these. Each fits any question or remark and claims nothing.
 */
final class SoulTopUpFallback {

    static final List<String> LINES = List.of(
            "Let me think on that.",
            "I heard you. Still making up my mind.",
            "Hm. Give me a moment with that one.",
            "I don't have a good answer for that yet.",
            "Not sure what to say to that yet.",
            "I'm listening. Ask me again in a bit.",
            "That one needs some thought.",
            "I'd have to think about it.");

    private SoulTopUpFallback() {
    }

    /** The first usable line, starting at a place that differs per scene and bot. */
    static Optional<String> pick(UUID correlationId, int botIndex, Predicate<String> usable) {
        int start = Math.floorMod((correlationId == null ? 0 : correlationId.hashCode()) + botIndex, LINES.size());
        for (int i = 0; i < LINES.size(); i++) {
            String line = LINES.get((start + i) % LINES.size());
            if (usable.test(line)) {
                return Optional.of(line);
            }
        }
        return Optional.empty();
    }
}

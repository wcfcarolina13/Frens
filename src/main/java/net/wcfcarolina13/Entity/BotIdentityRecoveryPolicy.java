package net.wcfcarolina13.Entity;

import java.util.List;
import java.util.function.Supplier;

/**
 * The UUID a bot spawns with when the settings file has none for it (it was reset). Each bot's UUID
 * lived only there, so a reset gave every bot a fresh random UUID: a new player to the world, with
 * the inventory coming back only through the by-name snapshot fallback. The bot's inventory snapshot
 * files are named {@code <alias>_<uuid>.nbt} and keep that UUID, so the newest one is reused; a UUID
 * whose user-cache name is the bot's exact spelling wins (a lower-case bot the old bug created is
 * cached too). No Minecraft imports.
 */
public final class BotIdentityRecoveryPolicy {

    /** A snapshot's UUID and the name the user cache holds for it (null when not cached). */
    public record Candidate(String uuid, String cachedName) {}

    private BotIdentityRecoveryPolicy() {
    }

    /** {@code newestFirst}: the snapshots' UUIDs, newest file first. Null when there is none to reuse. */
    public static String pick(String username, List<Candidate> newestFirst) {
        Candidate c = choose(username, newestFirst, false, () -> null);
        return c == null ? null : c.uuid();
    }

    /**
     * The identity to reuse: a snapshot candidate as {@link #pick} chooses it. With no snapshot
     * there is none, except on a server that looks names up on purpose ({@code onlineAuth}).
     * {@code nameLookup} is never asked elsewhere: it asks Mojang for a name the user cache does not
     * hold, and the name may be a real player's, which nothing in the cache tells from a bot's. Its
     * answer counts only with the exact spelling, since names are looked up ignoring case.
     */
    public static Candidate choose(String username, List<Candidate> newestFirst,
                                   boolean onlineAuth, Supplier<Candidate> nameLookup) {
        if (username == null) {
            return null;
        }
        if (newestFirst != null) {
            for (Candidate c : newestFirst) {
                if (c != null && valid(c.uuid()) && username.equals(c.cachedName())) {
                    return c;
                }
            }
            for (Candidate c : newestFirst) {
                if (c != null && valid(c.uuid()) && (c.cachedName() == null || c.cachedName().equalsIgnoreCase(username))) {
                    return c;
                }
            }
        }
        Candidate cacheByName = onlineAuth && (newestFirst == null || newestFirst.isEmpty()) ? nameLookup.get() : null;
        if (cacheByName != null && valid(cacheByName.uuid()) && username.equals(cacheByName.cachedName())) {
            return cacheByName;
        }
        return null;
    }

    /** The profile name to spawn with: the matched UUID's cached spelling, else the requested name. */
    public static String profileName(String username, Candidate matched) {
        return matched != null && matched.cachedName() != null && !matched.cachedName().isBlank()
                ? matched.cachedName() : username;
    }

    private static boolean valid(String uuid) {
        if (uuid == null) {
            return false;
        }
        try {
            java.util.UUID.fromString(uuid.trim());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

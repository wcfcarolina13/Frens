package net.wcfcarolina13.Entity;

import java.util.List;

/**
 * The UUID a bot spawns with when the settings file has none for it (it was reset). Each bot's UUID
 * lived only there, so a reset gave every bot a fresh random UUID: a new player to the world, with
 * the inventory coming back only through the by-name snapshot fallback. The bot's inventory snapshot
 * files are named {@code <alias>_<uuid>.nbt} and keep that UUID, so the newest one is reused; a UUID
 * whose user-cache name is the bot's exact spelling wins (a lower-case bot the old bug created is
 * cached too). No Minecraft imports.
 */
public final class BotIdentityRecoveryPolicy {

    /** A UUID from the saves and the name known for it (null when there is none). */
    public record Candidate(String uuid, String cachedName) {}

    private BotIdentityRecoveryPolicy() {
    }

    /** {@code newestFirst}: the snapshots' UUIDs, newest file first. Null when there is none to reuse. */
    public static String pick(String username, List<Candidate> newestFirst) {
        Candidate c = choose(username, newestFirst);
        return c == null ? null : c.uuid();
    }

    /**
     * The identity to reuse: a snapshot candidate as {@link #pick} chooses it, or null. A new bot's
     * name is never looked up: that asks Mojang for a name the user cache does not hold, and the
     * name may be a real player's, which nothing in the cache tells from a bot's.
     */
    public static Candidate choose(String username, List<Candidate> newestFirst) {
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
        return null;
    }

    /**
     * The identity a bot last lived under in this world, for online-mode dedicated servers. They
     * used to give a bot its name's Mojang account UUID and leave any other UUID in the settings
     * alone, so its data can be stored under a UUID the settings do not have. The newest inventory
     * snapshot says which. A death deletes the snapshots; then the death record does. An older
     * record has no UUID; then the newest memory folder does, if the user cache knows that UUID by
     * this name. Null: use the settings.
     */
    public static Candidate lastLived(String username, List<Candidate> snapshotsNewestFirst,
                                      String diedAs, List<Candidate> memoriesNewestFirst) {
        for (Candidate c : snapshotsNewestFirst) {
            if (valid(c.uuid()) && (c.cachedName() == null || c.cachedName().equalsIgnoreCase(username))) {
                return c;
            }
        }
        if (valid(diedAs)) {
            return new Candidate(diedAs, null);
        }
        for (Candidate c : memoriesNewestFirst) {
            if (valid(c.uuid()) && c.cachedName() != null && c.cachedName().equalsIgnoreCase(username)) {
                return c;
            }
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

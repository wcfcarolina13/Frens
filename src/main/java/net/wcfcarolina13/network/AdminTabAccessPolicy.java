package net.wcfcarolina13.network;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure access rules for the bot inventory's Admin tab, Bot Controls, and admin-permission
 * snapshots. Shared between server ({@code SurvivalRecruitmentService},
 * {@code RecruitmentAdminNetworkManager}, {@code BotSkinNetworkManager}) and client
 * ({@code BotPlayerInventoryScreen}, {@code BotRestoreScreen}, {@code BotGuideScreen}) so client
 * UI gating and server enforcement cannot drift.
 *
 * <p>No Minecraft imports so every rule is unit-testable directly under JUnit.
 */
public final class AdminTabAccessPolicy {

    /** Message sent to a non-admin whose skin change is refused because an operator turned it off. */
    public static final String SKIN_DENIED_MESSAGE = "An operator has turned off skin changes for you.";

    /**
     * Keys that control server-wide settings or operator-only screens. Operators and the
     * integrated-server host always pass; non-admins are ALWAYS refused even if an older
     * {@code settings.json5} saved {@code true} for one of these keys.
     */
    public static final Set<String> SERVER_ADMIN_ONLY_KEYS = Set.of(
            "open_bot_controls",
            "open_player_settings",
            "open_world_settings",
            "admin_preview_non_admin",
            "autonomous_rescues",
            "rescue_manage",
            "idle_hobbies_anywhere",
            "baritone_pathfinder",
            "bots_log_off_cant_sleep",
            "lock_blocks_mode"
    );

    /**
     * Canonical default global permissions for non-operators.
     * Only personal/owner-scoped conveniences default to {@code true}; every server-wide or
     * operator action defaults to {@code false}.
     */
    public static final Map<String, Boolean> DEFAULT_PERMISSION_GLOBALS = Map.ofEntries(
            Map.entry("open_spells", true),
            Map.entry("open_skin_chooser", true),
            Map.entry("gameplay_tips", true),
            Map.entry("listening_key_mode", true),
            Map.entry("preserve_expensive_gear", true),
            Map.entry("auto_accept_precious_foods", true),
            Map.entry("open_bot_controls", false),
            Map.entry("idle_hobbies_anywhere", false),
            Map.entry("baritone_pathfinder", false),
            Map.entry("bots_log_off_cant_sleep", false),
            Map.entry("lock_blocks_mode", false),
            Map.entry("skin_policy_custom", false),
            Map.entry("wizard_tome", false),
            Map.entry("learning_manage", false),
            Map.entry("recruit_manage", false),
            Map.entry("rescue_manage", false),
            Map.entry("recruit_reset", false),
            Map.entry("village_anchor", false),
            Map.entry("stage_debug", false)
    );

    /**
     * Admin-tab key for "My Voices >": the player's own voice mutes (client-only Soul Chat voice
     * mute plus their scripted voice-category mask). Personal, so every player sees it; it is
     * deliberately absent from {@link #DEFAULT_PERMISSION_GLOBALS} and {@link #SERVER_ADMIN_ONLY_KEYS}
     * because there is nothing for an operator to grant or refuse.
     */
    public static final String MY_VOICES_KEY = "my_voices";

    private AdminTabAccessPolicy() {
    }

    public static String normalizeKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    /** True for keys that require an operator or the integrated-server host unconditionally. */
    public static boolean isServerAdminOnlyKey(String permissionKey) {
        String k = normalizeKey(permissionKey);
        return !k.isEmpty() && SERVER_ADMIN_ONLY_KEYS.contains(k);
    }

    /** Default non-admin allowance for a permission key (fail-closed for unknown keys). */
    public static boolean defaultAllowed(String permissionKey) {
        String k = normalizeKey(permissionKey);
        if (k.isEmpty() || SERVER_ADMIN_ONLY_KEYS.contains(k)) {
            return false;
        }
        return DEFAULT_PERMISSION_GLOBALS.getOrDefault(k, false);
    }

    /**
     * Server-side permission check for a single key. Operators/host always pass. Non-admins are
     * refused for blank, unknown, or {@link #SERVER_ADMIN_ONLY_KEYS} keys regardless of any saved
     * override; otherwise per-user override wins over global default, which wins over
     * {@link #defaultAllowed}.
     */
    public static boolean isServerActionAllowed(String permissionKey,
                                                boolean isServerAdmin,
                                                Boolean userOverride,
                                                Boolean globalDefault) {
        if (isServerAdmin) {
            return true;
        }
        String k = normalizeKey(permissionKey);
        if (k.isEmpty() || SERVER_ADMIN_ONLY_KEYS.contains(k)) {
            return false;
        }
        if (userOverride != null) {
            return userOverride;
        }
        if (globalDefault != null) {
            return globalDefault;
        }
        return DEFAULT_PERMISSION_GLOBALS.getOrDefault(k, false);
    }

    /**
     * Client-side visibility/enablement for one Admin-tab entry. Used by both
     * {@code getVisibleAdminEntries()} and {@code isAdminEntryEnabled()} so drawing and clicking
     * cannot disagree.
     *
     * @param permissionKey         normalized or raw key for the entry (blank -> denied for non-admins)
     * @param isServerAdmin         true when the local player is op or integrated host
     * @param previewAsNonAdmin     true when an admin turned on "Preview as Non-Admin"
     * @param personalAlwaysAllowed true for purely per-player/owner tools (e.g. Preserve Expensive
     *                              Gear, Auto-accept Precious Foods) that need no admin grant
     * @param globalDefaults        last server-synced global defaults, or null
     * @param selfOverrides         last server-synced overrides for the local player, or null
     */
    public static boolean isEntryAllowed(String permissionKey,
                                         boolean isServerAdmin,
                                         boolean previewAsNonAdmin,
                                         boolean personalAlwaysAllowed,
                                         Map<String, Boolean> globalDefaults,
                                         Map<String, Boolean> selfOverrides) {
        String k = normalizeKey(permissionKey);
        boolean effectiveAdmin = isServerAdmin && !previewAsNonAdmin;
        if (effectiveAdmin) {
            return true;
        }
        if (k.isEmpty() || SERVER_ADMIN_ONLY_KEYS.contains(k)) {
            return false;
        }
        if (personalAlwaysAllowed) {
            return true;
        }
        if (!previewAsNonAdmin && selfOverrides != null && selfOverrides.containsKey(k)) {
            return Boolean.TRUE.equals(selfOverrides.get(k));
        }
        if (globalDefaults != null && globalDefaults.containsKey(k)) {
            return Boolean.TRUE.equals(globalDefaults.get(k));
        }
        return DEFAULT_PERMISSION_GLOBALS.getOrDefault(k, false);
    }

    /**
     * Non-op roster shortcut ("Companions >") shown in the Admin tab's Controls section when
     * "Bot Controls >" is hidden, preserving view-only roster access (PR #88) without exposing
     * Bot Controls. Hidden for active admins who already have "Bot Controls >".
     */
    public static boolean showCompanionsShortcut(boolean isServerAdmin, boolean previewAsNonAdmin) {
        return !(isServerAdmin && !previewAsNonAdmin);
    }

    /**
     * Whether {@code BotRestoreScreen} should draw and accept clicks on its bottom
     * "Manage settings -> Bot Controls" link. Hidden in view-only mode and for non-admins.
     */
    public static boolean showBotControlsLinkInRoster(boolean canManageRoster, boolean isServerAdmin) {
        return canManageRoster && isServerAdmin;
    }

    /**
     * Whether {@code BotGuideScreen} should show its top-right "Admin" button.
     * Non-admins never see the "Admin" shortcut in Guide; admins see it when standalone or when
     * the parent inventory screen has an enabled Admin tab.
     */
    public static boolean showGuideAdminButton(boolean hasInventoryParent,
                                               boolean parentCanShowAdminTab,
                                               boolean isServerAdmin) {
        return isServerAdmin && (!hasInventoryParent || parentCanShowAdminTab);
    }

    /**
     * Dialogue log prefix when clicking an entry in the Admin tab. Only active admins see
     * {@code "You (Admin): "}; non-admins (and non-admin preview) see {@code "You: "}.
     */
    public static String dialogueEchoPrefix(boolean isServerAdmin, boolean previewAsNonAdmin) {
        return (isServerAdmin && !previewAsNonAdmin) ? "You (Admin): " : "You: ";
    }

    /**
     * Filters per-user permission overrides before sending a snapshot to {@code recipient}.
     * Admins receive the full map; non-admins receive at most their own UUID entry so other
     * players' UUIDs and overrides are never disclosed.
     */
    public static Map<String, Map<String, Boolean>> filterUserOverridesForRecipient(
            boolean recipientIsServerAdmin,
            String recipientUuid,
            Map<String, Map<String, Boolean>> allOverrides) {
        Map<String, Map<String, Boolean>> out = new LinkedHashMap<>();
        if (allOverrides == null || allOverrides.isEmpty()) {
            return out;
        }
        if (recipientIsServerAdmin) {
            for (Map.Entry<String, Map<String, Boolean>> e : allOverrides.entrySet()) {
                if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                    out.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
                }
            }
            return out;
        }
        String selfKey = normalizeKey(recipientUuid);
        if (selfKey.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, Map<String, Boolean>> e : allOverrides.entrySet()) {
            if (normalizeKey(e.getKey()).equals(selfKey) && e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(selfKey, new LinkedHashMap<>(e.getValue()));
                break;
            }
        }
        return out;
    }

    /**
     * Filters the known-users UUID->name table before sending a permissions snapshot.
     * Admins receive the full map; non-admins receive an empty map.
     */
    public static Map<String, String> filterKnownUsersForRecipient(boolean recipientIsServerAdmin,
                                                                   Map<String, String> allKnownUsers) {
        if (!recipientIsServerAdmin || allKnownUsers == null || allKnownUsers.isEmpty()) {
            return Map.of();
        }
        return new LinkedHashMap<>(allKnownUsers);
    }
}

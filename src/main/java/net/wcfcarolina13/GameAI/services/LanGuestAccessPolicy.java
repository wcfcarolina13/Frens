package net.wcfcarolina13.GameAI.services;

import net.wcfcarolina13.network.FortifyWallEditPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pure policy for the per-world "Guest bots (LAN / non-op)" admin setting (off by default).
 *
 * <p>When OFF (default): non-op guests cannot use {@code /bot} directly, cannot create or spawn
 * companions from the Companions roster, and cannot use {@code BotActionPayload.Action.SPAWN}.
 *
 * <p>When ON: non-op guests may create/spawn and command ONLY their own companions (never the
 * host's companions, never another player's companions, never legacy unowned saved companions,
 * never creative-mode companions, and never server-wide admin/debug controls).
 *
 * <p>No Minecraft imports so every rule is unit-testable directly under JUnit.
 */
public final class LanGuestAccessPolicy {

    /** Off by default per Bradley's Dec 13 ruling (item 104). */
    public static final boolean DEFAULT_ENABLED = false;

    private LanGuestAccessPolicy() {
    }

    /** Whether {@code /bot} root permission passes for a command source. */
    public static boolean allowsBotCommandRoot(boolean isConsoleOrNoPlayer,
                                               boolean isOperator,
                                               boolean isIntegratedHost,
                                               boolean lanGuestBotsAllowed) {
        if (HostPermissionPolicy.allowsBotCommands(isConsoleOrNoPlayer, isOperator, isIntegratedHost)) {
            return true;
        }
        return lanGuestBotsAllowed;
    }

    /**
     * Whether a player may use Spawn Selected / Create in the Companions roster. Note that
     * {@code RosterVisibilityPolicy.visible} and {@code otherWorldsFor} still take {@code isServerAdmin}
     * (never this flag), so a guest sees only their own saved companions in this world.
     */
    public static boolean canManageRoster(boolean isServerAdmin, boolean lanGuestBotsAllowed) {
        return isServerAdmin || lanGuestBotsAllowed;
    }

    /** Whether a player may target a registered companion in bot commands. */
    public static boolean canTargetBot(boolean isServerAdmin, UUID requesterUuid, UUID botOwnerUuid) {
        if (isServerAdmin) {
            return true;
        }
        return requesterUuid != null && requesterUuid.equals(botOwnerUuid);
    }

    /** Decision for spawning or restoring a companion alias. */
    public enum SpawnDecision {
        ALLOW_ADMIN,
        ALLOW_GUEST_NEW,
        ALLOW_GUEST_OWN_RESTORE,
        DENY_GUEST_TOGGLE_OFF,
        DENY_CREATIVE_FOR_GUEST,
        DENY_OWNED_BY_OTHER,
        DENY_UNOWNED_EXISTING,
        DENY_QUESTING_UNRECRUITED
    }

    public static boolean spawnAllowed(SpawnDecision decision) {
        return decision == SpawnDecision.ALLOW_ADMIN
                || decision == SpawnDecision.ALLOW_GUEST_NEW
                || decision == SpawnDecision.ALLOW_GUEST_OWN_RESTORE;
    }

    /**
     * Authorizes a spawn request for {@code alias} by {@code requesterUuid}.
     *
     * @param isServerAdmin          operator, integrated host, or console
     * @param lanGuestBotsAllowed    per-world admin toggle (off by default)
     * @param creativeRequested      true if explicit gamemode is creative
     * @param questingModeEnabled    true when world is in Survival Recruitment (Questing) mode
     * @param worldRecruited         true when Questing mode recruitment is already complete
     * @param requesterUuid          UUID of the requesting player (may be null for console)
     * @param recordedOwnerUuid      recorded owner UUID string for {@code alias}, or null/blank if none
     * @param hasExistingSavedRecord true if {@code alias} already exists in saved bot records
     *                               (bot controls, world states, profiles, or ownership)
     */
    public static SpawnDecision evaluateSpawn(boolean isServerAdmin,
                                              boolean lanGuestBotsAllowed,
                                              boolean creativeRequested,
                                              boolean questingModeEnabled,
                                              boolean worldRecruited,
                                              UUID requesterUuid,
                                              String recordedOwnerUuid,
                                              boolean hasExistingSavedRecord) {
        if (isServerAdmin) {
            return SpawnDecision.ALLOW_ADMIN;
        }
        if (!lanGuestBotsAllowed) {
            return SpawnDecision.DENY_GUEST_TOGGLE_OFF;
        }
        if (creativeRequested) {
            return SpawnDecision.DENY_CREATIVE_FOR_GUEST;
        }
        if (questingModeEnabled && !worldRecruited) {
            return SpawnDecision.DENY_QUESTING_UNRECRUITED;
        }
        if (requesterUuid == null) {
            return SpawnDecision.DENY_GUEST_TOGGLE_OFF;
        }
        if (recordedOwnerUuid != null && !recordedOwnerUuid.isBlank()) {
            try {
                UUID owner = UUID.fromString(recordedOwnerUuid.trim());
                return requesterUuid.equals(owner)
                        ? SpawnDecision.ALLOW_GUEST_OWN_RESTORE
                        : SpawnDecision.DENY_OWNED_BY_OTHER;
            } catch (IllegalArgumentException ignored) {
                return SpawnDecision.DENY_OWNED_BY_OTHER;
            }
        }
        if (hasExistingSavedRecord) {
            return SpawnDecision.DENY_UNOWNED_EXISTING;
        }
        return SpawnDecision.ALLOW_GUEST_NEW;
    }

    /** Plain player-facing refusal line (no em dashes, no semicolons). */
    public static String spawnRefusalMessage(SpawnDecision decision) {
        if (decision == null) {
            return "Only an operator or the host can create bots.";
        }
        return switch (decision) {
            case DENY_GUEST_TOGGLE_OFF -> "Only an operator or the host can create bots.";
            case DENY_CREATIVE_FOR_GUEST -> "Only an operator or the host can spawn companions in creative mode.";
            case DENY_OWNED_BY_OTHER -> "That companion belongs to another player.";
            case DENY_UNOWNED_EXISTING -> "That companion name belongs to an existing world companion. Pick a new name.";
            case DENY_QUESTING_UNRECRUITED -> "Bots are unavailable until this world has recruited its companion.";
            case ALLOW_ADMIN, ALLOW_GUEST_NEW, ALLOW_GUEST_OWN_RESTORE -> "";
        };
    }

    /**
     * Access tier for each top-level {@code /bot} subcommand. Kept here so the command audit
     * stays in code and is verified by unit tests.
     */
    public enum SubcommandTier {
        /** Operator or integrated host only (never reachable by non-op guests). */
        ADMIN_ONLY,
        /** Reachable when guest toggle is ON, strictly owner-scoped to the guest's own bots. */
        OWNER_SCOPED,
        /** Reachable when guest toggle is ON, scoped to the caller's own player state/bases/allies. */
        SELF_SCOPED
    }

    /** Complete audited tier map for every top-level {@code /bot} subcommand. */
    public static final Map<String, SubcommandTier> SUBCOMMAND_TIERS = buildSubcommandTiers();

    private static Map<String, SubcommandTier> buildSubcommandTiers() {
        Map<String, SubcommandTier> m = new LinkedHashMap<>();
        // Server-admin only (blocked even when LAN guest toggle is ON)
        for (String cmd : List.of(
                "legacy", "wizard_tome", "debug", "worldmode", "config", "forceplace",
                "recruit", "forget", "emote", "learn", "zone", "set", "equip",
                "testgear", "test_chat_message", "mine_block",
                "follow_check", "sound_test", "testchatter", "dialogue_test", "chat_check", "identity_check",
                "walk", "jump", "teleport_forward", "go_to", "get_block_map", "chart_path_to_block",
                "reset_autoface", "use-key", "look", "release-all-keys",
                "getHotbarItems", "getSelectedItem", "equipArmor", "removeArmor"
        )) {
            m.put(cmd.toLowerCase(Locale.ROOT), SubcommandTier.ADMIN_ONLY);
        }
        // Owner-scoped bot commands (guest's own companions only; host/other bots refused)
        for (String cmd : List.of(
                "spawn", "list", "despawn", "stop", "standdown", "resume", "r", "heal", "sleep",
                "inventory", "skill", "fish", "flare", "shelter", "build", "leash", "hitch", "retrieve", "fortify",
                "direction", "look_player", "follow", "follow-distance",
                "auto_return_sunset", "auto_return_self_sufficient", "tactical_shelter",
                "auto_return_sunset_guard_patrol", "auto_return_skip_permission", "attack_named_mobs", "attack_filter",
                "auto_return_sunset_prefer_last_bed", "idle_hobbies", "hobby", "auto_hunt_starving",
                "idle_now", "unleash_tethered", "leash_on_dismount",
                "come", "regroup", "go_to_look", "shelter_look", "build_look",
                "guard", "patrol", "stay", "stay_here", "return_to_base", "return",
                "fight_with_me", "defend", "stance",
                "craft", "place", "cook", "store", "give", "open",
                "companion", "compass", "soul"
        )) {
            m.put(cmd.toLowerCase(Locale.ROOT), SubcommandTier.OWNER_SCOPED);
        }
        // Self-scoped commands (player's own bases, allies, feed confirmations)
        for (String cmd : List.of("base", "ally", "feedconfirm", "feedcancel")) {
            m.put(cmd.toLowerCase(Locale.ROOT), SubcommandTier.SELF_SCOPED);
        }
        return Collections.unmodifiableMap(m);
    }

    /** Fail-closed subcommand check for non-admin guests. */
    public static boolean isSubcommandAllowedForGuest(String subcommand, boolean lanGuestBotsAllowed) {
        if (!lanGuestBotsAllowed || subcommand == null || subcommand.isBlank()) {
            return false;
        }
        SubcommandTier tier = SUBCOMMAND_TIERS.get(subcommand.trim().toLowerCase(Locale.ROOT));
        return tier == SubcommandTier.OWNER_SCOPED || tier == SubcommandTier.SELF_SCOPED;
    }

    /**
     * Parsed wall check for a direct {@code /bot fortify ...}, {@code /bot skill fortify_village ...},
     * or {@code /bot skill fortify_moat ...} invocation by a non-admin player.
     *
     * @param adminOnly true when the subcommand is admin-only ({@code list}, {@code name},
     *                  {@code report_cavities})
     * @param wallUse   the {@link FortifyWallEditPolicy.Use} to enforce, or null for start/dry_run
     * @param label     explicit wall label, or {@code ""} for nearest-wall resolution
     */
    public record FortifyChatCheck(boolean adminOnly, FortifyWallEditPolicy.Use wallUse, String label) {
        public static final FortifyChatCheck NONE = new FortifyChatCheck(false, null, "");
    }

    /**
     * Extracts the Fortify subcommand and wall label from {@code skillName} and the lowercase
     * {@code options} list built by {@code modCommandRegistry.executeSkill}, mirroring
     * {@code FortifyVillageSkill} and {@code FortifyMoatSkill} so direct chat commands enforce
     * the exact same wall ownership checks as {@code BotActionNetworkManager}.
     */
    public static FortifyChatCheck resolveFortifyChatCheck(String skillName, List<String> options) {
        String normalizedSkill = skillName == null ? "" : skillName.trim().toLowerCase(Locale.ROOT);
        if ("fortify_moat".equals(normalizedSkill)) {
            List<String> labelTokens = new ArrayList<>();
            if (options != null) {
                for (String tok : options) {
                    if (tok != null && !tok.isBlank()) {
                        labelTokens.add(tok.trim());
                    }
                }
            }
            return new FortifyChatCheck(false, FortifyWallEditPolicy.Use.WORK, String.join(" ", labelTokens));
        }
        if (!"fortify_village".equals(normalizedSkill) && !"fortify".equals(normalizedSkill)) {
            return FortifyChatCheck.NONE;
        }
        if (options == null || options.isEmpty()) {
            return FortifyChatCheck.NONE;
        }
        String first = options.get(0) == null ? "" : options.get(0).trim().toLowerCase(Locale.ROOT);
        if (first.isEmpty() || "start".equals(first) || "dry_run".equals(first) || "dryrun".equals(first)) {
            return FortifyChatCheck.NONE;
        }
        if ("list".equals(first)
                || "name".equals(first)
                || "report_cavities".equals(first)
                || ("report".equals(first) && options.size() > 1
                        && "cavities".equalsIgnoreCase(options.get(1) == null ? "" : options.get(1).trim()))) {
            return new FortifyChatCheck(true, null, "");
        }
        FortifyWallEditPolicy.Use use = "merge".equals(first)
                ? FortifyWallEditPolicy.Use.EDIT
                : FortifyWallEditPolicy.useForSub(first);
        if (use == null) {
            return FortifyChatCheck.NONE;
        }
        List<String> labelTokens = new ArrayList<>();
        for (int i = 1; i < options.size(); i++) {
            String tok = options.get(i);
            if (tok == null || tok.isBlank()) {
                continue;
            }
            String lower = tok.trim().toLowerCase(Locale.ROOT);
            if ("patch".equals(first) && "auto".equals(lower)) {
                continue;
            }
            if ("dry_run".equals(lower) || "dryrun".equals(lower) || "force".equals(lower)) {
                continue;
            }
            labelTokens.add(tok.trim());
        }
        return new FortifyChatCheck(false, use, String.join(" ", labelTokens));
    }
}

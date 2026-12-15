package net.wcfcarolina13.GameAI.services;

import net.wcfcarolina13.FilingSystem.ManualConfig;
import net.wcfcarolina13.network.AdminTabAccessPolicy;
import net.wcfcarolina13.network.FortifyWallEditPolicy;
import net.wcfcarolina13.network.RosterVisibilityPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LanGuestAccessPolicyTest {

    private static final UUID HOST = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID GUEST = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID OTHER = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Test
    void toggleDefaultsOffInPolicyAndConfigState() {
        assertFalse(LanGuestAccessPolicy.DEFAULT_ENABLED);
        ManualConfig.SurvivalRecruitmentState st = new ManualConfig.SurvivalRecruitmentState();
        assertFalse(st.isAllowLanGuestBots());
        st.setAllowLanGuestBots(true);
        assertTrue(st.isAllowLanGuestBots());
        st.setAllowLanGuestBots(false);
        assertFalse(st.isAllowLanGuestBots());
    }

    @Test
    void botCommandRootGateHonoursToggleAndAdmins() {
        // Default OFF: non-op guest blocked, admins/console pass
        assertFalse(LanGuestAccessPolicy.allowsBotCommandRoot(false, false, false, false));
        assertFalse(HostPermissionPolicy.allowsBotCommands(false, false, false, false));
        assertTrue(LanGuestAccessPolicy.allowsBotCommandRoot(true, false, false, false));
        assertTrue(LanGuestAccessPolicy.allowsBotCommandRoot(false, true, false, false));
        assertTrue(LanGuestAccessPolicy.allowsBotCommandRoot(false, false, true, false));

        // Toggle ON: non-op guest passes root gate (subcommands & owner checks enforce boundaries)
        assertTrue(LanGuestAccessPolicy.allowsBotCommandRoot(false, false, false, true));
        assertTrue(HostPermissionPolicy.allowsBotCommands(false, false, false, true));
    }

    @Test
    void rosterManagementAndVisibilityKeepHostCompanionsHiddenFromGuests() {
        // Toggle OFF: guest cannot manage roster
        assertFalse(LanGuestAccessPolicy.canManageRoster(false, false));
        assertTrue(LanGuestAccessPolicy.canManageRoster(true, false));

        // Toggle ON: guest can create/spawn in roster, STILL only sees own bots and no other worlds
        assertTrue(LanGuestAccessPolicy.canManageRoster(false, true));
        Map<String, String> owners = Map.of("HostJake", HOST.toString(), "GuestAva", GUEST.toString());
        List<String> guestVisible = RosterVisibilityPolicy.visible(
                List.of("HostJake", "GuestAva", "LegacyBot"), owners::get, GUEST.toString(), false);
        assertEquals(List.of("GuestAva"), guestVisible);
        assertEquals(List.of(), RosterVisibilityPolicy.otherWorldsFor(List.of("OtherWorldBot"), false));

        // Bot Controls link in roster remains hidden for non-admin even when canManageRoster is true
        assertFalse(AdminTabAccessPolicy.showBotControlsLinkInRoster(true, false));
        assertTrue(AdminTabAccessPolicy.showBotControlsLinkInRoster(true, true));
    }

    @Test
    void spawnBlockedForGuestsWhenToggleOff() {
        LanGuestAccessPolicy.SpawnDecision d = LanGuestAccessPolicy.evaluateSpawn(
                false, false, false, false, false, GUEST, null, false);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_GUEST_TOGGLE_OFF, d);
        assertFalse(LanGuestAccessPolicy.spawnAllowed(d));
        assertFalse(LanGuestAccessPolicy.spawnRefusalMessage(d).isBlank());
    }

    @Test
    void spawnAllowsGuestNewOrOwnRestoreWhenToggleOn() {
        LanGuestAccessPolicy.SpawnDecision fresh = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, null, false);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.ALLOW_GUEST_NEW, fresh);
        assertTrue(LanGuestAccessPolicy.spawnAllowed(fresh));

        LanGuestAccessPolicy.SpawnDecision ownRestore = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, GUEST.toString(), true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.ALLOW_GUEST_OWN_RESTORE, ownRestore);
        assertTrue(LanGuestAccessPolicy.spawnAllowed(ownRestore));
    }

    @Test
    void spawnRefusesHostOtherLegacyCreativeAndUnrecruitedQuestingForGuests() {
        // Host's companion (even if shelved)
        LanGuestAccessPolicy.SpawnDecision hostOwned = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, HOST.toString(), true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_OWNED_BY_OTHER, hostOwned);
        assertFalse(LanGuestAccessPolicy.spawnAllowed(hostOwned));

        // Another player's companion
        LanGuestAccessPolicy.SpawnDecision otherOwned = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, OTHER.toString(), true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_OWNED_BY_OTHER, otherOwned);

        // Malformed owner UUID fails closed
        LanGuestAccessPolicy.SpawnDecision badOwner = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, "not-a-uuid", true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_OWNED_BY_OTHER, badOwner);

        // Existing unowned/legacy world companion cannot be claimed by a guest
        LanGuestAccessPolicy.SpawnDecision unownedExisting = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, false, false, GUEST, null, true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_UNOWNED_EXISTING, unownedExisting);
        assertFalse(LanGuestAccessPolicy.spawnAllowed(unownedExisting));

        // Creative mode refused for guests
        LanGuestAccessPolicy.SpawnDecision creative = LanGuestAccessPolicy.evaluateSpawn(
                false, true, true, false, false, GUEST, null, false);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_CREATIVE_FOR_GUEST, creative);
        assertFalse(LanGuestAccessPolicy.spawnAllowed(creative));

        // Questing mode before recruitment refused for guests, allowed for new bot after recruitment
        LanGuestAccessPolicy.SpawnDecision unrecruited = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, true, false, GUEST, null, false);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_QUESTING_UNRECRUITED, unrecruited);
        assertFalse(LanGuestAccessPolicy.spawnAllowed(unrecruited));

        LanGuestAccessPolicy.SpawnDecision afterRecruitNew = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, true, true, GUEST, null, false);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.ALLOW_GUEST_NEW, afterRecruitNew);
        assertTrue(LanGuestAccessPolicy.spawnAllowed(afterRecruitNew));

        // Questing mode after recruitment STILL blocks host's recruited companion
        LanGuestAccessPolicy.SpawnDecision afterRecruitHostBot = LanGuestAccessPolicy.evaluateSpawn(
                false, true, false, true, true, GUEST, HOST.toString(), true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.DENY_OWNED_BY_OTHER, afterRecruitHostBot);
    }

    @Test
    void spawnAlwaysAllowsServerAdmin() {
        LanGuestAccessPolicy.SpawnDecision d = LanGuestAccessPolicy.evaluateSpawn(
                true, false, true, true, false, HOST, OTHER.toString(), true);
        assertEquals(LanGuestAccessPolicy.SpawnDecision.ALLOW_ADMIN, d);
        assertTrue(LanGuestAccessPolicy.spawnAllowed(d));
    }

    @Test
    void targetBotEnforcesStrictOwnerScopingForGuests() {
        assertTrue(LanGuestAccessPolicy.canTargetBot(false, GUEST, GUEST));
        assertFalse(LanGuestAccessPolicy.canTargetBot(false, GUEST, HOST));
        assertFalse(LanGuestAccessPolicy.canTargetBot(false, GUEST, OTHER));
        assertFalse(LanGuestAccessPolicy.canTargetBot(false, GUEST, null));
        assertFalse(LanGuestAccessPolicy.canTargetBot(false, null, GUEST));

        assertTrue(LanGuestAccessPolicy.canTargetBot(true, HOST, GUEST));
        assertTrue(LanGuestAccessPolicy.canTargetBot(true, HOST, null));
    }

    @Test
    void everyAdminAndDebugSubcommandStaysBlockedForGuestsEvenWhenToggleOn() {
        List<String> adminOnly = List.of(
                "legacy", "wizard_tome", "debug", "worldmode", "config", "forceplace",
                "recruit", "forget", "emote", "learn", "zone", "set", "equip",
                "testgear", "test_chat_message", "mine_block",
                "follow_check", "sound_test", "testchatter", "dialogue_test", "chat_check", "identity_check",
                "walk", "jump", "teleport_forward", "go_to", "get_block_map", "chart_path_to_block",
                "reset_autoface", "use-key", "look", "release-all-keys",
                "getHotbarItems", "getSelectedItem", "equipArmor", "removeArmor"
        );
        for (String sub : adminOnly) {
            assertEquals(LanGuestAccessPolicy.SubcommandTier.ADMIN_ONLY,
                    LanGuestAccessPolicy.SUBCOMMAND_TIERS.get(sub.toLowerCase()),
                    "Expected ADMIN_ONLY tier for /bot " + sub);
            assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest(sub, true),
                    "Guest must be blocked from /bot " + sub + " even when toggle is ON");
            assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest(sub, false),
                    "Guest must be blocked from /bot " + sub + " when toggle is OFF");
        }
        // Fail closed for unknown or blank subcommands
        assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest("unknown_future_cmd", true));
        assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest("", true));
        assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest(null, true));
    }

    @Test
    void ownerScopedAndSelfScopedSubcommandsOpenOnlyWhenToggleOn() {
        List<String> guestReachable = List.of(
                "spawn", "list", "despawn", "stop", "standdown", "resume", "r", "heal", "sleep",
                "inventory", "skill", "fish", "flare", "shelter", "build", "leash", "hitch", "retrieve", "fortify",
                "direction", "look_player", "follow", "follow-distance",
                "come", "regroup", "go_to_look", "shelter_look", "build_look",
                "guard", "patrol", "stay", "stay_here", "return_to_base", "return",
                "fight_with_me", "defend", "stance",
                "craft", "place", "cook", "store", "give", "open",
                "companion", "compass", "soul",
                "base", "ally", "feedconfirm", "feedcancel"
        );
        for (String sub : guestReachable) {
            assertFalse(LanGuestAccessPolicy.isSubcommandAllowedForGuest(sub, false),
                    "Toggle OFF must block /bot " + sub);
            assertTrue(LanGuestAccessPolicy.isSubcommandAllowedForGuest(sub, true),
                    "Toggle ON must allow owner/self-scoped /bot " + sub);
        }
    }

    @Test
    void fortifyChatCheckMirrorsWallOwnershipRules() {
        // Admin-only list, name, and report_cavities
        var listCheck = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("list"));
        assertTrue(listCheck.adminOnly());
        assertNull(listCheck.wallUse());

        assertTrue(LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("name", "HostWall", "Stolen")).adminOnly());
        assertTrue(LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("report_cavities")).adminOnly());
        assertTrue(LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("report", "cavities")).adminOnly());

        // Hull edit (expand and merge alias)
        var expandCheck = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("expand", "Host", "Village"));
        assertFalse(expandCheck.adminOnly());
        assertEquals(FortifyWallEditPolicy.Use.EDIT, expandCheck.wallUse());
        assertEquals("Host Village", expandCheck.label());

        var mergeCheck = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify", List.of("merge", "HostWall"));
        assertFalse(mergeCheck.adminOnly());
        assertEquals(FortifyWallEditPolicy.Use.EDIT, mergeCheck.wallUse());
        assertEquals("HostWall", mergeCheck.label());

        // Work (patch auto strips trailing auto)
        var patchAuto = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("patch", "HostWall", "auto"));
        assertEquals(FortifyWallEditPolicy.Use.WORK, patchAuto.wallUse());
        assertEquals("HostWall", patchAuto.label());

        // Direct fortify_moat skill checks wall ownership (named and nearest-wall)
        var moatNamed = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_moat", List.of("HostWall"));
        assertFalse(moatNamed.adminOnly());
        assertEquals(FortifyWallEditPolicy.Use.WORK, moatNamed.wallUse());
        assertEquals("HostWall", moatNamed.label());
        var moatNearest = LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_moat", List.of());
        assertEquals(FortifyWallEditPolicy.Use.WORK, moatNearest.wallUse());
        assertEquals("", moatNearest.label());

        // Blank label (nearest wall) for resume / status / drift / moat
        assertEquals(FortifyWallEditPolicy.Use.WORK,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("resume")).wallUse());
        assertEquals("", LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("resume")).label());
        assertEquals(FortifyWallEditPolicy.Use.VIEW,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("status", "HostWall")).wallUse());
        assertEquals(FortifyWallEditPolicy.Use.VIEW,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("drift")).wallUse());

        // Start / dry_run / empty / unrelated skill touch no saved wall
        assertEquals(LanGuestAccessPolicy.FortifyChatCheck.NONE,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of()));
        assertEquals(LanGuestAccessPolicy.FortifyChatCheck.NONE,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("start")));
        assertEquals(LanGuestAccessPolicy.FortifyChatCheck.NONE,
                LanGuestAccessPolicy.resolveFortifyChatCheck("fortify_village", List.of("dry_run")));
        assertEquals(LanGuestAccessPolicy.FortifyChatCheck.NONE,
                LanGuestAccessPolicy.resolveFortifyChatCheck("woodcut", List.of("expand", "HostWall")));
    }

    @Test
    void serverAdminOnlyAdminTabKeysRemainBlockedForGuests() {
        for (String key : AdminTabAccessPolicy.SERVER_ADMIN_ONLY_KEYS) {
            assertFalse(AdminTabAccessPolicy.isServerActionAllowed(key, false, true, true),
                    "Non-admin guest must remain blocked from admin-only key " + key);
            assertTrue(AdminTabAccessPolicy.isServerActionAllowed(key, true, false, false));
        }
    }
}

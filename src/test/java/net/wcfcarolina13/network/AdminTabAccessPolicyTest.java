package net.wcfcarolina13.network;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminTabAccessPolicyTest {

    @Test
    void serverAdminOnlyKeysAreBlockedForNonAdminsEvenWithLegacySavedTrue() {
        Map<String, Boolean> legacyGlobals = Map.of(
                "open_bot_controls", true,
                "idle_hobbies_anywhere", true,
                "baritone_pathfinder", true,
                "bots_log_off_cant_sleep", true,
                "lock_blocks_mode", true,
                "autonomous_rescues", true,
                "rescue_manage", true
        );
        Map<String, Boolean> legacyOverrides = Map.of(
                "open_bot_controls", true,
                "idle_hobbies_anywhere", true,
                "baritone_pathfinder", true,
                "lock_blocks_mode", true
        );

        for (String key : AdminTabAccessPolicy.SERVER_ADMIN_ONLY_KEYS) {
            assertTrue(AdminTabAccessPolicy.isServerAdminOnlyKey(key), "expected server-admin-only: " + key);
            assertFalse(AdminTabAccessPolicy.defaultAllowed(key), "defaultAllowed must be false: " + key);
            assertFalse(AdminTabAccessPolicy.isServerActionAllowed(key, false, true, true),
                    "server check must deny non-admin even when saved true: " + key);
            assertTrue(AdminTabAccessPolicy.isServerActionAllowed(key, true, false, false),
                    "server check must allow admin: " + key);
            assertFalse(AdminTabAccessPolicy.isEntryAllowed(key, false, false, false, legacyGlobals, legacyOverrides),
                    "client entry must stay hidden for non-admin: " + key);
            assertFalse(AdminTabAccessPolicy.isEntryAllowed(key, true, true, false, legacyGlobals, legacyOverrides),
                    "client entry must stay hidden in non-admin preview: " + key);
            assertTrue(AdminTabAccessPolicy.isEntryAllowed(key, true, false, false, legacyGlobals, legacyOverrides),
                    "client entry must stay visible for active admin: " + key);
        }
    }

    @Test
    void personalAndOwnerDefaultsAreAllowedForNonAdminsUnlessRevoked() {
        assertTrue(AdminTabAccessPolicy.defaultAllowed("open_skin_chooser"));
        assertTrue(AdminTabAccessPolicy.defaultAllowed("open_spells"));
        assertTrue(AdminTabAccessPolicy.defaultAllowed("gameplay_tips"));
        assertTrue(AdminTabAccessPolicy.defaultAllowed("preserve_expensive_gear"));
        assertTrue(AdminTabAccessPolicy.defaultAllowed("auto_accept_precious_foods"));

        // Non-admin with no server snapshot sees personal/owner tools.
        assertTrue(AdminTabAccessPolicy.isEntryAllowed("open_skin_chooser", false, false, false, null, null));
        assertTrue(AdminTabAccessPolicy.isEntryAllowed("gameplay_tips", false, false, false, null, null));
        assertTrue(AdminTabAccessPolicy.isEntryAllowed("preserve_expensive_gear", false, false, true, null, null));
        assertTrue(AdminTabAccessPolicy.isEntryAllowed("auto_accept_precious_foods", false, false, true, null, null));

        // Operator turning off open_skin_chooser globally or per-user blocks non-admin on both client and server.
        assertFalse(AdminTabAccessPolicy.isServerActionAllowed("open_skin_chooser", false, null, false));
        assertFalse(AdminTabAccessPolicy.isServerActionAllowed("open_skin_chooser", false, false, true));
        assertTrue(AdminTabAccessPolicy.isServerActionAllowed("open_skin_chooser", true, false, false));
        assertFalse(AdminTabAccessPolicy.isEntryAllowed(
                "open_skin_chooser", false, false, false, Map.of("open_skin_chooser", false), null));
        assertFalse(AdminTabAccessPolicy.isEntryAllowed(
                "open_skin_chooser", false, false, false, Map.of("open_skin_chooser", true),
                Map.of("open_skin_chooser", false)));

        // Per-player preference toggles remain visible even if a server global map does not mention them.
        assertTrue(AdminTabAccessPolicy.isEntryAllowed(
                "preserve_expensive_gear", false, false, true, Map.of("preserve_expensive_gear", false), null));
        assertTrue(AdminTabAccessPolicy.isEntryAllowed(
                "auto_accept_precious_foods", false, false, true, Map.of(), null));
    }

    @Test
    void delegableAdminKeysDefaultFalseAndRespectExplicitGrants() {
        for (String key : new String[]{"skin_policy_custom", "wizard_tome", "learning_manage",
                "recruit_manage", "recruit_reset", "village_anchor", "stage_debug"}) {
            assertFalse(AdminTabAccessPolicy.defaultAllowed(key), "should default false: " + key);
            assertFalse(AdminTabAccessPolicy.isServerActionAllowed(key, false, null, null), key);
            assertFalse(AdminTabAccessPolicy.isEntryAllowed(key, false, false, false, null, null), key);
            assertTrue(AdminTabAccessPolicy.isServerActionAllowed(key, false, true, false),
                    "explicit user grant should allow: " + key);
            assertTrue(AdminTabAccessPolicy.isEntryAllowed(key, false, false, false,
                    Map.of(key, false), Map.of(key, true)), "explicit user grant should show: " + key);
            // Preview as non-admin ignores the admin's own overrides and previews global defaults.
            assertFalse(AdminTabAccessPolicy.isEntryAllowed(key, true, true, false,
                    Map.of(key, false), Map.of(key, true)), "preview should use global default: " + key);
        }
    }

    @Test
    void blankAndUnknownKeysFailClosedForNonAdmins() {
        assertFalse(AdminTabAccessPolicy.isServerActionAllowed(null, false, true, true));
        assertFalse(AdminTabAccessPolicy.isServerActionAllowed("   ", false, true, true));
        assertFalse(AdminTabAccessPolicy.isServerActionAllowed("unknown_future_action", false, null, null));
        assertTrue(AdminTabAccessPolicy.isServerActionAllowed(null, true, false, false));

        assertFalse(AdminTabAccessPolicy.isEntryAllowed(null, false, false, false, Map.of(), Map.of()));
        assertFalse(AdminTabAccessPolicy.isEntryAllowed("", false, false, false, Map.of(), Map.of()));
    }

    @Test
    void companionsShortcutReplacesBotControlsForNonAdminsAndPreview() {
        assertTrue(AdminTabAccessPolicy.showCompanionsShortcut(false, false));
        assertTrue(AdminTabAccessPolicy.showCompanionsShortcut(true, true));
        assertFalse(AdminTabAccessPolicy.showCompanionsShortcut(true, false));
    }

    @Test
    void rosterBotControlsLinkRequiresManageModeAndAdmin() {
        assertTrue(AdminTabAccessPolicy.showBotControlsLinkInRoster(true, true));
        assertFalse(AdminTabAccessPolicy.showBotControlsLinkInRoster(false, true));
        assertFalse(AdminTabAccessPolicy.showBotControlsLinkInRoster(true, false));
        assertFalse(AdminTabAccessPolicy.showBotControlsLinkInRoster(false, false));
    }

    @Test
    void guideAdminButtonIsHiddenForNonAdmins() {
        assertFalse(AdminTabAccessPolicy.showGuideAdminButton(false, false, false));
        assertFalse(AdminTabAccessPolicy.showGuideAdminButton(true, true, false));
        assertTrue(AdminTabAccessPolicy.showGuideAdminButton(false, false, true));
        assertTrue(AdminTabAccessPolicy.showGuideAdminButton(true, true, true));
        assertFalse(AdminTabAccessPolicy.showGuideAdminButton(true, false, true));
    }

    @Test
    void dialogueEchoPrefixOnlyLabelsActiveAdminsAsAdmin() {
        assertEquals("You (Admin): ", AdminTabAccessPolicy.dialogueEchoPrefix(true, false));
        assertEquals("You: ", AdminTabAccessPolicy.dialogueEchoPrefix(true, true));
        assertEquals("You: ", AdminTabAccessPolicy.dialogueEchoPrefix(false, false));
    }

    @Test
    void snapshotRedactsOtherPlayersForNonAdmins() {
        Map<String, Map<String, Boolean>> allOverrides = Map.of(
                "uuid-self", Map.of("open_skin_chooser", false),
                "uuid-other", Map.of("wizard_tome", true)
        );
        Map<String, String> knownUsers = Map.of(
                "uuid-self", "PlayerA",
                "uuid-other", "PlayerB"
        );

        Map<String, Map<String, Boolean>> nonAdminOverrides =
                AdminTabAccessPolicy.filterUserOverridesForRecipient(false, "UUID-SELF", allOverrides);
        assertEquals(Map.of("uuid-self", Map.of("open_skin_chooser", false)), nonAdminOverrides);
        assertTrue(AdminTabAccessPolicy.filterKnownUsersForRecipient(false, knownUsers).isEmpty());

        Map<String, Map<String, Boolean>> noSelfOverrides =
                AdminTabAccessPolicy.filterUserOverridesForRecipient(false, "uuid-third", allOverrides);
        assertTrue(noSelfOverrides.isEmpty());

        assertEquals(allOverrides,
                AdminTabAccessPolicy.filterUserOverridesForRecipient(true, "uuid-self", allOverrides));
        assertEquals(knownUsers,
                AdminTabAccessPolicy.filterKnownUsersForRecipient(true, knownUsers));
    }

    @Test
    void myVoicesIsAPersonalEntryEveryPlayerSees() {
        String key = AdminTabAccessPolicy.MY_VOICES_KEY;
        assertFalse(AdminTabAccessPolicy.isServerAdminOnlyKey(key));
        assertFalse(AdminTabAccessPolicy.DEFAULT_PERMISSION_GLOBALS.containsKey(key),
                "nothing for an operator to grant, so it is not in the permissions screen");
        // Non-op guest, no synced permissions yet, and an operator's "off" override: still shown.
        assertTrue(AdminTabAccessPolicy.isEntryAllowed(key, false, false, true, null, null));
        assertTrue(AdminTabAccessPolicy.isEntryAllowed(key, false, false, true,
                Map.of(key, false), Map.of(key, false)));
        // Admin previewing as a non-admin sees it too.
        assertTrue(AdminTabAccessPolicy.isEntryAllowed(key, true, true, true, null, null));
    }
}

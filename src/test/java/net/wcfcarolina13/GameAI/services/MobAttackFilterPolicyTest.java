package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobAttackFilterPolicyTest {

    private static String readSource(String rel) throws IOException {
        return Files.readString(Path.of("src/main/java/net/wcfcarolina13/" + rel));
    }

    @Test
    void normalizesBareAndNamespacedMobIdsAndRejectsGarbage() {
        assertEquals("minecraft:creeper", MobAttackFilterPolicy.normalizeMobId("creeper"));
        assertEquals("minecraft:creeper", MobAttackFilterPolicy.normalizeMobId("  MINECRAFT:Creeper "));
        assertEquals("minecraft:zombified_piglin", MobAttackFilterPolicy.normalizeMobId("zombified_piglin"));
        assertEquals("alexsmobs:grizzly_bear", MobAttackFilterPolicy.normalizeMobId("AlexsMobs:Grizzly_Bear"));

        assertNull(MobAttackFilterPolicy.normalizeMobId(null));
        assertNull(MobAttackFilterPolicy.normalizeMobId(""));
        assertNull(MobAttackFilterPolicy.normalizeMobId("   "));
        assertNull(MobAttackFilterPolicy.normalizeMobId("minecraft:"));
        assertNull(MobAttackFilterPolicy.normalizeMobId(":creeper"));
        assertNull(MobAttackFilterPolicy.normalizeMobId("a:b:c"));
        assertNull(MobAttackFilterPolicy.normalizeMobId("minecraft:creeper;drop"));
        assertNull(MobAttackFilterPolicy.normalizeMobId("minecraft:bad space"));
        assertNull(MobAttackFilterPolicy.normalizeMobId("minecraft:" + "a".repeat(MobAttackFilterPolicy.MAX_MOB_ID_LEN)));
    }

    @Test
    void sanitizesDeduplicatesSortsAndCapsFilterList() {
        List<String> dirty = List.of("Zombie", "minecraft:creeper", "zombie", "", "bad id!", "enderman");
        assertEquals(List.of("minecraft:creeper", "minecraft:enderman", "minecraft:zombie"),
                MobAttackFilterPolicy.sanitizeFilterList(dirty));

        List<String> huge = new ArrayList<>();
        for (int i = 0; i < MobAttackFilterPolicy.MAX_FILTERED_MOBS + 50; i++) {
            huge.add("mod:mob_" + i);
        }
        assertEquals(MobAttackFilterPolicy.MAX_FILTERED_MOBS,
                MobAttackFilterPolicy.sanitizeFilterList(huge).size());
    }

    @Test
    void filteredMobIsNeverAttackedEvenWhenAttackNamedMobsIsOn() {
        Set<String> filtered = Set.of("minecraft:creeper", "minecraft:zombified_piglin");

        // Filtered mob: NEVER attackable regardless of custom name or attackNamedMobs toggle.
        assertFalse(MobAttackFilterPolicy.shouldAttack(false, false, "minecraft:creeper", filtered));
        assertFalse(MobAttackFilterPolicy.shouldAttack(false, true, "minecraft:creeper", filtered));
        assertFalse(MobAttackFilterPolicy.shouldAttack(true, false, "minecraft:creeper", filtered));
        assertFalse(MobAttackFilterPolicy.shouldAttack(true, true, "minecraft:creeper", filtered));
        assertFalse(MobAttackFilterPolicy.shouldAttack(false, true, "zombified_piglin", filtered));

        // Unfiltered mob: follows attackNamedMobs independently.
        assertTrue(MobAttackFilterPolicy.shouldAttack(false, false, "minecraft:zombie", filtered));
        assertTrue(MobAttackFilterPolicy.shouldAttack(false, true, "minecraft:zombie", filtered));
        assertFalse(MobAttackFilterPolicy.shouldAttack(true, false, "minecraft:zombie", filtered));
        assertTrue(MobAttackFilterPolicy.shouldAttack(true, true, "minecraft:zombie", filtered));
    }

    @Test
    void emptyFilterPreservesExistingAttackNamedMobsBehavior() {
        assertTrue(MobAttackFilterPolicy.shouldAttack(false, false, "minecraft:skeleton", Set.of()));
        assertFalse(MobAttackFilterPolicy.shouldAttack(true, false, "minecraft:skeleton", Set.of()));
        assertTrue(MobAttackFilterPolicy.shouldAttack(true, true, "minecraft:skeleton", Set.of()));
    }

    @Test
    void filteredMobDamageTriggersFleeSeparatelyFromNamedMobToggleAndNeverForPlayers() {
        Set<String> filtered = Set.of("minecraft:zombie", "minecraft:wolf");

        // Filtered mob hits bot -> flee regardless of custom name or attackNamedMobs
        assertTrue(MobAttackFilterPolicy.shouldFleeOnDamage(false, false, false, "minecraft:zombie", filtered));
        assertTrue(MobAttackFilterPolicy.shouldFleeOnDamage(false, false, true, "minecraft:zombie", filtered));
        assertTrue(MobAttackFilterPolicy.shouldFleeOnDamage(false, true, true, "minecraft:zombie", filtered));
        assertTrue(MobAttackFilterPolicy.shouldFleeOnDamage(false, false, true, "minecraft:wolf", filtered));

        // Unfiltered mob -> flee only when name-tagged and attackNamedMobs is OFF
        assertFalse(MobAttackFilterPolicy.shouldFleeOnDamage(false, false, false, "minecraft:skeleton", filtered));
        assertFalse(MobAttackFilterPolicy.shouldFleeOnDamage(false, false, true, "minecraft:skeleton", filtered));
        assertTrue(MobAttackFilterPolicy.shouldFleeOnDamage(false, true, false, "minecraft:skeleton", filtered));
        assertFalse(MobAttackFilterPolicy.shouldFleeOnDamage(false, true, true, "minecraft:skeleton", filtered));

        // Players never trigger mob-pacifism flee
        assertFalse(MobAttackFilterPolicy.shouldFleeOnDamage(true, false, false, "minecraft:player", Set.of("minecraft:player")));
        assertFalse(MobAttackFilterPolicy.shouldFleeOnDamage(true, true, false, "minecraft:player", filtered));
    }

    @Test
    void defaultCatalogHasUniqueCanonicalIdsAndMergesCustomIds() {
        assertFalse(MobAttackFilterPolicy.DEFAULT_CATALOG.isEmpty());
        Set<String> seen = new java.util.HashSet<>();
        for (MobAttackFilterPolicy.MobEntry entry : MobAttackFilterPolicy.DEFAULT_CATALOG) {
            assertEquals(entry.id(), MobAttackFilterPolicy.normalizeMobId(entry.id()),
                    "Catalog ID must be canonical: " + entry.id());
            assertTrue(seen.add(entry.id()), "Duplicate catalog ID: " + entry.id());
            assertNotNull(entry.label());
            assertFalse(entry.label().isBlank());
        }
        List<MobAttackFilterPolicy.MobEntry> merged = MobAttackFilterPolicy.mergedCatalog(
                List.of("minecraft:creeper", "mymod:frost_golem"));
        assertEquals(MobAttackFilterPolicy.DEFAULT_CATALOG.size() + 1, merged.size());
        MobAttackFilterPolicy.MobEntry custom = merged.get(merged.size() - 1);
        assertEquals("mymod:frost_golem", custom.id());
        assertEquals("Frost Golem", custom.label());
        assertEquals("Custom", custom.category());
    }

    @Test
    void combatDefenseFleeAndAccessGatesAreWired() throws IOException {
        String combatPolicy = readSource("GameAI/services/BotCombatPolicyService.java");
        assertTrue(combatPolicy.contains("MobAttackFilterPolicy.shouldAttack("));
        assertTrue(combatPolicy.contains("MobAttackFilterPolicy.shouldFleeOnDamage("));

        String actions = readSource("GameAI/BotActions.java");
        int atkIdx = actions.indexOf("public static void attackTarget(");
        assertTrue(atkIdx > 0 && actions.substring(atkIdx, atkIdx + 350).contains("BotCombatPolicyService.shouldBotAttack(target, bot)"),
                "BotActions.attackTarget must enforce BotCombatPolicyService.shouldBotAttack");

        String creeper = readSource("GameAI/services/BotCreeperDefenseService.java");
        assertTrue(creeper.contains("BotCombatPolicyService.shouldBotAttack(tracked, bot)"),
                "Creeper backoff knockback swing must respect per-mob attack filter");

        String mutualAid = readSource("GameAI/services/BotMutualAidService.java");
        int respIdx = mutualAid.indexOf("private static void respondToDefenseRequest(");
        assertTrue(respIdx > 0 && mutualAid.substring(respIdx, respIdx + 1200).contains("BotCombatPolicyService.shouldBotAttack(hostile, defender)"),
                "Mutual aid defense must reject filtered mobs before approaching");

        String hunt = readSource("GameAI/skills/impl/HuntSkill.java");
        assertTrue(hunt.contains("BotCombatPolicyService.shouldBotAttack(living, bot)"),
                "HuntSkill candidate filter must respect BotCombatPolicyService.shouldBotAttack");

        String frens = readSource("Frens.java");
        assertTrue(frens.contains("BotCombatPolicyService.shouldFleeFromAttacker(attacker, serverPlayer)"),
                "Damage hook must trigger flee for filtered and protected named mobs");
        assertTrue(frens.contains("MobAttackFilterNetworkManager.registerReceiversOnce()"));

        String handler = readSource("GameAI/BotEventHandler.java");
        int golemIdx = handler.indexOf("if (tickGolemFlee(bot, server))");
        int forcedIdx = handler.indexOf("BotFleeService.tickForcedFlee(bot, server, augmentedHostiles, mode)", golemIdx);
        int switchIdx = handler.indexOf("switch (mode) {", golemIdx);
        assertTrue(golemIdx > 0 && forcedIdx > golemIdx && switchIdx > forcedIdx,
                "tickForcedFlee must run before switch (mode) so FOLLOW/GUARD/PATROL/STAY bots flee filtered attackers");

        String net = readSource("network/MobAttackFilterNetworkManager.java");
        assertTrue(net.contains("BotAccessGate.permitsByName(player, botName, \"mob_attack_filter_read\")"));
        assertTrue(net.contains("BotAccessGate.permitsByName(player, botName, \"mob_attack_filter_save\")"));

        assertEquals(LanGuestAccessPolicy.SubcommandTier.OWNER_SCOPED,
                LanGuestAccessPolicy.SUBCOMMAND_TIERS.get("attack_filter"),
                "/bot attack_filter must be audited as OWNER_SCOPED");
    }
}

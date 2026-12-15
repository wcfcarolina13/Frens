package net.wcfcarolina13.GameAI.services;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure policy for the per-mob-type attack filter (separate from the global/per-bot
 * {@code attack_named_mobs} toggle).
 *
 * <p>Bradley's 2026-12-15 (item 166) ruling: a bot NEVER hits a mob whose entity type is on its
 * ignore filter (normal combat, self-defense, animal defense, mutual aid, guard/patrol/follow,
 * creeper knockback, hunting), and flees if attacked by a filtered mob.
 *
 * <p>No Minecraft imports so every rule is unit-tested as plain data.
 */
public final class MobAttackFilterPolicy {

    /** Hard cap on filtered mob IDs per bot to keep persisted JSON and packets bounded. */
    public static final int MAX_FILTERED_MOBS = 256;
    /** Max length of a single entity type identifier ({@code namespace:path}). */
    public static final int MAX_MOB_ID_LEN = 128;

    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern PATH_PATTERN = Pattern.compile("[a-z0-9_./-]+");

    /** One mob entry displayed in the UI catalog. */
    public record MobEntry(String id, String label, String category) {}

    /** Curated catalog of combat-relevant vanilla mobs (hostile, neutral, boss/special). */
    public static final List<MobEntry> DEFAULT_CATALOG = List.of(
            // Hostile — Overworld
            new MobEntry("minecraft:zombie", "Zombie", "Hostile"),
            new MobEntry("minecraft:skeleton", "Skeleton", "Hostile"),
            new MobEntry("minecraft:creeper", "Creeper", "Hostile"),
            new MobEntry("minecraft:spider", "Spider", "Hostile"),
            new MobEntry("minecraft:cave_spider", "Cave Spider", "Hostile"),
            new MobEntry("minecraft:witch", "Witch", "Hostile"),
            new MobEntry("minecraft:slime", "Slime", "Hostile"),
            new MobEntry("minecraft:phantom", "Phantom", "Hostile"),
            new MobEntry("minecraft:drowned", "Drowned", "Hostile"),
            new MobEntry("minecraft:husk", "Husk", "Hostile"),
            new MobEntry("minecraft:stray", "Stray", "Hostile"),
            new MobEntry("minecraft:bogged", "Bogged", "Hostile"),
            new MobEntry("minecraft:breeze", "Breeze", "Hostile"),
            new MobEntry("minecraft:creaking", "Creaking", "Hostile"),
            new MobEntry("minecraft:silverfish", "Silverfish", "Hostile"),
            new MobEntry("minecraft:zombie_villager", "Zombie Villager", "Hostile"),
            new MobEntry("minecraft:pillager", "Pillager", "Hostile"),
            new MobEntry("minecraft:vindicator", "Vindicator", "Hostile"),
            new MobEntry("minecraft:evoker", "Evoker", "Hostile"),
            new MobEntry("minecraft:ravager", "Ravager", "Hostile"),
            new MobEntry("minecraft:vex", "Vex", "Hostile"),
            new MobEntry("minecraft:guardian", "Guardian", "Hostile"),
            new MobEntry("minecraft:elder_guardian", "Elder Guardian", "Hostile"),
            new MobEntry("minecraft:warden", "Warden", "Hostile"),
            // Hostile — Nether & End
            new MobEntry("minecraft:blaze", "Blaze", "Hostile"),
            new MobEntry("minecraft:ghast", "Ghast", "Hostile"),
            new MobEntry("minecraft:magma_cube", "Magma Cube", "Hostile"),
            new MobEntry("minecraft:wither_skeleton", "Wither Skeleton", "Hostile"),
            new MobEntry("minecraft:piglin_brute", "Piglin Brute", "Hostile"),
            new MobEntry("minecraft:hoglin", "Hoglin", "Hostile"),
            new MobEntry("minecraft:zoglin", "Zoglin", "Hostile"),
            new MobEntry("minecraft:shulker", "Shulker", "Hostile"),
            new MobEntry("minecraft:endermite", "Endermite", "Hostile"),
            new MobEntry("minecraft:wither", "Wither", "Hostile"),
            new MobEntry("minecraft:ender_dragon", "Ender Dragon", "Hostile"),
            // Neutral & situational
            new MobEntry("minecraft:enderman", "Enderman", "Neutral"),
            new MobEntry("minecraft:zombified_piglin", "Zombified Piglin", "Neutral"),
            new MobEntry("minecraft:piglin", "Piglin", "Neutral"),
            new MobEntry("minecraft:iron_golem", "Iron Golem", "Neutral"),
            new MobEntry("minecraft:wolf", "Wolf", "Neutral"),
            new MobEntry("minecraft:bee", "Bee", "Neutral"),
            new MobEntry("minecraft:polar_bear", "Polar Bear", "Neutral"),
            new MobEntry("minecraft:llama", "Llama", "Neutral"),
            new MobEntry("minecraft:trader_llama", "Trader Llama", "Neutral"),
            new MobEntry("minecraft:panda", "Panda", "Neutral"),
            new MobEntry("minecraft:dolphin", "Dolphin", "Neutral"),
            new MobEntry("minecraft:goat", "Goat", "Neutral"),
            new MobEntry("minecraft:pufferfish", "Pufferfish", "Neutral")
    );

    private static final Map<String, MobEntry> CATALOG_BY_ID = buildCatalogIndex();

    private static Map<String, MobEntry> buildCatalogIndex() {
        Map<String, MobEntry> map = new LinkedHashMap<>();
        for (MobEntry e : DEFAULT_CATALOG) {
            map.put(e.id(), e);
        }
        return Collections.unmodifiableMap(map);
    }

    private MobAttackFilterPolicy() {}

    /**
     * Normalizes a raw entity type string into canonical {@code namespace:path} form (defaulting
     * bare names to {@code minecraft:<name>}), or returns {@code null} if invalid.
     */
    public static String normalizeMobId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || trimmed.length() > MAX_MOB_ID_LEN) return null;
        int colon = trimmed.indexOf(':');
        String namespace;
        String path;
        if (colon < 0) {
            namespace = "minecraft";
            path = trimmed;
        } else {
            if (trimmed.indexOf(':', colon + 1) >= 0) return null;
            namespace = trimmed.substring(0, colon);
            path = trimmed.substring(colon + 1);
        }
        if (namespace.isEmpty() || path.isEmpty()) return null;
        if (!NAMESPACE_PATTERN.matcher(namespace).matches()) return null;
        if (!PATH_PATTERN.matcher(path).matches()) return null;
        String combined = namespace + ":" + path;
        return combined.length() > MAX_MOB_ID_LEN ? null : combined;
    }

    /**
     * Normalizes, deduplicates, sorts, and bounds a collection of mob IDs. Invalid entries are
     * silently dropped.
     */
    public static List<String> sanitizeFilterList(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String item : raw) {
            String norm = normalizeMobId(item);
            if (norm != null) {
                unique.add(norm);
                if (unique.size() >= MAX_FILTERED_MOBS) {
                    break;
                }
            }
        }
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return Collections.unmodifiableList(sorted);
    }

    /** Returns {@code true} if {@code entityTypeId} is present in {@code filteredMobIds}. */
    public static boolean isFiltered(String entityTypeId, Set<String> filteredMobIds) {
        if (filteredMobIds == null || filteredMobIds.isEmpty()) {
            return false;
        }
        String norm = normalizeMobId(entityTypeId);
        return norm != null && filteredMobIds.contains(norm);
    }

    /**
     * Master combat attack gate combining the per-mob-type filter and the separate
     * {@code attack_named_mobs} toggle.
     *
     * <p>A mob whose type is filtered is NEVER attackable, even when {@code attackNamedMobs} is
     * {@code true}. Conversely, an unfiltered name-tagged mob is blocked only when
     * {@code attackNamedMobs} is {@code false}.
     */
    public static boolean shouldAttack(boolean hasCustomName,
                                       boolean attackNamedMobs,
                                       String entityTypeId,
                                       Set<String> filteredMobIds) {
        if (isFiltered(entityTypeId, filteredMobIds)) {
            return false;
        }
        if (hasCustomName && !attackNamedMobs) {
            return false;
        }
        return true;
    }

    /**
     * Whether damage from an entity should trigger pacifist flee instead of retaliation.
     *
     * <p>Player attackers are excluded. Any non-player mob whose type is filtered triggers flee
     * (even if {@code attackNamedMobs} is {@code true} and even if the mob is not name-tagged).
     * Any non-player name-tagged mob also triggers flee when {@code attackNamedMobs} is
     * {@code false}.
     */
    public static boolean shouldFleeOnDamage(boolean isPlayerAttacker,
                                             boolean hasCustomName,
                                             boolean attackNamedMobs,
                                             String entityTypeId,
                                             Set<String> filteredMobIds) {
        if (isPlayerAttacker) {
            return false;
        }
        if (isFiltered(entityTypeId, filteredMobIds)) {
            return true;
        }
        return hasCustomName && !attackNamedMobs;
    }

    /** Human-readable display label for a canonical or bare entity type ID. */
    public static String displayLabel(String mobId) {
        String norm = normalizeMobId(mobId);
        if (norm == null) return mobId == null ? "" : mobId;
        MobEntry entry = CATALOG_BY_ID.get(norm);
        if (entry != null) {
            return entry.label();
        }
        int colon = norm.indexOf(':');
        String path = colon >= 0 ? norm.substring(colon + 1) : norm;
        String[] parts = path.split("[_/.-]+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) sb.append(part.substring(1));
        }
        return sb.isEmpty() ? norm : sb.toString();
    }

    /**
     * Merges the default catalog with any extra/modded filtered IDs saved for this bot so custom
     * IDs added via {@code /bot attack_filter ignore <mod:mob>} remain visible and toggleable in
     * the UI.
     */
    public static List<MobEntry> mergedCatalog(Collection<String> filteredMobIds) {
        List<MobEntry> out = new ArrayList<>(DEFAULT_CATALOG);
        if (filteredMobIds != null && !filteredMobIds.isEmpty()) {
            for (String id : sanitizeFilterList(filteredMobIds)) {
                if (!CATALOG_BY_ID.containsKey(id)) {
                    out.add(new MobEntry(id, displayLabel(id), "Custom"));
                }
            }
        }
        return Collections.unmodifiableList(out);
    }
}

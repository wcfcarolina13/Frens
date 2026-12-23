package net.wcfcarolina13.GameAI.services;

import java.util.Locale;

/**
 * Pure side of the server-recipe check before a tool craft (C-recipe). The bot crafts tools from
 * a fixed ingredient table (head material plus sticks). A datapack can change a tool's recipe, so
 * before crafting, the grid the table assumes is matched against the server's real crafting
 * recipes: when it no longer makes that tool, the bot refuses instead of crafting from the old table.
 */
public final class ToolRecipeCheckPolicy {

    /** The server's answer for the table's grid. */
    public enum Lookup {
        /** The grid matches a crafting recipe whose result is the expected tool. */
        MAKES_TOOL,
        /** The grid matches a recipe for something else. */
        MAKES_OTHER,
        /** The grid matches no crafting recipe. */
        NO_MATCH,
        /** The server-thread lookup did not answer in time. */
        TIMED_OUT
    }

    private ToolRecipeCheckPolicy() {
    }

    /**
     * The vanilla 3x3 grid for a tool kind (AXE, SHOVEL, PICKAXE, HOE, SWORD), row by row:
     * {@code H} head material, {@code S} stick, {@code .} empty. Shaped recipes also match
     * mirrored, and the input is trimmed to its used area, so the position in the grid is free.
     */
    public static String layout(String kind) {
        return switch (kind.toUpperCase(Locale.ROOT)) {
            case "AXE" -> "HH.HS..S.";
            case "PICKAXE" -> "HHH.S..S.";
            case "SHOVEL" -> ".H..S..S.";
            case "HOE" -> "HH..S..S.";
            case "SWORD" -> ".H..H..S.";
            default -> throw new IllegalArgumentException("unknown tool kind " + kind);
        };
    }

    /**
     * True when the craft may go ahead. A timed-out lookup allows it: the check guards against a
     * changed recipe and a stalled server thread must not block every tool craft.
     */
    public static boolean allows(Lookup lookup) {
        return lookup == Lookup.MAKES_TOOL || lookup == Lookup.TIMED_OUT;
    }

    /**
     * The refusals of one craft request. "Stone" is three head items (cobblestone, deepslate,
     * blackstone) and a bare "pickaxe" tries every tier, so the check runs several times for one
     * request; the log gets one line for all of them.
     */
    public static final class Refusals {
        private final java.util.Map<String, java.util.Set<Lookup>> byTool = new java.util.LinkedHashMap<>();

        public void add(String toolId, Lookup lookup) {
            byTool.computeIfAbsent(toolId, k -> new java.util.LinkedHashSet<>()).add(lookup);
        }

        /** "minecraft:stone_pickaxe for Bob (NO_MATCH)", or empty when nothing was refused. */
        public java.util.Optional<String> summary(String botName) {
            if (byTool.isEmpty()) {
                return java.util.Optional.empty();
            }
            java.util.Set<Lookup> lookups = new java.util.LinkedHashSet<>();
            byTool.values().forEach(lookups::addAll);
            return java.util.Optional.of(String.join(", ", byTool.keySet()) + " for " + botName + " ("
                    + lookups.stream().map(Lookup::name).collect(java.util.stream.Collectors.joining(", ")) + ")");
        }
    }

    /** The bot's line when the server's recipe differs from the table. */
    public static String refusalLine(String toolLabel) {
        return "The " + toolLabel + " recipe here isn't the one I know, so I won't craft it.";
    }
}

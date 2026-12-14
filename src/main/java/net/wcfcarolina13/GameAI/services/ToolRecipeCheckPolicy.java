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

    /** The bot's line when the server's recipe differs from the table. */
    public static String refusalLine(String toolLabel) {
        return "The " + toolLabel + " recipe here isn't the one I know, so I won't craft it.";
    }
}

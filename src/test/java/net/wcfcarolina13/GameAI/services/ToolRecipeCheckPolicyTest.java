package net.wcfcarolina13.GameAI.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolRecipeCheckPolicyTest {

    private static long count(String layout, char c) {
        return layout.chars().filter(ch -> ch == c).count();
    }

    @Test
    void layoutsUseTheTableCounts() {
        // Head and stick counts must agree with CraftingHelper's table (headCountFor / stickCount).
        assertEquals(3, count(ToolRecipeCheckPolicy.layout("AXE"), 'H'));
        assertEquals(3, count(ToolRecipeCheckPolicy.layout("PICKAXE"), 'H'));
        assertEquals(1, count(ToolRecipeCheckPolicy.layout("SHOVEL"), 'H'));
        assertEquals(2, count(ToolRecipeCheckPolicy.layout("HOE"), 'H'));
        assertEquals(2, count(ToolRecipeCheckPolicy.layout("SWORD"), 'H'));
        assertEquals(1, count(ToolRecipeCheckPolicy.layout("SWORD"), 'S'));
        for (String k : new String[]{"AXE", "PICKAXE", "SHOVEL", "HOE"}) {
            assertEquals(2, count(ToolRecipeCheckPolicy.layout(k), 'S'), k);
            assertEquals(9, ToolRecipeCheckPolicy.layout(k).length(), k);
        }
        assertEquals("HHH.S..S.", ToolRecipeCheckPolicy.layout("pickaxe"));
    }

    @Test
    void unknownKindThrows() {
        assertThrows(IllegalArgumentException.class, () -> ToolRecipeCheckPolicy.layout("bow"));
    }

    @Test
    void onlyTheExpectedToolOrATimeoutAllowsTheCraft() {
        assertTrue(ToolRecipeCheckPolicy.allows(ToolRecipeCheckPolicy.Lookup.MAKES_TOOL));
        assertTrue(ToolRecipeCheckPolicy.allows(ToolRecipeCheckPolicy.Lookup.TIMED_OUT));
        // C-recipe: datapack puts an iron ingot in the stone pickaxe head, so 3 cobblestone + 2 sticks
        // match nothing.
        assertFalse(ToolRecipeCheckPolicy.allows(ToolRecipeCheckPolicy.Lookup.NO_MATCH));
        assertFalse(ToolRecipeCheckPolicy.allows(ToolRecipeCheckPolicy.Lookup.MAKES_OTHER));
    }

    @Test
    void refusalLineNamesTheTool() {
        assertEquals("The stone pickaxe recipe here isn't the one I know, so I won't craft it.",
                ToolRecipeCheckPolicy.refusalLine("stone pickaxe"));
    }
}

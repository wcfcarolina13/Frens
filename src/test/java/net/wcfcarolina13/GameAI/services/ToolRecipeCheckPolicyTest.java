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

    @Test
    void theRefusalIsLoggedPerRequestNotPerHeadMaterial() throws java.io.IOException {
        // "stone" is three head items (cobblestone, deepslate, blackstone), so one request logged 3 times.
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/net/wcfcarolina13/GameAI/services/CraftingHelper.java"));
        int check = net.wcfcarolina13.SourceText.at(src, "private static boolean serverRecipeMatchesTable(");
        String body = src.substring(check, net.wcfcarolina13.SourceText.at(src, "\n    }\n", check));
        assertFalse(body.contains("LOGGER.info(\"Recipe check: refused"),
                "the per-material check must not log the refusal itself");
        assertTrue(body.contains("refusals.add("), "it hands the refusal to the request");
        int request = net.wcfcarolina13.SourceText.at(src, "private static int craftToolForRequest(");
        String logs = src.substring(request, net.wcfcarolina13.SourceText.at(src, "\n    }\n", request));
        net.wcfcarolina13.SourceText.assertBefore(logs, "refusals.summary(", "LOGGER.info(\"Recipe check: refused");
    }

    @Test
    void oneRequestMakesOneRefusalLine() {
        ToolRecipeCheckPolicy.Refusals request = new ToolRecipeCheckPolicy.Refusals();
        assertTrue(request.summary("Bob").isEmpty(), "nothing refused, nothing logged");
        for (int head = 0; head < 3; head++) {
            request.add("minecraft:stone_pickaxe", ToolRecipeCheckPolicy.Lookup.NO_MATCH);
        }
        assertEquals("minecraft:stone_pickaxe for Bob (NO_MATCH)", request.summary("Bob").orElseThrow());
        request.add("minecraft:iron_pickaxe", ToolRecipeCheckPolicy.Lookup.MAKES_OTHER);
        assertEquals("minecraft:stone_pickaxe, minecraft:iron_pickaxe for Bob (NO_MATCH, MAKES_OTHER)",
                request.summary("Bob").orElseThrow());
        // The next request starts empty, so it logs its own line.
        assertTrue(new ToolRecipeCheckPolicy.Refusals().summary("Bob").isEmpty());
    }
}

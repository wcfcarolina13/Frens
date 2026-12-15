package net.wcfcarolina13.guide;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class GuideWikiExportTest {

    private static final Path WIKI = Path.of("docs/wiki");

    private static String normalise(String s) {
        return s.replace("\r\n", "\n").replaceAll("[ \t]+\n", "\n").strip();
    }

    /** The committed wiki pages must be exactly what the Guide data produces. */
    @Test
    void committedWikiMatchesTheGuide() throws IOException {
        Map<String, String> expected = GuideWikiExporter.render(GuideCatalog.loadBundled());
        for (Map.Entry<String, String> page : expected.entrySet()) {
            Path file = WIKI.resolve(page.getKey());
            assertTrue(Files.exists(file), "docs/wiki/" + page.getKey()
                    + " is missing. Run ./gradlew wikiExport and commit docs/wiki.");
            assertEquals(normalise(page.getValue()), normalise(Files.readString(file, StandardCharsets.UTF_8)),
                    "docs/wiki/" + page.getKey() + " is out of date. Run ./gradlew wikiExport and commit docs/wiki.");
        }
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(WIKI, GuideWikiExporter.PAGE_PREFIX + "*.md")) {
            for (Path p : pages) {
                assertTrue(expected.containsKey(p.getFileName().toString()),
                        "docs/wiki/" + p.getFileName() + " has no Guide category. Run ./gradlew wikiExport.");
            }
        }
    }

    /** Every generated page must be in the site navigation (mkdocs.yml), or it drops out of the sidebar. */
    @Test
    void siteNavigationListsEveryGuidePage() throws IOException {
        String mkdocs = Files.readString(Path.of("mkdocs.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        for (String page : GuideWikiExporter.render(GuideCatalog.loadBundled()).keySet()) {
            assertTrue(mkdocs.contains(": " + page + "\n"),
                    page + " is not in the nav of mkdocs.yml. Add it under In-game Guide.");
        }
    }

    @Test
    void stripsFormattingCodesFillsPlaceholdersAndNestsBullets() {
        GuideCatalog.Topic t = new GuideCatalog.Topic("x", "Core Actions", "§eGo§r", "Use {guideKey}",
                List.of("Top", "  • §fsub§r <count>"), "bot skill fish <count> {bot}",
                "UI-only", "", true, false);
        String page = GuideWikiExporter.render(List.of(t)).get("Guide-Core-Actions.md");
        assertNotNull(page);
        assertTrue(page.contains("## Go\n"), page);
        assertTrue(page.contains("Use ]"), page);
        assertTrue(page.contains("- Top\n  - sub &lt;count&gt;\n"), page);
        assertTrue(page.contains("`/bot skill fish <count> <bot>`"), page);
        assertTrue(page.contains("*Operators and the host only.*"), page);
        assertFalse(page.contains("§"), page);
    }

    @Test
    void anchorsFollowGithubRulesAndNumberRepeats() {
        Map<String, Integer> seen = new HashMap<>();
        assertEquals("bot-roster-spawn-bots", GuideWikiExporter.uniqueAnchor("Bot Roster (Spawn Bots…)", seen));
        assertEquals("stop", GuideWikiExporter.uniqueAnchor("Stop", seen));
        assertEquals("stop-1", GuideWikiExporter.uniqueAnchor("Stop", seen));
        assertEquals("Guide-Core-Actions.md", GuideWikiExporter.pageFileName("Core Actions"));
    }

    /** Committed wiki images under docs/wiki/img/ must match the bundled guide textures byte-for-byte. */
    @Test
    void committedWikiImagesMatchTheGuide() throws IOException {
        List<String> expectedFiles = GuideWikiExporter.referencedImages(GuideCatalog.loadBundled());
        Set<String> expectedSet = new HashSet<>(expectedFiles);
        Path imgDir = WIKI.resolve(GuideWikiExporter.IMAGE_DIR);

        for (String file : expectedFiles) {
            Path exported = imgDir.resolve(file);
            assertTrue(Files.exists(exported), "docs/wiki/img/" + file
                    + " is missing. Run ./gradlew wikiExport and commit docs/wiki.");
            byte[] expectedBytes = GuideCatalog.readBundledImageBytes(file);
            byte[] actualBytes = Files.readAllBytes(exported);
            assertArrayEquals(expectedBytes, actualBytes, "docs/wiki/img/" + file
                    + " is out of date. Run ./gradlew wikiExport and commit docs/wiki.");
        }

        if (Files.isDirectory(imgDir)) {
            try (DirectoryStream<Path> existing = Files.newDirectoryStream(imgDir, "*.png")) {
                for (Path p : existing) {
                    assertTrue(expectedSet.contains(p.getFileName().toString()),
                            "docs/wiki/img/" + p.getFileName() + " is not referenced by topics.json. Run ./gradlew wikiExport.");
                }
            }
        }
    }

    /** Every img/*.png reference in hand-written or generated wiki pages must resolve to a committed file. */
    @Test
    void wikiImageLinksAllResolve() throws IOException {
        Pattern imgRef = Pattern.compile("!\\[[^\\]]*\\]\\((img/[^)\\s]+)\\)");
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(WIKI, "*.md")) {
            for (Path page : pages) {
                String content = Files.readString(page, StandardCharsets.UTF_8);
                Matcher m = imgRef.matcher(content);
                while (m.find()) {
                    String rel = m.group(1);
                    assertTrue(Files.exists(WIKI.resolve(rel)),
                            page.getFileName() + " references missing image " + rel);
                }
            }
        }
    }

    @Test
    void rendersImagesUnderTopicCardAndExportsThemCleanly(@TempDir Path tmp) throws IOException {
        GuideCatalog.Topic withImages = new GuideCatalog.Topic(
                "demo", "Gathering", "Demo Card", "Short summary.",
                List.of("Step one."), "bot skill woodcut {bot}", "Inventory > Bases", "demo",
                false, false, "Try it.",
                List.of(new GuideCatalog.GuideImage("demo_step.png", "Shows [Home] for {bot}.")));
        String page = GuideWikiExporter.render(List.of(withImages)).get("Guide-Gathering.md");
        assertNotNull(page);
        assertTrue(page.contains("![Shows \\[Home\\] for &lt;bot&gt;.](img/demo_step.png)"), page);

        Path stale = tmp.resolve("img").resolve("old_unused.png");
        Files.createDirectories(stale.getParent());
        Files.write(stale, new byte[] {1, 2, 3});

        byte[] payload = new byte[] {9, 8, 7, 6};
        int written = GuideWikiExporter.writeImages(tmp, List.of(withImages), f -> payload);
        assertEquals(1, written);
        assertArrayEquals(payload, Files.readAllBytes(tmp.resolve("img/demo_step.png")));
        assertFalse(Files.exists(stale), "stale PNG should be cleaned up on export");
    }
}

package net.wcfcarolina13.guide;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class GuideCatalogTest {

    private static ByteArrayInputStream json(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] minimalPngHeader(int width, int height) {
        return new byte[] {
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D,
                'I', 'H', 'D', 'R',
                (byte) (width >>> 24), (byte) (width >>> 16), (byte) (width >>> 8), (byte) width,
                (byte) (height >>> 24), (byte) (height >>> 16), (byte) (height >>> 8), (byte) height
        };
    }

    @Test
    void bundledTopicsLoadWithUniqueIdsAndRequiredText() {
        List<GuideCatalog.Topic> topics = GuideCatalog.loadBundled();
        assertTrue(topics.size() >= 55, "expected the full Guide, got " + topics.size());
        Set<String> ids = new HashSet<>();
        for (GuideCatalog.Topic t : topics) {
            assertTrue(ids.add(t.id()), "duplicate id " + t.id());
            assertFalse(t.title().isBlank(), t.id());
            assertFalse(t.summary().isBlank(), t.id());
            assertFalse(t.details().isEmpty(), t.id());
        }
    }

    @Test
    void visibilityFlagsMatchTheOldScreenRules() {
        Set<String> admin = new HashSet<>();
        Set<String> questing = new HashSet<>();
        for (GuideCatalog.Topic t : GuideCatalog.loadBundled()) {
            if (t.adminOnly()) admin.add(t.id());
            if (t.questingOnly()) questing.add(t.id());
        }
        assertEquals(Set.of("modes_delegate", "modes_direct", "admin_worldmode_reset", "admin_move_id"), admin);
        assertEquals(Set.of("modes_quest", "modes_delegate", "admin_worldmode_reset"), questing);
    }

    @Test
    void resolveFillsBotAndGuideKeyEverywhereButTags() {
        GuideCatalog.Topic t = new GuideCatalog.Topic("x", "Basics", "Hi {bot}", "Press {guideKey}",
                List.of("Tell {bot}", "plain"), "bot stop {bot}", "Open Guide: {guideKey}", "{bot}",
                false, false);
        GuideCatalog.Topic r = t.resolve("\"Big Jake\"", "G");
        assertEquals("Hi \"Big Jake\"", r.title());
        assertEquals("Press G", r.summary());
        assertEquals(List.of("Tell \"Big Jake\"", "plain"), r.details());
        assertEquals("bot stop \"Big Jake\"", r.command());
        assertEquals("Open Guide: G", r.shortcuts());
        assertEquals("{bot}", r.tags());
    }

    @Test
    void parseRejectsDuplicateIdsAndMissingFields() {
        String dup = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"]},"
                + "{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(dup)));
        String noTitle = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"summary\":\"s\",\"details\":[]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(noTitle)));
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json("{}")));
    }

    @Test
    void optionalFieldsDefaultToEmptyAndFlagsToFalse() throws Exception {
        List<GuideCatalog.Topic> t = GuideCatalog.parse(json(
                "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"]}]}"));
        assertEquals("", t.get(0).command());
        assertEquals("", t.get(0).shortcuts());
        assertFalse(t.get(0).adminOnly());
        assertFalse(t.get(0).questingOnly());
        assertEquals("", t.get(0).answer());
        assertTrue(t.get(0).images().isEmpty());
    }

    @Test
    void imagesAreParsedResolvedAndValidated() throws Exception {
        List<GuideCatalog.Topic> t = GuideCatalog.parse(json(
                "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],"
                        + "\"images\":[{\"file\":\"demo_shot.png\",\"alt\":\"Shows {bot} using {guideKey}.\"}]}]}"));
        assertEquals(1, t.get(0).images().size());
        GuideCatalog.GuideImage img = t.get(0).images().get(0);
        assertEquals("demo_shot.png", img.file());
        assertEquals("assets/frens/textures/gui/guide/demo_shot.png", img.resourcePath());
        assertEquals("textures/gui/guide/demo_shot.png", img.texturePath());
        assertEquals("Shows Jake using ].", t.get(0).resolve("Jake", "]").images().get(0).alt());
    }

    @Test
    void parseRejectsInvalidImagesEntries() {
        String notArray = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],\"images\":\"x.png\"}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(notArray)));

        String missingAlt = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],\"images\":[{\"file\":\"ok.png\"}]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(missingAlt)));

        String badPath = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],\"images\":[{\"file\":\"../escape.png\",\"alt\":\"bad\"}]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(badPath)));

        String badExt = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],\"images\":[{\"file\":\"photo.jpg\",\"alt\":\"bad\"}]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(badExt)));

        String dupFile = "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\",\"details\":[\"d\"],\"images\":[{\"file\":\"a.png\",\"alt\":\"one\"},{\"file\":\"a.png\",\"alt\":\"two\"}]}]}";
        assertThrows(IllegalArgumentException.class, () -> GuideCatalog.parse(json(dupFile)));
    }

    @Test
    void readPngSizeParsesValidHeaderAndRejectsCorruptData() throws Exception {
        GuideCatalog.ImageSize size = GuideCatalog.readPngSize(new ByteArrayInputStream(minimalPngHeader(800, 450)));
        assertEquals(new GuideCatalog.ImageSize(800, 450), size);

        assertThrows(IOException.class, () -> GuideCatalog.readPngSize(new ByteArrayInputStream(new byte[] {1, 2, 3})));
        assertThrows(IOException.class, () -> GuideCatalog.readPngSize(new ByteArrayInputStream(new byte[24])));
        assertThrows(IOException.class, () -> GuideCatalog.readPngSize(new ByteArrayInputStream(minimalPngHeader(0, 100))));
    }

    @Test
    void everyBundledTopicImageExistsIsValidPngAndUnderSizeBudget() throws Exception {
        for (GuideCatalog.Topic t : GuideCatalog.loadBundled()) {
            for (GuideCatalog.GuideImage img : t.images()) {
                assertFalse(img.alt().contains("\u00A7"), t.id() + " image alt has formatting code");
                byte[] bytes = GuideCatalog.readBundledImageBytes(img.file());
                assertTrue(bytes.length > 0, img.file() + " is empty");
                assertTrue(bytes.length <= GuideCatalog.MAX_IMAGE_BYTES,
                        img.file() + " is " + bytes.length + " bytes (limit " + GuideCatalog.MAX_IMAGE_BYTES + ")");
                GuideCatalog.ImageSize size = GuideCatalog.readBundledImageSize(img.file());
                assertTrue(size.width() > 0 && size.height() > 0, img.file() + " invalid dimensions");
            }
        }
    }

    @Test
    void answerIsParsedAndResolved() throws Exception {
        List<GuideCatalog.Topic> t = GuideCatalog.parse(json(
                "{\"topics\":[{\"id\":\"a\",\"category\":\"c\",\"title\":\"t\",\"summary\":\"s\","
                        + "\"answer\":\"Type /bot stop {bot}.\",\"details\":[\"d\"]}]}"));
        assertEquals("Type /bot stop {bot}.", t.get(0).answer());
        assertEquals("Type /bot stop Jake.", t.get(0).resolve("Jake", "]").answer());
    }

    /** Frens speak these in chat: short, plain, no Minecraft formatting codes. */
    @Test
    void everyBundledTopicHasAShortPlainAnswer() {
        for (GuideCatalog.Topic t : GuideCatalog.loadBundled()) {
            String a = t.answer();
            assertFalse(a.isBlank(), t.id() + " has no answer");
            assertFalse(a.contains("\u00A7"), t.id() + " answer has a formatting code");
            assertTrue(a.length() <= 300, t.id() + " answer is " + a.length() + " chars");
            int sentences = a.split("[.!?](\\s|$)").length;
            assertTrue(sentences <= 3, t.id() + " answer has " + sentences + " sentences");
        }
    }
}

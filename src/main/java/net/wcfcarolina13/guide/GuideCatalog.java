package net.wcfcarolina13.guide;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Guide's topics, loaded from {@code assets/frens/guide/topics.json}.
 *
 * <p>One file feeds the in-game Guide ({@code BotGuideScreen}) and the wiki pages in
 * {@code docs/wiki} ({@link GuideWikiExporter}), so the two can't drift apart. No Minecraft
 * types here, so it is unit-tested directly.
 */
public final class GuideCatalog {

    public static final String RESOURCE_PATH = "assets/frens/guide/topics.json";
    public static final String IMAGE_RESOURCE_DIR = "assets/frens/textures/gui/guide/";
    public static final String IMAGE_TEXTURE_PREFIX = "textures/gui/guide/";
    public static final int MAX_IMAGE_BYTES = 300 * 1024;
    public static final String BOT_PLACEHOLDER = "{bot}";
    public static final String GUIDE_KEY_PLACEHOLDER = "{guideKey}";

    private static final Pattern SAFE_IMAGE_FILE = Pattern.compile("^[a-z0-9][a-z0-9._-]*\\.png$");
    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile List<Topic> cached;

    private GuideCatalog() {}

    /**
     * One screenshot attached to a Guide card.
     *
     * @param file PNG file name under {@code assets/frens/textures/gui/guide/}
     * @param alt  plain-text description shown as a hover tooltip in game and alt text on the wiki
     */
    public record GuideImage(String file, String alt) {

        public GuideImage {
            if (!isSafeImageFileName(file)) {
                throw new IllegalArgumentException("Invalid guide image file name: " + file);
            }
            if (alt == null || alt.isBlank()) {
                throw new IllegalArgumentException("Guide image " + file + " is missing \"alt\"");
            }
        }

        /** Classpath resource path, e.g. {@code assets/frens/textures/gui/guide/example.png}. */
        public String resourcePath() {
            return IMAGE_RESOURCE_DIR + file;
        }

        /** Texture path under the {@code frens} namespace, e.g. {@code textures/gui/guide/example.png}. */
        public String texturePath() {
            return IMAGE_TEXTURE_PREFIX + file;
        }
    }

    /** Pixel dimensions read from a PNG header. */
    public record ImageSize(int width, int height) {

        public ImageSize {
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException("Image size must be positive: " + width + "x" + height);
            }
        }
    }

    /**
     * One Guide card.
     *
     * @param adminOnly    hidden from players who are not an operator or the host
     * @param questingOnly hidden while Questing world mode is off
     * @param answer       what a fren says when asked how to use this: one to three plain
     *                     sentences in the fren's own voice, no formatting codes; "" when the
     *                     topic has none
     * @param images       optional cropped, annotated screenshots for this card
     */
    public record Topic(String id,
                        String category,
                        String title,
                        String summary,
                        List<String> details,
                        String command,
                        String shortcuts,
                        String tags,
                        boolean adminOnly,
                        boolean questingOnly,
                        String answer,
                        List<GuideImage> images) {

        public Topic {
            details = List.copyOf(details);
            answer = answer == null ? "" : answer;
            images = images == null ? List.of() : List.copyOf(images);
        }

        /** A topic without a spoken answer or images. */
        public Topic(String id, String category, String title, String summary, List<String> details,
                     String command, String shortcuts, String tags, boolean adminOnly, boolean questingOnly) {
            this(id, category, title, summary, details, command, shortcuts, tags, adminOnly, questingOnly, "", List.of());
        }

        /** A topic without images. */
        public Topic(String id, String category, String title, String summary, List<String> details,
                     String command, String shortcuts, String tags, boolean adminOnly, boolean questingOnly,
                     String answer) {
            this(id, category, title, summary, details, command, shortcuts, tags, adminOnly, questingOnly, answer, List.of());
        }

        /** Fills in the placeholders for display in game. */
        public Topic resolve(String bot, String guideKey) {
            List<String> resolvedDetails = new ArrayList<>(details.size());
            for (String line : details) {
                resolvedDetails.add(fill(line, bot, guideKey));
            }
            List<GuideImage> resolvedImages;
            if (images.isEmpty()) {
                resolvedImages = List.of();
            } else {
                resolvedImages = new ArrayList<>(images.size());
                for (GuideImage image : images) {
                    resolvedImages.add(new GuideImage(image.file(), fill(image.alt(), bot, guideKey)));
                }
            }
            return new Topic(id, category, fill(title, bot, guideKey), fill(summary, bot, guideKey),
                    resolvedDetails, fill(command, bot, guideKey), fill(shortcuts, bot, guideKey),
                    tags, adminOnly, questingOnly, fill(answer, bot, guideKey), resolvedImages);
        }
    }

    /** The bundled topics, in file order (the Guide groups categories in first-seen order). */
    public static List<Topic> topics() {
        List<Topic> local = cached;
        if (local == null) {
            synchronized (GuideCatalog.class) {
                local = cached;
                if (local == null) {
                    local = loadBundled();
                    cached = local;
                }
            }
        }
        return local;
    }

    static List<Topic> loadBundled() {
        try (InputStream in = GuideCatalog.class.getClassLoader().getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                throw new IllegalStateException("Missing guide resource " + RESOURCE_PATH);
            }
            return parse(in);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + RESOURCE_PATH, e);
        }
    }

    /** Parses and validates a topics file. Throws on a missing field or a duplicate id. */
    public static List<Topic> parse(InputStream in) throws IOException {
        JsonNode root = MAPPER.readTree(in);
        JsonNode array = root == null ? null : root.get("topics");
        if (array == null || !array.isArray()) {
            throw new IllegalArgumentException("Guide file has no \"topics\" array");
        }
        List<Topic> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode node : array) {
            String id = requiredText(node, "id", null);
            if (!ids.add(id)) {
                throw new IllegalArgumentException("Duplicate guide topic id: " + id);
            }
            JsonNode detailsNode = node.get("details");
            if (detailsNode == null || !detailsNode.isArray()) {
                throw new IllegalArgumentException("Guide topic " + id + " has no details array");
            }
            List<String> details = new ArrayList<>();
            for (JsonNode line : detailsNode) {
                details.add(line.asText());
            }
            List<GuideImage> images = parseImages(node.get("images"), id);
            out.add(new Topic(
                    id,
                    requiredText(node, "category", id),
                    requiredText(node, "title", id),
                    requiredText(node, "summary", id),
                    details,
                    optionalText(node, "command"),
                    optionalText(node, "shortcuts"),
                    optionalText(node, "tags"),
                    node.path("adminOnly").asBoolean(false),
                    node.path("questingOnly").asBoolean(false),
                    optionalText(node, "answer"),
                    images));
        }
        return List.copyOf(out);
    }

    /** True for a plain lowercase PNG file name safe for both Minecraft resource IDs and wiki paths. */
    public static boolean isSafeImageFileName(String file) {
        return file != null && !file.contains("..") && SAFE_IMAGE_FILE.matcher(file).matches();
    }

    /** Reads the pixel width and height from a PNG stream's IHDR chunk without loading AWT. */
    public static ImageSize readPngSize(InputStream in) throws IOException {
        byte[] header = in.readNBytes(24);
        if (header.length < 24) {
            throw new IOException("Truncated PNG header (" + header.length + " bytes)");
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (header[i] != PNG_SIGNATURE[i]) {
                throw new IOException("Not a valid PNG file");
            }
        }
        if (header[12] != 'I' || header[13] != 'H' || header[14] != 'D' || header[15] != 'R') {
            throw new IOException("PNG missing IHDR header chunk");
        }
        int width = ((header[16] & 0xFF) << 24)
                | ((header[17] & 0xFF) << 16)
                | ((header[18] & 0xFF) << 8)
                | (header[19] & 0xFF);
        int height = ((header[20] & 0xFF) << 24)
                | ((header[21] & 0xFF) << 16)
                | ((header[22] & 0xFF) << 8)
                | (header[23] & 0xFF);
        if (width <= 0 || height <= 0) {
            throw new IOException("Invalid PNG dimensions: " + width + "x" + height);
        }
        return new ImageSize(width, height);
    }

    /** Reads the raw bytes of a bundled guide image from {@value #IMAGE_RESOURCE_DIR}. */
    public static byte[] readBundledImageBytes(String file) throws IOException {
        if (!isSafeImageFileName(file)) {
            throw new IllegalArgumentException("Invalid guide image file name: " + file);
        }
        String path = IMAGE_RESOURCE_DIR + file;
        try (InputStream in = GuideCatalog.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Missing guide image resource " + path);
            }
            return in.readAllBytes();
        }
    }

    /** Reads the pixel dimensions of a bundled guide image from {@value #IMAGE_RESOURCE_DIR}. */
    public static ImageSize readBundledImageSize(String file) throws IOException {
        if (!isSafeImageFileName(file)) {
            throw new IllegalArgumentException("Invalid guide image file name: " + file);
        }
        String path = IMAGE_RESOURCE_DIR + file;
        try (InputStream in = GuideCatalog.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Missing guide image resource " + path);
            }
            return readPngSize(in);
        }
    }

    private static List<GuideImage> parseImages(JsonNode imagesNode, String id) {
        if (imagesNode == null || imagesNode.isNull()) {
            return List.of();
        }
        if (!imagesNode.isArray()) {
            throw new IllegalArgumentException("Guide topic " + id + " \"images\" must be an array");
        }
        List<GuideImage> images = new ArrayList<>();
        Set<String> seenFiles = new HashSet<>();
        for (JsonNode imgNode : imagesNode) {
            if (imgNode == null || !imgNode.isObject()) {
                throw new IllegalArgumentException("Guide topic " + id + " has non-object entry in \"images\"");
            }
            String file = requiredText(imgNode, "file", id);
            String alt = requiredText(imgNode, "alt", id);
            if (!seenFiles.add(file)) {
                throw new IllegalArgumentException("Guide topic " + id + " lists duplicate image: " + file);
            }
            images.add(new GuideImage(file, alt));
        }
        return List.copyOf(images);
    }

    static String fill(String text, String bot, String guideKey) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return text.replace(BOT_PLACEHOLDER, bot).replace(GUIDE_KEY_PLACEHOLDER, guideKey);
    }

    private static String requiredText(JsonNode node, String field, String id) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("Guide topic " + (id == null ? "?" : id)
                    + " is missing \"" + field + "\"");
        }
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
    }
}

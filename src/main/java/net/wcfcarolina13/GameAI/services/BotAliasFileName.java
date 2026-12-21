package net.wcfcarolina13.GameAI.services;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** A bot's name as it appears in its file names ({@code <name>_<uuid>.nbt}). No Minecraft imports. */
public final class BotAliasFileName {
    private static final Pattern UNSAFE = Pattern.compile("[^a-z0-9-_]+");

    private BotAliasFileName() {}

    public static String sanitize(String value) {
        if (value == null) {
            return "unknown";
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .trim()
                .toLowerCase();
        String sanitized = UNSAFE.matcher(normalized).replaceAll("_");
        return sanitized.isBlank() ? "unknown" : sanitized;
    }
}

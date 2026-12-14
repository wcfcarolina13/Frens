package net.wcfcarolina13.GameAI.services;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Pure file persistence for per-world first-time how-to tip receipts.
 *
 * <p>Stored inside the world's save root at {@value #FILE_RELATIVE}, one player UUID per line,
 * written atomically through {@link AtomicStoreWriter}. No Minecraft imports so restart
 * persistence and per-world isolation are unit-tested directly under JUnit.
 */
public final class FirstTimeHowToTipStore {

    public static final String FILE_RELATIVE = "frens/first-time-howto-tip-seen.txt";

    private FirstTimeHowToTipStore() {
    }

    /** Reads previously recorded player UUIDs from {@code file}. Tolerates missing or malformed lines. */
    public static Set<UUID> loadSeen(Path file) throws IOException {
        Set<UUID> seen = new HashSet<>();
        if (file == null || !Files.exists(file)) {
            return seen;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line == null) {
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                seen.add(UUID.fromString(trimmed));
            } catch (IllegalArgumentException ignored) {
                // Ignore corrupt/partial lines rather than losing valid receipts.
            }
        }
        return seen;
    }

    /** Atomically writes the sorted set of seen player UUIDs to {@code file}. */
    public static void saveSeen(Path file, Set<UUID> seen) throws IOException {
        if (file == null) {
            return;
        }
        List<String> lines = seen == null
                ? List.of()
                : seen.stream().filter(id -> id != null).map(UUID::toString).sorted().toList();
        String content = lines.isEmpty() ? "" : (String.join("\n", lines) + "\n");
        AtomicStoreWriter.writeString(file, content);
        StoreFileModePolicy.restrictToOwner(file);
    }
}

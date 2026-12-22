package net.wcfcarolina13.GameAI.services.idmove;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.wcfcarolina13.GameAI.services.AtomicStoreWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What the last starts did with the waiting ID changes, until an admin has been told. Kept in the world folder, so a
 * restart before an admin joins does not lose it.
 */
public final class FrenIdMoveNotes {
    /** A server that restarts daily with no admin around must not pile these up. The newest are kept. */
    static final int MAX = 20;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;

    public FrenIdMoveNotes(Path world) {
        this.file = world.resolve("frens/id-migration/notes.json");
    }

    public List<String> waiting() throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            String[] saved = GSON.fromJson(Files.readString(file), String[].class);
            return saved == null ? List.of() : java.util.Arrays.stream(saved).filter(java.util.Objects::nonNull).toList();
        } catch (JsonParseException e) {
            throw new IOException(file + " could not be read: " + e.getMessage(), e);
        }
    }

    /** Adds what this start did. A note that repeats an older one takes its place. */
    public List<String> add(List<String> notes) throws IOException {
        List<String> all;
        try {
            all = new ArrayList<>(waiting());
        } catch (IOException damaged) {
            all = new ArrayList<>();
        }
        all.removeAll(notes);
        all.addAll(notes);
        all = new ArrayList<>(all.subList(Math.max(0, all.size() - MAX), all.size()));
        if (!notes.isEmpty()) {
            AtomicStoreWriter.writeString(file, GSON.toJson(all));
        }
        return all;
    }

    public void told() throws IOException {
        Files.deleteIfExists(file);
    }
}

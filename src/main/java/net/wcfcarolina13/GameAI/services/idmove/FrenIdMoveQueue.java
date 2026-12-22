package net.wcfcarolina13.GameAI.services.idmove;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.wcfcarolina13.GameAI.services.AtomicStoreWriter;
import net.wcfcarolina13.GameAI.services.BotAliasFileName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The confirmed moves and undos waiting for the next start of their world, one file per fren in
 * {@code <world>/frens/id-migration}. Pure {@code java.nio}.
 */
public final class FrenIdMoveQueue {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public enum Kind { MOVE, UNDO }

    public static final class Pending {
        public Kind kind;
        public String alias;
        /** The ID the fren has now. */
        public String fromId;
        /** The ID it gets. */
        public String toId;
        public long queuedAtMs;
        public String queuedBy;
        /** Undo only: the backup folder of the move, by name. */
        public String moveBackup;
        /** The backup folder of the try in progress, by name. Set just before it starts. */
        public String backup;
        /** Why the last start did not carry it out. */
        public String lastProblem;
    }

    private final Path dir;

    public FrenIdMoveQueue(Path world) {
        this.dir = world.resolve("frens/id-migration");
    }

    /** Where the waiting change of this fren is kept. */
    public static String fileName(String alias) {
        // The hash keeps "New.Bot" and "New_Bot" apart, which have the same name once sanitized.
        return "pending-" + BotAliasFileName.sanitize(alias) + "-"
                + Integer.toHexString(alias.toLowerCase(Locale.ROOT).hashCode()) + ".json";
    }

    private Path file(String alias) {
        return dir.resolve(fileName(alias));
    }

    public Pending get(String alias) throws IOException {
        Path file = file(alias);
        return Files.isRegularFile(file) ? read(file) : null;
    }

    /** A waiting change that can't be read. The file's name still tells which fren it is about. */
    public static final class Damaged extends IOException {
        private final Path file;

        Damaged(Path file, IOException cause) {
            super(cause.getMessage(), cause);
            this.file = file;
        }

        public Path file() {
            return file;
        }
    }

    /** The ones of {@code aliases} whose waiting change is kept in {@code file}. */
    public List<String> aliasesOf(Path file, java.util.Collection<String> aliases) {
        return aliases.stream().filter(alias -> file(alias).getFileName().equals(file.getFileName())).toList();
    }

    /** Everything waiting. A file that can't be read goes to {@code unreadable} and does not hide the others. */
    public List<Pending> all(Consumer<Damaged> unreadable) throws IOException {
        List<Pending> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path file : files.filter(f -> f.getFileName().toString().matches("pending-.*\\.json")).sorted().toList()) {
                    try {
                        out.add(read(file));
                    } catch (IOException e) {
                        unreadable.accept(new Damaged(file, e));
                    }
                }
            }
        }
        return out;
    }

    public void put(Pending pending) throws IOException {
        AtomicStoreWriter.writeString(file(pending.alias), GSON.toJson(pending));
    }

    public void remove(String alias) throws IOException {
        Files.deleteIfExists(file(alias));
    }

    private static Pending read(Path file) throws IOException {
        try {
            Pending p = GSON.fromJson(Files.readString(file), Pending.class);
            if (p == null || p.kind == null || p.alias == null || p.fromId == null || p.toId == null) {
                throw new IOException(file + " is incomplete");
            }
            java.util.UUID.fromString(p.fromId);
            java.util.UUID.fromString(p.toId);
            return p;
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException(file + " could not be read: " + e.getMessage(), e);
        }
    }
}

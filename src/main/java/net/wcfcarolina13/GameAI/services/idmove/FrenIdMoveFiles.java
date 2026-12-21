package net.wcfcarolina13.GameAI.services.idmove;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.wcfcarolina13.GameAI.services.AtomicStoreWriter;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdRewriteRules.Edit;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdRewriteRules.Ids;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The files of a fren ID move and of its undo: works out the changes, backs up every file first,
 * writes them, and puts everything back if a step fails. No Minecraft types, so it is tested on
 * temporary folders.
 *
 * <p>Backups never go inside {@code playerdata/frens/inventories} or {@code frens/souls/v1}: an
 * online-mode server takes a fren's ID from what it finds there.
 */
public final class FrenIdMoveFiles {
    static final String MANIFEST = "manifest.json";
    static final String UNDONE = "undone.txt";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Whose file it is: this fren's alone, or one that other frens or worlds are saved in too. */
    public enum Ownership { FREN_ONLY, SHARED }

    /** Rewrites the ID tag in an inventory snapshot; null when the file can't be read as one. */
    public interface SnapshotTag {
        byte[] withId(byte[] snapshot, String id);
    }

    /** {@code world}: the save folder. {@code config}: {@code config/frens}. */
    public record Place(Path world, Path config, String worldKey, SnapshotTag snapshotTag) {}

    /**
     * One file to change. {@code from} is null for a file put back from a backup, {@code to} is null
     * for a file that goes away, and both are the same for an edit in place.
     */
    public record Change(Ownership ownership, Path from, Path to, byte[] content, Map<String, Integer> fields) {}

    /** One line of the manifest. Paths are relative to {@code root}, which is {@code world} or {@code config}. */
    public static final class Entry {
        String root;
        String ownership;
        String from;
        String to;
        String backup;
        String sha256;
        Map<String, Integer> fields;
    }

    /** What a move or an undo did, next to its backups. */
    public static final class Manifest {
        int version = 1;
        String kind;
        String alias;
        String oldId;
        String newId;
        String worldKey;
        long atMs;
        List<Entry> files = new ArrayList<>();

        public String oldId() {
            return oldId;
        }

        public String newId() {
            return newId;
        }

        public long atMs() {
            return atMs;
        }
    }

    public record SavedMove(Path dir, Manifest manifest) {}

    private final Place place;

    public FrenIdMoveFiles(Place place) {
        this.place = place;
    }

    // ── What to change ──────────────────────────────────────────────────

    /** Moves the fren's own files to the new ID and switches the ID in the shared ones. */
    public List<Change> planMove(String alias, String oldId, String newId) throws IOException {
        List<Change> out = new ArrayList<>();
        Ids ids = new Ids(oldId, newId);
        for (Path from : snapshots(alias, oldId)) {
            String name = from.getFileName().toString();
            Path to = from.resolveSibling(name.substring(0, prefix(alias).length()) + newId
                    + name.substring(prefix(alias).length() + oldId.length()));
            byte[] raw = Files.readAllBytes(from);
            byte[] tagged = place.snapshotTag().withId(raw, newId);
            out.add(new Change(Ownership.FREN_ONLY, from, to, tagged == null ? raw : tagged,
                    tagged == null ? Map.of("file name", 1) : Map.of("file name", 1, "Uuid", 1)));
        }
        Path own = soul(oldId);
        for (Path from : filesUnder(own)) {
            byte[] raw = Files.readAllBytes(from);
            Edit edit = soulFile(own.relativize(from), raw, ids);
            Map<String, Integer> fields = new HashMap<>(edit == null ? Map.of() : edit.fields());
            fields.put("folder name", 1);
            out.add(new Change(Ownership.FREN_ONLY, from, soul(newId).resolve(own.relativize(from)),
                    edit == null || !edit.changed() ? raw : utf8(edit.text()), fields));
        }
        addShared(out, alias, ids, own);
        return out;
    }

    /**
     * Puts the fren's own files back from the move's backup, in place of the ones it has now, and
     * switches the ID back in the shared files, which keep everything else saved since.
     */
    public List<Change> planUndo(SavedMove move) throws IOException {
        Manifest m = move.manifest();
        List<Change> out = new ArrayList<>();
        for (Path now : snapshots(m.alias, m.newId)) {
            out.add(new Change(Ownership.FREN_ONLY, now, null, null, Map.of()));
        }
        for (Path now : filesUnder(soul(m.newId))) {
            out.add(new Change(Ownership.FREN_ONLY, now, null, null, Map.of()));
        }
        for (Entry e : m.files) {
            if (!Ownership.FREN_ONLY.name().equals(e.ownership)) {
                continue;
            }
            byte[] saved = Files.readAllBytes(inside(move.dir(), e.backup));
            if (!sha256(saved).equals(e.sha256)) {
                throw new IOException("the backup of " + e.from + " has changed since the move");
            }
            out.add(new Change(Ownership.FREN_ONLY, null, inside(root(e.root), e.from), saved, Map.of("restored", 1)));
        }
        addShared(out, m.alias, new Ids(m.newId, m.oldId), soul(m.newId));
        return out;
    }

    private void addShared(List<Change> out, String alias, Ids ids, Path ownSoul) throws IOException {
        Path souls = place.world().resolve("frens/souls/v1");
        for (Path file : filesUnder(souls)) {
            // Folders directly under conversations/ are named after players: frens never open a
            // direct chat with each other. They stay where they are.
            if (!file.startsWith(ownSoul) && souls.relativize(file).getNameCount() > 1) {
                Path inFolder = souls.relativize(file);
                addEdit(out, file, soulFile(inFolder.subpath(1, inFolder.getNameCount()), Files.readAllBytes(file), ids));
            }
        }
        for (Path file : filesUnder(place.world().resolve("frens/party/v1"))) {
            if (file.getFileName().toString().endsWith(".jsonl")) {
                addEdit(out, file, FrenIdRewriteRules.conversation(Files.readString(file), ids));
            }
        }
        String world = place.worldKey();
        addConfig(out, "bot_death_state.json", text -> FrenIdRewriteRules.deathRecords(text, ids, alias, world));
        addConfig(out, "fishing_sessions.json", text -> FrenIdRewriteRules.sessions(text, ids, world));
        addConfig(out, "hunt_sessions.json", text -> FrenIdRewriteRules.sessions(text, ids, world));
        addConfig(out, "pending_travels.json", text -> FrenIdRewriteRules.travels(text, ids, world));
        addConfig(out, "bot_home_data.json", text -> FrenIdRewriteRules.homes(text, ids, world));
    }

    private void addConfig(List<Change> out, String name, Function<String, Edit> rule) throws IOException {
        Path file = place.config().resolve(name);
        if (Files.isRegularFile(file)) {
            try {
                addEdit(out, file, rule.apply(Files.readString(file)));
            } catch (JsonParseException e) {
                throw new IOException(name + " could not be read: " + e.getMessage(), e);
            }
        }
    }

    private static void addEdit(List<Change> out, Path file, Edit edit) {
        if (edit != null && edit.changed()) {
            out.add(new Change(Ownership.SHARED, file, file, utf8(edit.text()), edit.fields()));
        }
    }

    /** The rule for a file at this path inside a memory folder; null when it holds no fren's ID. */
    private static Edit soulFile(Path inFolder, byte[] raw, Ids ids) throws IOException {
        String name = inFolder.toString().replace('\\', '/');
        String text = new String(raw, StandardCharsets.UTF_8);
        try {
            return switch (name) {
                case "soul.json" -> FrenIdRewriteRules.soulState(text, ids);
                case "mind.json" -> FrenIdRewriteRules.mind(text, ids);
                case "events.jsonl" -> FrenIdRewriteRules.events(text, ids);
                default -> name.startsWith("conversations/") && name.endsWith(".jsonl")
                        ? FrenIdRewriteRules.conversation(text, ids) : null;
            };
        } catch (JsonParseException e) {
            throw new IOException(name + " in a memory folder could not be read: " + e.getMessage(), e);
        }
    }

    // ── What is there ───────────────────────────────────────────────────

    /**
     * This fren's snapshots under this ID, with their {@code .bak}. The name is matched whole: "bob"
     * is also the start of "bob_smith". The old mod's folder counts, because a missing snapshot is
     * copied from it again.
     */
    public List<Path> snapshots(String alias, String id) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String mod : List.of("frens", "ai-player")) {
            Path dir = place.world().resolve("playerdata").resolve(mod).resolve("inventories");
            for (Path file : list(dir)) {
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                String stem = prefix(alias) + id.toLowerCase(Locale.ROOT) + ".nbt";
                if (Files.isRegularFile(file) && (name.equals(stem) || name.equals(stem + ".bak"))) {
                    out.add(file);
                }
            }
        }
        return out;
    }

    public Path soul(String id) {
        return place.world().resolve("frens/souls/v1").resolve(id);
    }

    /** The files vanilla keeps for this ID. They stay with the player's account, whoever wrote them last. */
    public List<Path> playerFiles(String id) {
        return Stream.of("playerdata/" + id + ".dat", "playerdata/" + id + ".dat_old",
                        "stats/" + id + ".json", "advancements/" + id + ".json")
                .map(place.world()::resolve).filter(Files::exists).toList();
    }

    /** True when the last thing saved about this fren here is its death: a death deletes the snapshots. */
    public boolean isDead(String alias, String id) throws IOException {
        for (Path file : snapshots(alias, id)) {
            if (file.getFileName().toString().endsWith(".nbt") && file.startsWith(place.world().resolve("playerdata/frens"))) {
                return false;
            }
        }
        Path deaths = place.config().resolve("bot_death_state.json");
        if (!Files.isRegularFile(deaths)) {
            return false;
        }
        try {
            Map<?, ?> all = GSON.fromJson(Files.readString(deaths), Map.class);
            return all != null && all.get(alias.toLowerCase(Locale.ROOT)) instanceof Map<?, ?> worlds
                    && worlds.get(place.worldKey()) != null;
        } catch (JsonParseException e) {
            throw new IOException("bot_death_state.json could not be read: " + e.getMessage(), e);
        }
    }

    /** The newest move of this fren in this world that has not been undone, or null. */
    public SavedMove lastMove(String alias) throws IOException {
        SavedMove newest = null;
        for (Path dir : list(backups())) {
            Path file = dir.resolve(MANIFEST);
            if (!Files.isRegularFile(file) || Files.exists(dir.resolve(UNDONE))) {
                continue;
            }
            Manifest m = readManifest(file);
            if (m != null && "move".equals(m.kind) && alias.equalsIgnoreCase(m.alias)
                    && (newest == null || m.atMs > newest.manifest().atMs)) {
                newest = new SavedMove(dir, m);
            }
        }
        return newest;
    }

    public Path backups() {
        return place.world().resolve("frens/id-migration-backup");
    }

    // ── Doing it ────────────────────────────────────────────────────────

    /** The steps outside these files: the settings, the check afterwards and closing the queue. */
    public interface Finish {
        /** Runs after the files are written. Throwing puts the files back. */
        void run() throws IOException;

        /** Puts back what {@link #run} changed. */
        void rollBack();
    }

    /**
     * Backs up every file the changes touch, writes the manifest, then makes the changes. When a
     * step fails every file goes back to how it was and the error reaches the caller.
     *
     * @param resumed the server died part-way through an earlier try in this same {@code dir}. Its
     *                backups are the originals, so they are kept, and a new failure puts nothing
     *                back: the next start carries on.
     */
    public void apply(String kind, String alias, String oldId, String newId, List<Change> changes, Path dir,
                      boolean resumed, long nowMs, Finish finish) throws IOException {
        Manifest manifest = resumed ? readManifest(dir.resolve(MANIFEST)) : new Manifest();
        if (manifest == null) {
            throw new IOException("the manifest in " + dir + " could not be read");
        }
        if (!resumed) {
            manifest.kind = kind;
            manifest.alias = alias;
            manifest.oldId = oldId;
            manifest.newId = newId;
            manifest.worldKey = place.worldKey();
            manifest.atMs = nowMs;
        }
        // Path → its backup, or null for a path where there was no file.
        Map<Path, Path> before = new HashMap<>();
        for (Change c : changes) {
            Entry e = new Entry();
            Path main = c.from() != null ? c.from() : c.to();
            e.root = main.startsWith(place.world()) ? "world" : "config";
            e.ownership = c.ownership().name();
            e.from = c.from() == null ? null : relative(c.from());
            e.to = c.to() == null ? null : relative(c.to());
            e.fields = c.fields();
            boolean known = manifest.files.stream().anyMatch(old -> old.root.equals(e.root)
                    && java.util.Objects.equals(old.from, e.from) && java.util.Objects.equals(old.to, e.to));
            if (known) {
                continue;
            }
            for (Path path : c.from() == null || c.from().equals(c.to()) || c.to() == null
                    ? List.of(main) : List.of(c.from(), c.to())) {
                if (before.containsKey(path)) {
                    continue;
                }
                if (!Files.exists(path)) {
                    before.put(path, null);
                    continue;
                }
                Path backup = dir.resolve(path.startsWith(place.world()) ? "world" : "config").resolve(relative(path));
                byte[] raw = Files.readAllBytes(path);
                AtomicStoreWriter.writeBytes(backup, raw);
                if (!sha256(Files.readAllBytes(backup)).equals(sha256(raw))) {
                    throw new IOException("the backup of " + path + " does not match");
                }
                before.put(path, backup);
                if (path.equals(main)) {
                    e.backup = dir.relativize(backup).toString().replace('\\', '/');
                    e.sha256 = sha256(raw);
                }
            }
            manifest.files.add(e);
        }
        AtomicStoreWriter.writeString(dir.resolve(MANIFEST), GSON.toJson(manifest));

        try {
            for (Change c : changes) {
                if (c.to() != null) {
                    AtomicStoreWriter.writeBytes(c.to(), c.content());
                }
                if (c.from() != null && !c.from().equals(c.to())) {
                    Files.delete(c.from());
                }
            }
            finish.run();
        } catch (IOException | RuntimeException e) {
            if (!resumed) {
                finish.rollBack();
                putBack(before, e);
                // Nothing was changed after all, so this is not a move that could be undone.
                Files.deleteIfExists(dir.resolve(MANIFEST));
            }
            throw e;
        }
        removeEmptyFolders(soul(oldId));
        removeEmptyFolders(soul(newId));
    }

    private static void putBack(Map<Path, Path> before, Exception cause) {
        for (Map.Entry<Path, Path> e : before.entrySet()) {
            try {
                if (e.getValue() == null) {
                    Files.deleteIfExists(e.getKey());
                } else {
                    AtomicStoreWriter.writeBytes(e.getKey(), Files.readAllBytes(e.getValue()));
                }
            } catch (IOException failed) {
                cause.addSuppressed(failed);
            }
        }
    }

    private static void removeEmptyFolders(Path root) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> tree = Files.walk(root)) {
            for (Path dir : tree.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.delete(dir);
                } catch (DirectoryNotEmptyException inUse) {
                    // still holds files
                }
            }
        } catch (IOException | java.io.UncheckedIOException leftover) {
            // An empty folder does no harm.
        }
    }

    // ── Small helpers ───────────────────────────────────────────────────

    private static String prefix(String alias) {
        return net.wcfcarolina13.GameAI.services.BotAliasFileName.sanitize(alias) + "_";
    }

    private Path root(String name) throws IOException {
        return switch (name) {
            case "world" -> place.world();
            case "config" -> place.config();
            default -> throw new IOException("unknown folder in the manifest: " + name);
        };
    }

    /** A path read from a manifest, which must not lead out of its folder. */
    private static Path inside(Path root, String relative) throws IOException {
        Path path = relative == null ? root : root.resolve(relative).normalize();
        if (path.equals(root) || !path.startsWith(root)) {
            throw new IOException("bad path in the manifest: " + relative);
        }
        return path;
    }

    private String relative(Path path) {
        return (path.startsWith(place.world()) ? place.world() : place.config())
                .relativize(path).toString().replace('\\', '/');
    }

    private static List<Path> filesUnder(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> tree = Files.walk(dir)) {
            return tree.filter(Files::isRegularFile).sorted().toList();
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static List<Path> list(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.sorted().toList();
        }
    }

    static Manifest readManifest(Path file) throws IOException {
        try {
            return Files.isRegularFile(file) ? GSON.fromJson(Files.readString(file), Manifest.class) : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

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
    private static final List<String> CONFIG_FILES = List.of("bot_death_state.json", "fishing_sessions.json",
            "hunt_sessions.json", "pending_travels.json", "bot_home_data.json");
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
        /** The file at {@code from} before the change, and its checksum. */
        String backup;
        String sha256;
        /** The file that was at {@code to} before the change, if there was one. */
        String replacedBackup;
        /** The checksum of what the change wrote. */
        String written;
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
        /** Copies of files that were not changed: an undo keeps the player's, which the fren will write over. */
        List<String> alsoKept = new ArrayList<>();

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
        List<Ids> since = othersChangedSince(m);
        for (Entry e : m.files) {
            if (isFrenOnly(e)) {
                Path to = target(e, e.from);
                out.add(new Change(Ownership.FREN_ONLY, null, to, withCurrentIds(to, soul(m.oldId), saved(move.dir(), e), since),
                        Map.of("restored", 1)));
            }
        }
        addShared(out, m.alias, new Ids(m.newId, m.oldId), soul(m.newId));
        return out;
    }

    /**
     * The ID changes other frens of this world went through after this move, oldest first. The backup was made before
     * them, so the memories in it still call those frens by their old IDs.
     */
    private List<Ids> othersChangedSince(Manifest move) throws IOException {
        List<Manifest> later = new ArrayList<>();
        for (Path dir : list(backups())) {
            Manifest m = readManifest(dir.resolve(MANIFEST));
            if (m != null && m.atMs >= move.atMs && m.oldId != null && m.newId != null
                    && !move.alias.equalsIgnoreCase(m.alias)) {
                later.add(m);
            }
        }
        later.sort(Comparator.comparingLong(Manifest::atMs));
        return later.stream().map(m -> new Ids(m.oldId, m.newId)).toList();
    }

    /** A memory file from a backup, with the IDs other frens have by now. Anything else is left as it was saved. */
    private static byte[] withCurrentIds(Path file, Path ownSoul, byte[] raw, List<Ids> changes) throws IOException {
        if (!file.startsWith(ownSoul)) {
            return raw;
        }
        byte[] now = raw;
        for (Ids ids : changes) {
            Edit edit = soulFile(ownSoul.relativize(file), now, ids);
            if (edit != null && edit.changed()) {
                now = utf8(edit.text());
            }
        }
        return now;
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

    /** One backup folder, by the name kept in the queue. */
    public Path backup(String name) throws IOException {
        Path dir = inside(backups(), name);
        if (!backups().equals(dir.getParent())) {
            throw new IOException("bad backup folder: " + name);
        }
        return dir;
    }

    // ── Doing it ────────────────────────────────────────────────────────

    /** The steps outside these files: the settings, the check afterwards and closing the queue. */
    public interface Finish {
        /** Runs after the files are written. Throwing puts the files back. */
        void run() throws IOException;

        /** Puts back what {@link #run} changed. */
        void rollBack() throws IOException;
    }

    /** The files could not all be put back after a failure. The manifest is still there to try again with. */
    public static final class NotPutBack extends IOException {
        NotPutBack(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * Backs up every file the changes touch, writes the manifest, then makes the changes. When a
     * step fails every file goes back to how it was and the error reaches the caller.
     *
     * @param alsoKeep files to copy into the backup although nothing here changes them
     * @throws NotPutBack when a step failed and putting the files back failed too
     */
    public void apply(String kind, String alias, String oldId, String newId, List<Change> changes, List<Path> alsoKeep,
                      Path dir, long nowMs, Finish finish) throws IOException {
        Manifest manifest = new Manifest();
        manifest.kind = kind;
        manifest.alias = alias;
        manifest.oldId = oldId;
        manifest.newId = newId;
        manifest.worldKey = place.worldKey();
        manifest.atMs = nowMs;
        for (Change c : changes) {
            Entry e = new Entry();
            Path main = c.from() != null ? c.from() : c.to();
            e.root = main.startsWith(place.world()) ? "world" : "config";
            e.ownership = c.ownership().name();
            e.from = c.from() == null ? null : relative(c.from());
            e.to = c.to() == null ? null : relative(c.to());
            e.fields = c.fields();
            e.written = c.content() == null ? null : sha256(c.content());
            if (c.from() != null) {
                e.backup = backUp(c.from(), dir);
                e.sha256 = sha256(Files.readAllBytes(dir.resolve(e.backup)));
            }
            if (c.to() != null && !c.to().equals(c.from()) && Files.exists(c.to())) {
                e.replacedBackup = backUp(c.to(), dir);
            }
            manifest.files.add(e);
        }
        for (Path file : alsoKeep) {
            manifest.alsoKept.add(backUp(file, dir));
        }
        AtomicStoreWriter.writeString(dir.resolve(MANIFEST), GSON.toJson(manifest));

        try {
            for (Change c : changes) {
                if (c.to() == null) {
                    Files.delete(c.from());
                }
            }
            for (Change c : changes) {
                if (c.to() != null) {
                    AtomicStoreWriter.writeBytes(c.to(), c.content());
                    if (c.from() != null && !c.from().equals(c.to())) {
                        Files.delete(c.from());
                    }
                }
            }
            finish.run();
        } catch (IOException | RuntimeException e) {
            try {
                putBack(dir, kind, alias, oldId, newId, finish);
            } catch (IOException | RuntimeException failed) {
                failed.addSuppressed(e);
                throw new NotPutBack(failed instanceof IOException io ? io : new IOException(failed));
            }
            throw e;
        }
        removeEmptyFolders(soul(oldId));
        removeEmptyFolders(soul(newId));
    }

    private String backUp(Path file, Path dir) throws IOException {
        Path backup = dir.resolve(file.startsWith(place.world()) ? "world" : "config").resolve(relative(file));
        byte[] raw = Files.readAllBytes(file);
        AtomicStoreWriter.writeBytes(backup, raw);
        if (!sha256(Files.readAllBytes(backup)).equals(sha256(raw))) {
            throw new IOException("the backup of " + file + " does not match");
        }
        return dir.relativize(backup).toString().replace('\\', '/');
    }

    /**
     * Takes back a change that failed, or that the server died in the middle of, from its manifest.
     * Can run again after it failed itself: originals come back first, new files go last, and the
     * manifest goes when all is done.
     *
     * @return files that were replaced by the change and can't come back, because their backup copy is missing
     */
    public List<String> putBack(Path dir, String kind, String alias, String oldId, String newId, Finish finish) throws IOException {
        Manifest m = readManifest(dir.resolve(MANIFEST));
        if (m == null) {
            throw new IOException("the manifest in " + dir + " could not be read");
        }
        if (!kind.equals(m.kind) || !alias.equals(m.alias) || !oldId.equals(m.oldId) || !newId.equals(m.newId)) {
            throw new IOException("the manifest in " + dir + " is of another change");
        }
        // All of it is checked before the first write. A file that is still as it was needs no backup.
        List<String> lost = new ArrayList<>();
        java.util.Set<String> noCopy = new java.util.HashSet<>();
        for (Entry e : m.files) {
            if (!isFrenOnly(e) && (e.from == null || !e.from.equals(e.to))) {
                throw new IOException("a shared file can't be added, moved or removed: " + e.from + " -> " + e.to);
            }
            if (e.from != null && !isUntouched(e)) {
                saved(dir, e);
            }
            if (e.to != null) {
                target(e, e.to);
            }
            if (e.replacedBackup != null && !Files.isRegularFile(inside(dir, e.replacedBackup))) {
                noCopy.add(e.to);
                Path there = target(e, e.to);
                // Neither missing nor ours: the change never got to it.
                if (!Files.exists(there) || sha256(Files.readAllBytes(there)).equals(e.written)) {
                    lost.add(e.to);
                }
            }
        }
        for (Entry e : m.files) {
            if (e.from != null && !isUntouched(e)) {
                byte[] original = saved(dir, e);
                Path file = target(e, e.from);
                String now = Files.exists(file) ? sha256(Files.readAllBytes(file)) : null;
                // A shared file saved again since then keeps that. Its ID is switched back below.
                if (!e.sha256.equals(now) && (isFrenOnly(e) || now == null || now.equals(e.written))) {
                    AtomicStoreWriter.writeBytes(file, original);
                }
            }
        }
        List<Change> later = new ArrayList<>();
        addShared(later, m.alias, new Ids(m.newId, m.oldId), soul(m.newId));
        for (Change c : later) {
            AtomicStoreWriter.writeBytes(c.to(), c.content());
        }
        finish.rollBack();
        for (Entry e : m.files) {
            if (e.to == null || e.to.equals(e.from)) {
                continue;
            }
            Path file = target(e, e.to);
            if (e.replacedBackup == null) {
                Files.deleteIfExists(file);
            } else if (!noCopy.contains(e.to)) {
                AtomicStoreWriter.writeBytes(file, Files.readAllBytes(inside(dir, e.replacedBackup)));
            } else if (Files.exists(file) && sha256(Files.readAllBytes(file)).equals(e.written)) {
                // What was here before is gone with its backup copy. Only this fren's own copy is left to clear away.
                Files.delete(file);
            }
        }
        removeEmptyFolders(soul(m.newId));
        // Nothing is changed after all, so this is not a move that could be undone.
        Files.delete(dir.resolve(MANIFEST));
        return lost;
    }

    /** True when the file this entry backed up is still in place as it was. */
    private boolean isUntouched(Entry e) throws IOException {
        Path file = target(e, e.from);
        return e.sha256 != null && Files.isRegularFile(file) && e.sha256.equals(sha256(Files.readAllBytes(file)));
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

    private static boolean isFrenOnly(Entry e) {
        return Ownership.FREN_ONLY.name().equals(e.ownership);
    }

    private static byte[] saved(Path dir, Entry e) throws IOException {
        byte[] saved = Files.readAllBytes(inside(dir, e.backup));
        if (!sha256(saved).equals(e.sha256)) {
            throw new IOException("the backup of " + e.from + " has changed since it was made");
        }
        return saved;
    }

    /** A file named in a manifest. It must be of a kind that this class changes: a world can come from anywhere. */
    private Path target(Entry e, String relative) throws IOException {
        Path file = inside(root(e.root), relative);
        List<Path> allowed = new ArrayList<>(List.of(place.world().resolve("frens/souls/v1")));
        if (isFrenOnly(e)) {
            allowed.add(place.world().resolve("playerdata/frens/inventories"));
            allowed.add(place.world().resolve("playerdata/ai-player/inventories"));
        } else {
            allowed.add(place.world().resolve("frens/party/v1"));
            CONFIG_FILES.forEach(name -> allowed.add(place.config().resolve(name)));
        }
        if (allowed.stream().noneMatch(file::startsWith)) {
            throw new IOException("unexpected file in the manifest: " + relative);
        }
        return file;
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

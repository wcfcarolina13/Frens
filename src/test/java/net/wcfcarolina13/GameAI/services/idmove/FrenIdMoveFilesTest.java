package net.wcfcarolina13.GameAI.services.idmove;

import net.wcfcarolina13.Entity.BotIdentityRecoveryPolicy;
import net.wcfcarolina13.Entity.BotIdentityRecoveryPolicy.Candidate;
import net.wcfcarolina13.GameAI.services.WorldStoreKeyPolicy;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveFiles.Change;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveFiles.Finish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The move and its undo on real files. The fren "Bob" lives under a real player's ID, OLD. */
class FrenIdMoveFilesTest {
    private static final String OLD = "11111111-1111-4111-8111-111111111111";
    private static final String NEW = "22222222-2222-4222-8222-222222222222";
    private static final String OTHER = "33333333-3333-4333-8333-333333333333";
    private static final String KEY = "w#1";
    private static final String INV = "world/playerdata/frens/inventories/";
    private static final String SOULS = "world/frens/souls/v1/";

    @TempDir
    Path tmp;
    private FrenIdMoveFiles files;

    @BeforeEach
    void setUp() throws IOException {
        files = new FrenIdMoveFiles(new FrenIdMoveFiles.Place(tmp.resolve("world"), tmp.resolve("config"), KEY,
                (raw, id) -> ("tag " + id).getBytes(StandardCharsets.UTF_8)));
        write(INV + "bob_" + OLD + ".nbt", "tag " + OLD);
        write(INV + "bob_" + OLD + ".nbt.bak", "tag " + OLD);
        write(INV + "bob_smith_" + OLD + ".nbt", "another fren");
        write("world/playerdata/" + OLD + ".dat", "the player");
        write("world/stats/" + OLD + ".json", "{}");
        write(SOULS + OLD + "/soul.json", "{\"botId\":\"" + OLD + "\"}");
        write(SOULS + OLD + "/knowledge.json", "{\"told\":\"" + OLD + "\"}");
        write(SOULS + OLD + "/conversations/" + OLD + "/active.jsonl", "{\"content\":\"hi\"}\n");
        write(SOULS + OTHER + "/mind.json", "{\"peerStances\":{\"" + OLD + "\":{}},\"playerMemories\":[{\"playerId\":\"" + OLD + "\"}]}");
        write(SOULS + OTHER + "/conversations/" + OLD + "/active.jsonl", "{\"content\":\"the player's own chat\"}\n");
        write("world/frens/party/v1/" + OLD + "/conversations/" + OLD + "/active.jsonl", "{\"participants\":[\"" + OLD + "\"]}\n");
        write("config/bot_home_data.json", homes(OLD, "home"));
        write("config/bot_death_state.json", "{\"bob\":{\"" + KEY + "\":{\"uuid\":\"" + OLD + "\"}}}");
    }

    private static String homes(String id, String base) {
        return "{\"worlds\":{\"" + KEY + ":minecraft:overworld\":{\"ownedSpawnScaffoldBlocks\":{\"" + id + "\":[]},\"basesByLabel\":{\""
                + base + "\":{}}}}}";
    }

    private void write(String path, String text) throws IOException {
        Path file = tmp.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private String read(String path) throws IOException {
        return Files.readString(tmp.resolve(path));
    }

    /** Every file outside the backups, with its text. */
    private Map<String, String> tree() throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> all = Files.walk(tmp)) {
            for (Path file : all.filter(Files::isRegularFile).filter(f -> !f.startsWith(files.backups())).toList()) {
                out.put(tmp.relativize(file).toString(), Files.readString(file));
            }
        }
        return out;
    }

    private static Finish finish(Runnable run) {
        return new Finish() {
            @Override
            public void run() {
                run.run();
            }

            @Override
            public void rollBack() {
            }
        };
    }

    private Path move() throws IOException {
        Path dir = files.backups().resolve("bob-1");
        files.apply("move", "Bob", OLD, NEW, files.planMove("Bob", OLD, NEW), List.of(), dir, 1000, finish(() -> { }));
        return dir;
    }

    @Test
    void theFrensFilesMoveAndThePlayersStay() throws IOException {
        Path dir = move();
        Map<String, String> after = tree();
        assertEquals("tag " + NEW, after.get(INV + "bob_" + NEW + ".nbt"));
        assertEquals("tag " + NEW, after.get(INV + "bob_" + NEW + ".nbt.bak"));
        assertFalse(after.containsKey(INV + "bob_" + OLD + ".nbt"));
        assertEquals("another fren", after.get(INV + "bob_smith_" + OLD + ".nbt"));
        assertEquals("the player", after.get("world/playerdata/" + OLD + ".dat"));
        assertTrue(after.containsKey("world/stats/" + OLD + ".json"));
        assertEquals("{\"botId\":\"" + NEW + "\"}", after.get(SOULS + NEW + "/soul.json"));
        assertFalse(Files.exists(tmp.resolve(SOULS + OLD)));
        assertTrue(after.containsKey(SOULS + NEW + "/conversations/" + OLD + "/active.jsonl"));
        assertTrue(after.containsKey(SOULS + OTHER + "/conversations/" + OLD + "/active.jsonl"));
        assertEquals("{\"peerStances\":{\"" + NEW + "\":{}},\"playerMemories\":[{\"playerId\":\"" + OLD + "\"}]}",
                after.get(SOULS + OTHER + "/mind.json"));
        assertEquals("{\"participants\":[\"" + NEW + "\"]}\n",
                after.get("world/frens/party/v1/" + OLD + "/conversations/" + OLD + "/active.jsonl"));
        assertEquals(homes(NEW, "home"), after.get("config/bot_home_data.json"));
        assertEquals("tag " + OLD, Files.readString(dir.resolve(INV + "bob_" + OLD + ".nbt")));
        assertEquals(homes(OLD, "home"), Files.readString(dir.resolve("config/bot_home_data.json")));
        assertTrue(files.planMove("Bob", OLD, NEW).isEmpty());
    }

    @Test
    void theManifestSaysWhoseEachFileIsAndWhatChanged() throws IOException {
        FrenIdMoveFiles.Manifest m = FrenIdMoveFiles.readManifest(move().resolve("manifest.json"));
        assertEquals(List.of("move", "Bob", OLD, NEW), List.of(m.kind, m.alias, m.oldId, m.newId));
        FrenIdMoveFiles.Entry homes = m.files.stream().filter(e -> "bot_home_data.json".equals(e.from)).findFirst().orElseThrow();
        assertEquals("SHARED", homes.ownership);
        assertEquals(Map.of("ownedSpawnScaffoldBlocks key", 1), homes.fields);
        assertEquals(Set.of("playerdata", "frens"), m.files.stream().filter(e -> "FREN_ONLY".equals(e.ownership))
                .map(e -> e.from.substring(0, e.from.indexOf('/'))).collect(java.util.stream.Collectors.toSet()));
        assertTrue(m.files.stream().allMatch(e -> e.backup != null && e.sha256 != null));
    }

    @Test
    void undoRestoresTheFrensFilesAndKeepsWhatOthersSavedSince() throws IOException {
        Map<String, String> before = tree();
        move();
        write(INV + "bob_" + NEW + ".nbt", "gained a diamond");
        write(SOULS + NEW + "/events.jsonl", "{\"actorId\":\"" + NEW + "\"}\n");
        write("config/bot_home_data.json", homes(NEW, "built since"));
        write("world/playerdata/" + OLD + ".dat", "the player, days later");
        write(SOULS + OTHER + "/mind.json", "{\"peerStances\":{\"" + NEW + "\":{\"lastTrustDay\":9}}}");
        FrenIdMoveFiles.SavedMove saved = files.lastMove("bob");
        Path dir = files.backups().resolve("bob-2");
        files.apply("undo", "Bob", NEW, OLD, files.planUndo(saved), files.playerFiles(OLD), dir, 2000, finish(() -> { }));

        Map<String, String> expected = new TreeMap<>(before);
        expected.put("config/bot_home_data.json", homes(OLD, "built since"));
        expected.put(SOULS + OTHER + "/mind.json", "{\"peerStances\":{\"" + OLD + "\":{\"lastTrustDay\":9}}}");
        expected.put("world/playerdata/" + OLD + ".dat", "the player, days later");
        assertEquals(expected, tree());
        assertEquals("the player, days later", Files.readString(dir.resolve("world/playerdata/" + OLD + ".dat")));
        assertEquals("gained a diamond", Files.readString(dir.resolve(INV + "bob_" + NEW + ".nbt")));
        assertTrue(Files.exists(dir.resolve(SOULS + NEW + "/events.jsonl")));
    }

    @Test
    void anUndoneMoveOrADamagedBackupCannotBeUndone() throws IOException {
        assertNull(files.lastMove("Bob"));
        Path dir = move();
        write("world/frens/id-migration-backup/bob-1/" + INV + "bob_" + OLD + ".nbt", "changed");
        assertThrows(IOException.class, () -> files.planUndo(files.lastMove("Bob")));
        Files.writeString(dir.resolve(FrenIdMoveFiles.UNDONE), "");
        assertNull(files.lastMove("Bob"));
    }

    @Test
    void aManifestCannotPointOutsideTheWorld() throws IOException {
        Path manifest = move().resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest).replace("\"from\": \"playerdata/frens", "\"from\": \"../../playerdata/frens"));
        assertThrows(IOException.class, () -> files.planUndo(files.lastMove("Bob")));
    }

    @Test
    void aFailedMoveLeavesEveryFileAsItWas() throws IOException {
        Map<String, String> before = tree();
        List<String> rolledBack = new ArrayList<>();
        assertThrows(IOException.class, () -> files.apply("move", "Bob", OLD, NEW, files.planMove("Bob", OLD, NEW),
                List.of(), files.backups().resolve("bob-1"), 1000, new Finish() {
                    @Override
                    public void run() throws IOException {
                        throw new IOException("the settings could not be saved");
                    }

                    @Override
                    public void rollBack() {
                        rolledBack.add("settings");
                    }
                }));
        assertEquals(before, tree());
        assertEquals(List.of("settings"), rolledBack);
        assertNull(files.lastMove("Bob"));
    }

    /** Dies at every point in turn, then the next start puts it back. {@code Error} skips the rollback, as a crash does. */
    private void crashEverywhere(String kind, String from, String to, List<Change> plan) throws IOException {
        Map<String, String> before = tree();
        for (int step = 0; step <= 2 * plan.size(); step++) {
            Path dir = files.backups().resolve("crash-" + kind + step);
            int pass = 2 + step / plan.size();
            int stopAt = step % plan.size();
            assertThrows(Crash.class, () -> files.apply(kind, "Bob", from, to, new CrashingList(plan, pass, stopAt), List.of(), dir, 1000,
                    finish(() -> {
                        throw new Crash();
                    })));
            List<String> rolledBack = new ArrayList<>();
            files.putBack(dir, kind, "Bob", from, to, new Finish() {
                @Override
                public void run() {
                }

                @Override
                public void rollBack() {
                    rolledBack.add("settings");
                }
            });
            assertEquals(before, tree(), kind + " cut off in pass " + pass + " at change " + stopAt);
            assertEquals(List.of("settings"), rolledBack);
            assertFalse(Files.exists(dir.resolve("manifest.json")));
        }
    }

    private static final class Crash extends Error {
    }

    /** Hands out the changes and dies at one of them. Pass 1 backs up, 2 deletes and 3 writes; after that comes the finish. */
    private static final class CrashingList extends java.util.AbstractList<Change> {
        private final List<Change> list;
        private final int stopPass;
        private final int stopAt;
        private int passes;

        CrashingList(List<Change> list, int stopPass, int stopAt) {
            this.list = list;
            this.stopPass = stopPass;
            this.stopAt = stopAt;
        }

        @Override
        public Change get(int i) {
            if (i == 0) {
                passes++;
            }
            if (passes == stopPass && i == stopAt) {
                throw new Crash();
            }
            return list.get(i);
        }

        @Override
        public int size() {
            return list.size();
        }
    }

    @Test
    void aMoveOrUndoCutOffAnywhereIsPutBackAtTheNextStart() throws IOException {
        crashEverywhere("move", OLD, NEW, files.planMove("Bob", OLD, NEW));
        move();
        write(INV + "bob_" + NEW + ".nbt", "gained a diamond");
        crashEverywhere("undo", NEW, OLD, files.planUndo(files.lastMove("Bob")));
    }

    @Test
    void whenPuttingBackFailsTheManifestStaysAndTheNextTryFinishes() throws IOException {
        Map<String, String> before = tree();
        Path dir = files.backups().resolve("bob-1");
        Path snapshot = dir.resolve(INV + "bob_" + OLD + ".nbt");
        assertThrows(FrenIdMoveFiles.NotPutBack.class, () -> files.apply("move", "Bob", OLD, NEW, files.planMove("Bob", OLD, NEW),
                List.of(), dir, 1000, finish(() -> {
                    try {
                        Files.move(snapshot, snapshot.resolveSibling("away"));
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    throw new IllegalStateException("disk trouble");
                })));
        assertTrue(Files.exists(dir.resolve("manifest.json")));
        assertTrue(Files.exists(tmp.resolve(INV + "bob_" + NEW + ".nbt")), "the only live copy was deleted");
        // Meanwhile the server ran, and another fren's file was saved again.
        write("config/bot_home_data.json", homes(NEW, "built since"));
        Files.move(snapshot.resolveSibling("away"), snapshot);
        files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { }));
        before.put("config/bot_home_data.json", homes(OLD, "built since"));
        assertEquals(before, tree());
    }

    @Test
    void aFrenCanBeMovedAgainAfterAnUndo() throws IOException {
        Map<String, String> before = tree();
        move();
        FrenIdMoveFiles.SavedMove first = files.lastMove("Bob");
        files.apply("undo", "Bob", NEW, OLD, files.planUndo(first), List.of(), files.backups().resolve("bob-2"), 2000, finish(() -> { }));
        Files.writeString(first.dir().resolve(FrenIdMoveFiles.UNDONE), "");
        assertEquals(before, tree());
        files.apply("move", "Bob", OLD, OTHER.replace('3', '4'), files.planMove("Bob", OLD, OTHER.replace('3', '4')), List.of(),
                files.backups().resolve("bob-3"), 3000, finish(() -> { }));
        assertEquals("bob-3", files.lastMove("Bob").dir().getFileName().toString());
    }

    @Test
    void aBackupNameOrManifestFromElsewhereCannotReachOtherFiles() throws IOException {
        for (String bad : new String[] {"../x", "a/b", "/tmp", "", null}) {
            assertThrows(IOException.class, () -> files.backup(bad), "accepted " + bad);
        }
        Path manifest = move().resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest)
                .replace("\"from\": \"playerdata/frens/inventories/bob_" + OLD + ".nbt\"", "\"from\": \"level.dat\""));
        assertThrows(IOException.class, () -> files.planUndo(files.lastMove("Bob")));
    }

    /** A world can come from anywhere, and config/frens belongs to all worlds. */
    @Test
    void aCraftedManifestChangesNothing() throws IOException {
        Path dir = move();
        Path manifest = dir.resolve("manifest.json");
        String good = Files.readString(manifest);
        Map<String, String> before = tree();
        String shared = "\"root\": \"config\",\n      \"ownership\": \"SHARED\",\n      \"from\": \"bot_home_data.json\"";
        assertTrue(good.contains(shared));
        for (String bad : List.of(good.replace(shared, shared.replace("\"from\"", "\"was\"")),
                good.replace(shared, shared.replace("bot_home_data", "bot_death_state")),
                good.replace("\"alias\": \"Bob\"", "\"alias\": \"Vox\""))) {
            Files.writeString(manifest, bad);
            assertThrows(IOException.class, () -> files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { })));
            assertEquals(before, tree());
        }
    }

    /** What an online-mode server looks at to pick the ID: a backup in the snapshot folder would bring the old one back. */
    @Test
    void afterTheMoveTheSavesGiveTheNewIdAndTheBackupsAreOutOfTheWay() throws IOException {
        move();
        List<Candidate> snapshots = new ArrayList<>();
        try (Stream<Path> dir = Files.list(tmp.resolve(INV))) {
            dir.map(f -> f.getFileName().toString()).filter(n -> n.matches("bob_[0-9a-f-]{36}\\.nbt"))
                    .forEach(n -> snapshots.add(new Candidate(n.substring(4, 40), "Bob")));
        }
        assertEquals(NEW, BotIdentityRecoveryPolicy.lastLived("Bob", snapshots, OLD, List.of()).uuid());
        assertEquals(NEW, BotIdentityRecoveryPolicy.choose("Bob", snapshots).uuid());
        assertEquals("{\"bob\":{\"" + KEY + "\":{\"uuid\":\"" + NEW + "\"}}}", read("config/bot_death_state.json"));
        assertFalse(files.backups().startsWith(tmp.resolve(INV)) || files.backups().startsWith(tmp.resolve(SOULS)));
    }

    @Test
    void aFrenWithADeathAndNoSnapshotIsDead() throws IOException {
        assertFalse(files.isDead("Bob", OLD));
        Files.delete(tmp.resolve(INV + "bob_" + OLD + ".nbt"));
        assertTrue(files.isDead("Bob", OLD));
        assertFalse(files.isDead("Vox", OTHER));
    }

    @Test
    void anotherWorldWithTheSameFrenIsFoundAndADeletedOneIsNot() throws IOException {
        for (String world : List.of("world", "copy", "keyed", "old key", "smith")) {
            write(world + "/level.dat", "");
        }
        write("not a world/playerdata/frens/inventories/bob_" + OLD + ".nbt", "");
        write("copy/playerdata/frens/inventories/bob_" + OTHER + ".nbt", "");
        write("smith/playerdata/frens/inventories/bob_smith_" + OTHER + ".nbt", "");
        Set<String> keys = Set.of("x#" + WorldStoreKeyPolicy.savePathHash(tmp.resolve("keyed").toString()), "x#deadbeef", "Old Name", "w");
        assertEquals(Set.of("copy", "keyed", "old key"), FrenIdMovePolicy.otherWorlds(tmp.resolve("world"), KEY, "Bob", OLD, keys,
                w -> w.endsWith("old key") ? "Old Name" : "w"));
    }

    @Test
    void theQueueKeepsOneChangePerFren() throws IOException {
        FrenIdMoveQueue queue = new FrenIdMoveQueue(tmp.resolve("world"));
        assertTrue(queue.all(e -> { }).isEmpty());
        FrenIdMoveQueue.Pending p = new FrenIdMoveQueue.Pending();
        p.kind = FrenIdMoveQueue.Kind.MOVE;
        p.alias = "Bob";
        p.fromId = OLD;
        p.toId = NEW;
        queue.put(p);
        assertEquals(NEW, queue.get("bob").toId);
        write("world/frens/id-migration/pending-a.json", "{");
        List<IOException> unreadable = new ArrayList<>();
        assertEquals(1, queue.all(unreadable::add).size());
        assertEquals(1, unreadable.size());
        p.alias = "New.Bot";
        queue.put(p);
        assertNull(queue.get("New_Bot"));
        queue.remove("BOB");
        assertNull(queue.get("Bob"));
        assertEquals("New.Bot", queue.get("new.bot").alias);
    }

    /** Two frens moved, then the first one undone: its restored memories must call the other by the ID it has now. */
    @Test
    void anUndoKeepsUpWithOtherFrensMovedSince() throws IOException {
        String voxNew = OTHER.replace('3', '5');
        write(SOULS + OLD + "/mind.json", "{\"peerStances\":{\"" + OTHER + "\":{\"warmth\":3}},\"playerMemories\":[{\"playerId\":\"" + OTHER + "\"}]}");
        move();
        files.apply("move", "Vox", OTHER, voxNew, files.planMove("Vox", OTHER, voxNew), List.of(),
                files.backups().resolve("vox-1"), 2000, finish(() -> { }));
        files.apply("undo", "Bob", NEW, OLD, files.planUndo(files.lastMove("Bob")), List.of(),
                files.backups().resolve("bob-2"), 3000, finish(() -> { }));
        assertEquals("{\"peerStances\":{\"" + voxNew + "\":{\"warmth\":3}},\"playerMemories\":[{\"playerId\":\"" + OTHER + "\"}]}",
                read(SOULS + OLD + "/mind.json"));
    }

    /** The copy is not needed when the file itself was never changed. */
    @Test
    void aMissingBackupOfAnUnchangedFileDoesNotBlockPuttingBack() throws IOException {
        Map<String, String> before = tree();
        Path dir = move();
        write(INV + "bob_" + OLD + ".nbt", "tag " + OLD);
        Files.delete(dir.resolve(INV + "bob_" + OLD + ".nbt"));
        assertEquals(List.of(), files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { })));
        assertEquals(before, tree());
        assertFalse(Files.exists(dir.resolve("manifest.json")));
    }

    /** What stood at the new place is lost with its copy, but the fren's own files are not. */
    @Test
    void aMissingBackupOfAReplacedFileIsReportedAndTheRestIsPutBack() throws IOException {
        write(INV + "bob_" + NEW + ".nbt", "an old leftover");
        Map<String, String> before = tree();
        Path dir = move();
        Files.delete(dir.resolve(INV + "bob_" + NEW + ".nbt"));
        assertEquals(List.of("playerdata/frens/inventories/bob_" + NEW + ".nbt"),
                files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { })));
        before.remove(INV + "bob_" + NEW + ".nbt");
        assertEquals(before, tree());
        assertFalse(Files.exists(dir.resolve("manifest.json")));
    }

    /** The server died before it got to that file: the original is still there, so nothing is gone. */
    @Test
    void aReplacedFileThatWasNeverReachedIsNotReportedAsGone() throws IOException {
        String target = INV + "bob_" + NEW + ".nbt";
        write(target, "an old leftover");
        Map<String, String> before = tree();
        Path dir = move();
        Files.delete(dir.resolve(target));
        write(target, "an old leftover");
        assertEquals(List.of(), files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { })));
        assertEquals(before, tree());
    }

    @Test
    void aBackupThatIsReallyNeededStopsPuttingBackBeforeTheFirstWrite() throws IOException {
        Path dir = move();
        Files.delete(dir.resolve(INV + "bob_" + OLD + ".nbt"));
        Map<String, String> before = tree();
        assertThrows(IOException.class, () -> files.putBack(dir, "move", "Bob", OLD, NEW, finish(() -> { })));
        assertEquals(before, tree());
    }

    @Test
    void aDamagedWaitingChangeStillNamesItsFren() throws IOException {
        FrenIdMoveQueue queue = new FrenIdMoveQueue(tmp.resolve("world"));
        FrenIdMoveQueue.Pending p = new FrenIdMoveQueue.Pending();
        p.kind = FrenIdMoveQueue.Kind.MOVE;
        p.alias = "New.Bot";
        p.fromId = OLD;
        p.toId = NEW;
        queue.put(p);
        try (Stream<Path> dir = Files.list(tmp.resolve("world/frens/id-migration"))) {
            Files.writeString(dir.findFirst().orElseThrow(), "{\"kind\":");
        }
        List<FrenIdMoveQueue.Damaged> damaged = new ArrayList<>();
        assertTrue(queue.all(damaged::add).isEmpty());
        assertEquals(List.of("New.Bot"), queue.aliasesOf(damaged.get(0).file(), List.of("Bob", "New_Bot", "New.Bot")));
    }

    @Test
    void theNotesWaitUntilSomeoneWasTold() throws IOException {
        FrenIdMoveNotes notes = new FrenIdMoveNotes(tmp.resolve("world"));
        assertEquals(List.of(), notes.add(List.of()));
        assertFalse(Files.exists(tmp.resolve("world/frens")) && Files.exists(tmp.resolve("world/frens/id-migration")));
        assertEquals(List.of("Bob moved"), notes.add(List.of("Bob moved")));
        // the next start, nobody joined in between
        FrenIdMoveNotes next = new FrenIdMoveNotes(tmp.resolve("world"));
        assertEquals(List.of("Bob moved"), next.add(List.of()));
        assertEquals(List.of("Bob moved", "Vox failed"), next.add(List.of("Vox failed")));
        assertEquals(List.of("Bob moved", "Vox failed"), next.add(List.of("Vox failed")), "the same trouble is told once");
        next.told();
        assertEquals(List.of(), new FrenIdMoveNotes(tmp.resolve("world")).add(List.of()));
    }
}

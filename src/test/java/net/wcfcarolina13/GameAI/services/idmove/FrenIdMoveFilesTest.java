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
        files.apply("move", "Bob", OLD, NEW, files.planMove("Bob", OLD, NEW), dir, false, 1000, finish(() -> { }));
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
        write(SOULS + OTHER + "/mind.json", "{\"peerStances\":{\"" + NEW + "\":{\"lastTrustDay\":9}}}");
        FrenIdMoveFiles.SavedMove saved = files.lastMove("bob");
        Path dir = files.backups().resolve("bob-2");
        files.apply("undo", "Bob", NEW, OLD, files.planUndo(saved), dir, false, 2000, finish(() -> { }));

        Map<String, String> expected = new TreeMap<>(before);
        expected.put("config/bot_home_data.json", homes(OLD, "built since"));
        expected.put(SOULS + OTHER + "/mind.json", "{\"peerStances\":{\"" + OLD + "\":{\"lastTrustDay\":9}}}");
        assertEquals(expected, tree());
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
                files.backups().resolve("bob-1"), false, 1000, new Finish() {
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

    @Test
    void aMoveCutOffByACrashIsFinishedAtTheNextStart() throws IOException {
        List<Change> plan = files.planMove("Bob", OLD, NEW);
        Path dir = files.backups().resolve("bob-1");
        // The first two files were written when the power went out: a real apply, then all but those put back.
        files.apply("move", "Bob", OLD, NEW, plan, dir, false, 1000, finish(() -> { }));
        for (Change c : plan.subList(2, plan.size())) {
            Path backup = dir.resolve(tmp.relativize(c.from()));
            Files.createDirectories(c.from().getParent());
            Files.copy(backup, c.from(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (!c.from().equals(c.to())) {
                Files.delete(c.to());
            }
        }
        List<Change> rest = files.planMove("Bob", OLD, NEW);
        assertEquals(plan.size() - 2, rest.size());
        files.apply("move", "Bob", OLD, NEW, rest, dir, true, 2000, finish(() -> { }));
        assertTrue(files.planMove("Bob", OLD, NEW).isEmpty());
        assertEquals("tag " + OLD, Files.readString(dir.resolve(INV + "bob_" + OLD + ".nbt")));
        assertEquals(plan.size(), FrenIdMoveFiles.readManifest(dir.resolve("manifest.json")).files.size());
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
        assertTrue(queue.all().isEmpty());
        FrenIdMoveQueue.Pending p = new FrenIdMoveQueue.Pending();
        p.kind = FrenIdMoveQueue.Kind.MOVE;
        p.alias = "Bob";
        p.fromId = OLD;
        p.toId = NEW;
        queue.put(p);
        assertEquals(NEW, queue.get("bob").toId);
        assertEquals(1, queue.all().size());
        queue.remove("BOB");
        assertNull(queue.get("Bob"));
    }
}

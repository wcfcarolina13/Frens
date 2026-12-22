package net.wcfcarolina13.GameAI.services.idmove;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.WorldSavePath;
import net.fabricmc.loader.api.FabricLoader;
import net.wcfcarolina13.ChatUtils.ChatUtils;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.BotDeathRecordService;
import net.wcfcarolina13.GameAI.services.BotHomeService;
import net.wcfcarolina13.GameAI.services.BotInventoryStorageService;
import net.wcfcarolina13.GameAI.services.BotWorldStateService;
import net.wcfcarolina13.GameAI.services.FishingSessionService;
import net.wcfcarolina13.GameAI.services.HuntSessionService;
import net.wcfcarolina13.GameAI.services.NavigationArtifactService;
import net.wcfcarolina13.GameAI.services.TaskService;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveFiles.Change;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveFiles.Ownership;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveQueue.Kind;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveQueue.Pending;
import net.wcfcarolina13.network.BotAccessGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code /bot admin move_id}: gives a fren that lives under a real player's ID one of its own, and
 * {@code move_id_undo} takes that back.
 *
 * <p>The command only checks, explains and queues. The files change at the next start of the world,
 * in {@link #runQueued}, before any service has read them: many stores keep their file in memory and
 * would write the old ID back over a live change. {@link FrenIdMoveFiles} has the file rules.
 */
public final class FrenIdMoveService {
    private static final Logger LOGGER = LoggerFactory.getLogger("id-migration");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** What the last start did, told to the first operator or host who joins. Server thread only. */
    private static final List<String> STARTUP_NOTES = new ArrayList<>();

    /** Frens (lower case) whose files are half changed and could not be put back. They may not spawn. */
    private static final Set<String> HALF_CHANGED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Frens (lower case) whose waiting change can't be read, with its file. They may be half changed too. */
    private static final Map<String, String> UNREADABLE = new java.util.concurrent.ConcurrentHashMap<>();

    private FrenIdMoveService() {}

    /** True when spawning this fren now would, or could, mix its old and new files. */
    public static boolean mustNotSpawn(String alias) {
        String key = alias.toLowerCase(Locale.ROOT);
        return HALF_CHANGED.contains(key) || UNREADABLE.containsKey(FrenIdMoveQueue.fileName(alias).toLowerCase(Locale.ROOT));
    }

    /** What to tell the player who wanted this fren, or null when it may spawn. */
    public static String whyNotSpawn(String alias) {
        return mustNotSpawn(alias) ? alias + " can't be spawned: its ID change stopped part-way. "
                + "An operator can see why with /bot admin move_id " + alias + "." : null;
    }

    private static String unreadable(String alias, String file) {
        return "The waiting ID change of " + alias + " can't be read, so Frens can't tell whether it had begun, and " + alias
                + " can't be spawned. The file is " + file + " in the world folder. If it had begun, the originals are under "
                + "frens/id-migration-backup. Put that right, delete the file and restart.";
    }

    /** A reason not to go on, worded for the admin. */
    private static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    private static Path world(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
    }

    private static FrenIdMoveFiles files(MinecraftServer server) {
        return new FrenIdMoveFiles(new FrenIdMoveFiles.Place(world(server),
                FabricLoader.getInstance().getConfigDir().resolve("frens").toAbsolutePath().normalize(),
                BotWorldStateService.currentWorldKey(server), BotInventoryStorageService::withUuidTag));
    }

    // ── Commands ────────────────────────────────────────────────────────

    public static int move(ServerCommandSource source, String name, boolean confirm) {
        return answer(source, () -> {
            MinecraftServer server = source.getServer();
            FrenIdMoveFiles files = files(server);
            Fren fren = check(server, files, name);
            String to = UUID.randomUUID().toString();
            List<Change> changes = files.planMove(fren.alias(), fren.id(), to);
            if (changes.isEmpty() && fren.online() == null) {
                throw new Refused(fren.alias() + " has nothing saved in this world, so there is nothing to move.");
            }
            if (confirm) {
                queue(source, fren, Kind.MOVE, to, null);
                say(source, fren.alias() + " will get its own ID, " + to + ", the next time this world starts. "
                        + "Restart the server now (in singleplayer, quit to the title screen and open the world again).");
                if (fren.online() != null) {
                    say(source, fren.alias() + " has been saved and has left until then.");
                }
                say(source, "To call it off before the restart: /bot admin move_id_cancel " + fren.alias());
                return 1;
            }
            say(source, "Move " + fren.alias() + " off the ID " + fren.id() + " and give it a new one of its own. Nothing has changed yet.");
            describe(source, changes);
            say(source, "Its items, health and XP come from its Frens inventory save, and its memories move with it.");
            Path world = world(server);
            List<Path> kept = files.playerFiles(fren.id());
            if (!kept.isEmpty()) {
                say(source, "These stay with the player's account: " + String.join(", ", kept.stream()
                        .map(p -> world.relativize(p).toString()).toList()) + ".");
            }
            String playerFile = "playerdata/" + fren.id() + ".dat";
            if (fren.online() != null) {
                say(source, fren.alias() + " is in the world now, so Minecraft saves its items and position to " + playerFile
                        + " and the real player would start with them. After the move, delete that file to give them a fresh start.");
            } else if (Files.exists(world.resolve(playerFile))) {
                say(source, "Frens can't tell who saved " + playerFile + " last. If that was " + fren.alias() + ", the real player would "
                        + "start with its items and position. In that case delete that file after the move.");
            }
            for (String warning : accountSigns(server, fren)) {
                say(source, warning);
            }
            say(source, "Not moved: pets that " + fren.alias() + " tamed still count as the old ID's.");
            say(source, "To go ahead: /bot admin move_id " + fren.alias() + " confirm. It happens at the next restart, and every file is backed up first.");
            return 1;
        });
    }

    public static int undo(ServerCommandSource source, String name, boolean confirm) {
        return answer(source, () -> {
            MinecraftServer server = source.getServer();
            FrenIdMoveFiles files = files(server);
            Fren fren = check(server, files, name);
            FrenIdMoveFiles.SavedMove move = moveToUndo(files, fren.alias(), fren.id());
            List<Change> changes = files.planUndo(move);
            String when = WHEN.format(Instant.ofEpochMilli(move.manifest().atMs()));
            String loss = "Items and memories " + fren.alias() + " gained since then leave the game.";
            Path world = world(server);
            Path playerFile = world.resolve("playerdata/" + move.manifest().oldId() + ".dat");
            boolean playedSince = Files.exists(playerFile)
                    && Files.getLastModifiedTime(playerFile).toMillis() > move.manifest().atMs();
            String shared = fren.alias() + " will share an ID with that player's account again, and Minecraft will save it over the player's items and position in "
                    + world.relativize(playerFile) + "." + (playedSince ? " That file has changed since the move, so the player has probably played here." : "")
                    + " The undo keeps a copy of it, as it is at the restart, in its backup.";
            if (confirm) {
                queue(source, fren, Kind.UNDO, move.manifest().oldId(), move.dir().getFileName().toString());
                say(source, "The move of " + when + " will be undone the next time this world starts. " + loss + " Restart the server now "
                        + "(in singleplayer, quit to the title screen and open the world again).");
                say(source, shared);
                if (fren.online() != null) {
                    say(source, fren.alias() + " has been saved and has left until then.");
                }
                say(source, "To call it off before the restart: /bot admin move_id_cancel " + fren.alias());
                return 1;
            }
            say(source, "Undo the move of " + when + ": " + fren.alias() + " goes back to the ID " + move.manifest().oldId()
                    + ". Nothing has changed yet.");
            say(source, loss + " Its inventory and memories go back to how they were at the move. What it has now is backed up on disk first.");
            say(source, "Files shared with other frens or worlds keep everything saved since. Only " + fren.alias() + "'s ID changes back in them.");
            describe(source, changes);
            say(source, shared);
            say(source, "To go ahead: /bot admin move_id_undo " + fren.alias() + " confirm. It happens at the next restart.");
            return 1;
        });
    }

    public static int cancel(ServerCommandSource source, String name) {
        return answer(source, () -> {
            FrenIdMoveQueue queue = new FrenIdMoveQueue(world(source.getServer()));
            refuseUnreadable(name);
            Pending pending = queue.get(name);
            if (pending == null) {
                throw new Refused("No ID change is waiting for " + name + ".");
            }
            if (started(files(source.getServer()), pending)) {
                throw new Refused(halfChanged(pending));
            }
            queue.remove(name);
            LOGGER.info("[id-migration] {} cancelled by {}", pending.alias, source.getName());
            say(source, "Called off. " + pending.alias + " keeps the ID " + pending.fromId + ". Bring it back with /bot spawn " + pending.alias + " admin.");
            return 1;
        });
    }

    private interface Step {
        int run() throws IOException, Refused;
    }

    private static int answer(ServerCommandSource source, Step step) {
        try {
            return step.run();
        } catch (Refused e) {
            say(source, e.getMessage());
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[id-migration] the command failed", e);
            say(source, "That didn't work, and nothing was changed: " + e.getMessage());
        }
        return 0;
    }

    private static void say(ServerCommandSource source, String line) {
        ChatUtils.sendSystemMessage(source, line);
    }

    private static void describe(ServerCommandSource source, List<Change> changes) {
        long own = changes.stream().filter(c -> c.ownership() == Ownership.FREN_ONLY && c.to() != null).count();
        long shared = changes.stream().filter(c -> c.ownership() == Ownership.SHARED).count();
        int fields = changes.stream().filter(c -> c.ownership() == Ownership.SHARED)
                .flatMap(c -> c.fields().values().stream()).mapToInt(Integer::intValue).sum();
        say(source, "Files of its own: " + own + ". Shared files: " + shared + ", with " + fields
                + " places that name it. The settings: 1 place. The server log has the list.");
        for (Change c : changes) {
            LOGGER.info("[id-migration] plan {} {} -> {} {}", c.ownership(), c.from(), c.to(), c.fields());
        }
    }

    // ── Checks ──────────────────────────────────────────────────────────

    /** {@code online} is null when the fren is not in the world. */
    private record Fren(String alias, String id, ServerPlayerEntity online) {}

    private static void refuseUnreadable(String alias) throws Refused {
        String file = UNREADABLE.get(FrenIdMoveQueue.fileName(alias).toLowerCase(Locale.ROOT));
        if (file != null) {
            throw new Refused(unreadable(alias, file));
        }
    }

    /** Finds the fren and refuses when its ID can't be changed now. */
    private static Fren check(MinecraftServer server, FrenIdMoveFiles files, String name) throws IOException, Refused {
        ServerPlayerEntity online = null;
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (player instanceof createFakePlayer && player.getGameProfile().name().equalsIgnoreCase(name)) {
                online = player;
            }
        }
        String alias = online != null ? online.getGameProfile().name() : spelled(name);
        UUID id = online != null ? online.getUuid() : createFakePlayer.uuidItWouldSpawnWith(alias, server);
        if (id == null) {
            throw new Refused("There is no fren named " + name + ".");
        }
        refuseUnreadable(alias);
        Pending pending = new FrenIdMoveQueue(world(server)).get(alias);
        if (pending != null && started(files, pending)) {
            throw new Refused(halfChanged(pending));
        }
        if (pending != null) {
            throw new Refused((pending.kind == Kind.MOVE ? "A move" : "An undo") + " is already waiting for " + alias
                    + " and runs when this world next starts."
                    + (pending.lastProblem == null ? "" : " The last start could not do it: " + pending.lastProblem)
                    + " To call it off: /bot admin move_id_cancel " + alias);
        }
        if (NavigationArtifactService.isTraveling(id) || NavigationArtifactService.getPendingTravelByName(alias) != null) {
            throw new Refused(alias + " is travelling. Try again when it has arrived.");
        }
        if (online != null && TaskService.hasActiveTask(id)) {
            throw new Refused(alias + " is busy. Stop it first with /bot stop " + alias + ".");
        }
        if (online != null ? !online.isAlive() || online.isRemoved() : files.isDead(alias, id.toString())) {
            throw new Refused(alias + " is dead. Bring it back first, then change its ID.");
        }
        refuseShared(server, alias, id.toString());
        return new Fren(alias, id.toString(), online);
    }

    /** The two cases where other data hangs on the same name or ID. Asked again at the start. */
    private static void refuseShared(MinecraftServer server, String alias, String id) throws IOException, Refused {
        for (Map.Entry<String, String> e : Frens.CONFIG.getBotGameProfile().entrySet()) {
            if (!e.getKey().equalsIgnoreCase(alias) && id.equalsIgnoreCase(e.getValue())) {
                throw new Refused(alias + " and " + e.getKey() + " have the same ID, so their memories can't be told apart. "
                        + "The ID can't be changed.");
            }
        }
        Set<String> keys = new HashSet<>(BotWorldStateService.worldKeysByAlias()
                .getOrDefault(alias.toLowerCase(Locale.ROOT), Set.of()));
        keys.addAll(BotDeathRecordService.worldKeys(alias));
        Set<String> others = FrenIdMovePolicy.otherWorlds(world(server), BotWorldStateService.currentWorldKey(server),
                alias, id, keys, FrenIdMoveService::levelName);
        if (!others.isEmpty()) {
            throw new Refused("There is also a fren named " + alias + " in " + String.join(", ", others) + ". Frens keeps one ID per name "
                    + "for all worlds here, so changing it would cut " + alias + " off from its items and memories there. "
                    + "The ID can't be changed while both worlds are here.");
        }
    }

    private static String levelName(Path world) {
        try {
            return NbtIo.readCompressed(world.resolve("level.dat"), NbtSizeTracker.ofUnlimitedBytes())
                    .getCompound("Data").flatMap(data -> data.getString("LevelName")).orElse(null);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static FrenIdMoveFiles.SavedMove moveToUndo(FrenIdMoveFiles files, String alias, String id) throws IOException, Refused {
        FrenIdMoveFiles.SavedMove move = files.lastMove(alias);
        if (move == null) {
            throw new Refused(alias + " has not been moved in this world, so there is nothing to undo.");
        }
        if (!id.equals(move.manifest().newId())) {
            throw new Refused(alias + " no longer has the ID that move gave it, so it can't be undone. The backup is in " + move.dir() + ".");
        }
        return move;
    }

    /** The name as the settings spell it. */
    private static String spelled(String name) {
        return Frens.CONFIG.getBotGameProfile().keySet().stream().filter(name::equalsIgnoreCase).findFirst().orElse(name);
    }

    /** Signs that the ID is a real account's. None of them proves it, or the opposite. */
    private static List<String> accountSigns(MinecraftServer server, Fren fren) {
        List<String> out = new ArrayList<>();
        server.getApiServices().nameToIdCache().getByUuid(UUID.fromString(fren.id())).ifPresent(entry -> {
            if (!entry.name().equalsIgnoreCase(fren.alias())) {
                out.add("This server knows that ID as the player " + entry.name() + ".");
            }
        });
        for (String list : List.of("ops.json", "whitelist.json", "banned-players.json")) {
            try {
                if (Files.readString(Path.of(list)).contains(fren.id())) {
                    out.add("That ID is in " + list + ". It stays there. Remove it if it was added for " + fren.alias() + ".");
                }
            } catch (IOException noSuchList) {
                // singleplayer has none
            }
        }
        return out;
    }

    private static void queue(ServerCommandSource source, Fren fren, Kind kind, String toId, String moveBackup) throws IOException, Refused {
        Pending pending = new Pending();
        pending.kind = kind;
        pending.alias = fren.alias();
        pending.fromId = fren.id();
        pending.toId = toId;
        pending.moveBackup = moveBackup;
        pending.queuedAtMs = System.currentTimeMillis();
        pending.queuedBy = source.getName();
        if (fren.online() != null && !BotInventoryStorageService.save(fren.online())) {
            throw new Refused(fren.alias() + "'s inventory could not be saved, so nothing was changed. The server log says why.");
        }
        new FrenIdMoveQueue(world(source.getServer())).put(pending);
        LOGGER.info("[id-migration] queued {} {} {} -> {} by {}", kind, pending.alias, pending.fromId, toId, pending.queuedBy);
        if (fren.online() != null) {
            // Saved and gone, but not put away: a fren that spawns on start comes back on its own.
            BotEventHandler.unregisterBot(fren.online(), true);
        }
    }

    // ── At server start ─────────────────────────────────────────────────

    /** Runs what is waiting for this world. SERVER_STARTING, before any store or player is loaded. */
    public static void runQueued(MinecraftServer server) {
        STARTUP_NOTES.clear();
        HALF_CHANGED.clear();
        UNREADABLE.clear();
        runWaiting(server);
        try {
            List<String> all = new FrenIdMoveNotes(world(server)).add(List.copyOf(STARTUP_NOTES));
            STARTUP_NOTES.clear();
            STARTUP_NOTES.addAll(all);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[id-migration] the notes for the admin could not be kept for the next start", e);
        }
    }

    private static void runWaiting(MinecraftServer server) {
        try {
            FrenIdMoveQueue queue = new FrenIdMoveQueue(world(server));
            FrenIdMoveFiles files = files(server);
            List<Pending> waiting = queue.all(e -> {
                LOGGER.error("[id-migration] a waiting ID change could not be read", e);
                // It may have been part-way, and only this file could tell. So its fren stays out until someone looked.
                List<String> whose = queue.aliasesOf(e.file(), Frens.CONFIG.getBotGameProfile().keySet());
                String shown = world(server).relativize(e.file()).toString();
                // Kept by file, not by fren: the settings that list the frens may be gone too.
                UNREADABLE.put(e.file().getFileName().toString().toLowerCase(Locale.ROOT), shown);
                STARTUP_NOTES.add(whose.isEmpty() ? "A waiting ID change could not be read: " + e.getMessage()
                        : unreadable(String.join(", ", whose), shown));
            });
            // All of them first, so that a failure in one can't let another spawn half changed.
            waiting.forEach(p -> markIfHalfChanged(files, p));
            for (Pending pending : waiting) {
                try {
                    run(server, queue, pending);
                    HALF_CHANGED.remove(pending.alias.toLowerCase(Locale.ROOT));
                } catch (Refused | IOException | RuntimeException e) {
                    LOGGER.error("[id-migration] {} {} was not done, and is tried again at the next start: {}",
                            pending.kind, pending.alias, e.getMessage(), e instanceof Refused ? null : e);
                    pending.lastProblem = String.valueOf(e.getMessage());
                    try {
                        queue.put(pending);
                    } catch (IOException full) {
                        LOGGER.error("[id-migration] could not note the problem of {}", pending.alias, full);
                    }
                    markIfHalfChanged(files, pending);
                    STARTUP_NOTES.add("The ID change for " + pending.alias + " was not done: " + pending.lastProblem + " "
                            + (mustNotSpawn(pending.alias) ? halfChanged(pending)
                            : "It is tried again at the next start. To call it off: /bot admin move_id_cancel " + pending.alias));
                }
            }
        } catch (IOException | RuntimeException e) {
            // Never stop the server from starting over this.
            LOGGER.error("[id-migration] the waiting ID changes could not be handled", e);
            STARTUP_NOTES.add("A waiting ID change could not be handled: " + e.getMessage());
        }
    }

    /** Only for a change that is still waiting: a finished one keeps its manifest for the undo. */
    private static void markIfHalfChanged(FrenIdMoveFiles files, Pending pending) {
        boolean half;
        try {
            half = started(files, pending);
        } catch (IOException badName) {
            half = false; // no change of ours has such a folder
        }
        String key = pending.alias.toLowerCase(Locale.ROOT);
        if (half) {
            HALF_CHANGED.add(key);
        } else {
            HALF_CHANGED.remove(key);
        }
    }

    /** True when a start began changing files and neither finished nor put them back. */
    private static boolean started(FrenIdMoveFiles files, Pending pending) throws IOException {
        return pending.backup != null && Files.isRegularFile(files.backup(pending.backup).resolve(FrenIdMoveFiles.MANIFEST));
    }

    private static String halfChanged(Pending pending) {
        return "The ID change of " + pending.alias + " stopped part-way and its files could not be put back, so it can't be spawned or called off yet. "
                + "The server log says why. Fix that and restart: the files are put back first. The originals are in the world folder, under frens/id-migration-backup/" + pending.backup + ".";
    }

    private static void run(MinecraftServer server, FrenIdMoveQueue queue, Pending pending) throws IOException, Refused {
        FrenIdMoveFiles files = files(server);
        String alias = pending.alias;
        if (started(files, pending)) {
            // The last start died part-way. Nothing has loaded yet, so take it back and begin again.
            LOGGER.warn("[id-migration] the change of {} was interrupted; putting its files back first", alias);
            List<String> lost = files.putBack(files.backup(pending.backup), pending.kind == Kind.MOVE ? "move" : "undo", alias,
                    pending.fromId, pending.toId, finish(server, files, queue, pending));
            if (!lost.isEmpty()) {
                LOGGER.warn("[id-migration] {}: these had no backup copy left and are gone: {}", alias, lost);
                STARTUP_NOTES.add("The ID change of " + alias + " had stopped part-way and was put back. These files had no backup copy left and are gone: "
                        + String.join(", ", lost) + ".");
            }
        }
        pending.lastProblem = null;
        UUID now = createFakePlayer.uuidItWouldSpawnWith(alias, server);
        if (now == null || !now.toString().equals(pending.fromId)) {
            throw new Refused(alias + " has the ID " + now + " now, not " + pending.fromId + ".");
        }
        if (files.isDead(alias, pending.fromId)) {
            throw new Refused(alias + " is dead. Bring it back first.");
        }
        refuseShared(server, alias, pending.fromId);
        Path undoneMove = pending.kind == Kind.UNDO ? files.backup(pending.moveBackup) : null;
        List<Change> changes;
        if (undoneMove == null) {
            changes = files.planMove(alias, pending.fromId, pending.toId);
        } else {
            FrenIdMoveFiles.Manifest manifest = FrenIdMoveFiles.readManifest(undoneMove.resolve(FrenIdMoveFiles.MANIFEST));
            if (manifest == null) {
                throw new IOException("the backup of the move is missing: " + undoneMove);
            }
            if (!alias.equalsIgnoreCase(manifest.alias) || !pending.fromId.equals(manifest.newId) || !pending.toId.equals(manifest.oldId)) {
                throw new IOException("the backup in " + undoneMove + " is of another move");
            }
            changes = files.planUndo(new FrenIdMoveFiles.SavedMove(undoneMove, manifest));
        }
        pending.backup = net.wcfcarolina13.GameAI.services.BotAliasFileName.sanitize(alias) + "-" + pending.fromId + "-" + STAMP.format(Instant.now());
        queue.put(pending);
        Path backup = files.backup(pending.backup);
        files.apply(undoneMove == null ? "move" : "undo", alias, pending.fromId, pending.toId, changes,
                undoneMove == null ? List.of() : files.playerFiles(pending.toId), backup,
                System.currentTimeMillis(), finish(server, files, queue, pending));
        int fields = changes.stream().flatMap(c -> c.fields().values().stream()).mapToInt(Integer::intValue).sum();
        LOGGER.info("[id-migration] {} {} {} -> {} files={} fields={} backup={}", pending.kind == Kind.MOVE ? "moved" : "undone",
                alias, pending.fromId, pending.toId, changes.size(), fields, backup);
        STARTUP_NOTES.add(pending.kind == Kind.MOVE
                ? alias + " now has its own ID, " + pending.toId + ". If it isn't here, use /bot spawn " + alias + " admin."
                : "The ID move of " + alias + " was undone. It has the ID " + pending.toId + " again.");
    }

    /** The settings, the check that the new ID holds, and closing the queue; and taking those back. */
    private static FrenIdMoveFiles.Finish finish(MinecraftServer server, FrenIdMoveFiles files, FrenIdMoveQueue queue,
                                                 Pending pending) throws IOException {
        String alias = pending.alias;
        Path undoneMark = pending.kind == Kind.UNDO ? files.backup(pending.moveBackup).resolve(FrenIdMoveFiles.UNDONE) : null;
        return new FrenIdMoveFiles.Finish() {
            @Override
            public void run() throws IOException {
                saveProfile(alias, pending.toId);
                forgetLoadedStores();
                UUID now = createFakePlayer.uuidItWouldSpawnWith(alias, server);
                if (now == null || !now.toString().equals(pending.toId)) {
                    throw new IOException("the saves in this world still give " + alias + " the ID " + now);
                }
                if (undoneMark != null) {
                    Files.writeString(undoneMark, pending.backup);
                }
                queue.remove(alias);
            }

            @Override
            public void rollBack() throws IOException {
                if (pending.toId.equals(Frens.CONFIG.getBotProfileUuid(alias))) {
                    saveProfile(alias, pending.fromId);
                }
                forgetLoadedStores();
                if (undoneMark != null) {
                    Files.deleteIfExists(undoneMark);
                }
            }
        };
    }

    private static void saveProfile(String alias, String id) throws IOException {
        Frens.CONFIG.setBotProfile(alias, id);
        Frens.CONFIG.save();
        if (!Frens.CONFIG.isBotProfileSaved(alias, id)) {
            throw new IOException("the settings file could not be saved");
        }
    }

    /** In singleplayer these files were read for the last world and are still in memory. */
    private static void forgetLoadedStores() {
        BotDeathRecordService.reloadFromDisk();
        BotHomeService.reloadFromDisk();
        FishingSessionService.reloadFromDisk();
        HuntSessionService.reloadFromDisk();
    }

    public static void onRealPlayerJoin(ServerPlayerEntity player) {
        if (STARTUP_NOTES.isEmpty() || !BotAccessGate.isServerAdmin(player)) {
            return;
        }
        for (String note : STARTUP_NOTES) {
            // Not through ChatUtils: it looks the player up in the player list, and a joining player isn't in it yet.
            player.sendMessage(Text.literal(note).formatted(Formatting.GRAY), false);
        }
        STARTUP_NOTES.clear();
        try {
            new FrenIdMoveNotes(world(player.getEntityWorld().getServer())).told();
        } catch (IOException e) {
            LOGGER.warn("[id-migration] the notes were told but could not be cleared, so they come again", e);
        }
    }
}

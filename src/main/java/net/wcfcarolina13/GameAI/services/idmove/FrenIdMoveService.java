package net.wcfcarolina13.GameAI.services.idmove;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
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

    private FrenIdMoveService() {}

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
            List<Path> kept = files.playerFiles(fren.id());
            if (!kept.isEmpty()) {
                Path world = world(server);
                say(source, "These stay with the player's account: " + String.join(", ", kept.stream()
                        .map(p -> world.relativize(p).toString()).toList()) + ".");
                if (kept.get(0).toString().endsWith(".dat")) {
                    say(source, "Frens can't tell who saved " + world.relativize(kept.get(0)) + " last. If the real player has never "
                            + "joined this server, it holds " + fren.alias() + "'s items and position, and they would start with them. "
                            + "In that case delete that file after the move.");
                }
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
            if (confirm) {
                queue(source, fren, Kind.UNDO, move.manifest().oldId(), move.dir().getFileName().toString());
                say(source, "The move of " + when + " will be undone the next time this world starts. " + loss + " Restart the server now "
                        + "(in singleplayer, quit to the title screen and open the world again).");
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
            say(source, "It will share an ID with that player's account again.");
            say(source, "To go ahead: /bot admin move_id_undo " + fren.alias() + " confirm. It happens at the next restart.");
            return 1;
        });
    }

    public static int cancel(ServerCommandSource source, String name) {
        return answer(source, () -> {
            FrenIdMoveQueue queue = new FrenIdMoveQueue(world(source.getServer()));
            Pending pending = queue.get(name);
            if (pending == null) {
                throw new Refused("No ID change is waiting for " + name + ".");
            }
            if (started(files(source.getServer()), pending)) {
                throw new Refused("That change was interrupted part-way, so it can't be called off. Restart to let it finish.");
            }
            queue.remove(name);
            LOGGER.info("[id-migration] {} cancelled by {}", pending.alias, source.getName());
            say(source, "Called off. " + pending.alias + " keeps the ID " + pending.fromId + ". Bring it back with /bot spawn " + pending.alias + ".");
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
        Pending pending = new FrenIdMoveQueue(world(server)).get(alias);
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

    private static void queue(ServerCommandSource source, Fren fren, Kind kind, String toId, String moveBackup) throws IOException {
        Pending pending = new Pending();
        pending.kind = kind;
        pending.alias = fren.alias();
        pending.fromId = fren.id();
        pending.toId = toId;
        pending.moveBackup = moveBackup;
        pending.queuedAtMs = System.currentTimeMillis();
        pending.queuedBy = source.getName();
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
        try {
            FrenIdMoveQueue queue = new FrenIdMoveQueue(world(server));
            for (Pending pending : queue.all()) {
                try {
                    run(server, queue, pending);
                } catch (Refused | IOException | RuntimeException e) {
                    LOGGER.error("[id-migration] {} {} was not done, and is tried again at the next start: {}",
                            pending.kind, pending.alias, e.getMessage(), e instanceof Refused ? null : e);
                    STARTUP_NOTES.add("The ID change for " + pending.alias + " was not done: " + e.getMessage()
                            + " It is tried again at the next start. To call it off: /bot admin move_id_cancel " + pending.alias);
                    pending.lastProblem = e.getMessage();
                    queue.put(pending);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Never stop the server from starting over this.
            LOGGER.error("[id-migration] the waiting ID changes could not be handled", e);
            STARTUP_NOTES.add("A waiting ID change could not be handled: " + e.getMessage());
        }
    }

    /** True when an earlier start began changing files and the server died before it was done. */
    private static boolean started(FrenIdMoveFiles files, Pending pending) {
        return pending.backup != null && Files.isRegularFile(files.backups().resolve(pending.backup).resolve(FrenIdMoveFiles.MANIFEST));
    }

    private static void run(MinecraftServer server, FrenIdMoveQueue queue, Pending pending) throws IOException, Refused {
        FrenIdMoveFiles files = files(server);
        String alias = pending.alias;
        boolean resumed = started(files, pending);
        if (!resumed) {
            UUID now = createFakePlayer.uuidItWouldSpawnWith(alias, server);
            if (now == null || !now.toString().equals(pending.fromId)) {
                throw new Refused(alias + " has the ID " + now + " now, not " + pending.fromId + ".");
            }
            if (files.isDead(alias, pending.fromId)) {
                throw new Refused(alias + " is dead. Bring it back first.");
            }
            refuseShared(server, alias, pending.fromId);
        }
        Path undoneMove = pending.kind == Kind.UNDO ? files.backups().resolve(pending.moveBackup) : null;
        List<Change> changes;
        if (undoneMove == null) {
            changes = files.planMove(alias, pending.fromId, pending.toId);
        } else {
            FrenIdMoveFiles.Manifest manifest = FrenIdMoveFiles.readManifest(undoneMove.resolve(FrenIdMoveFiles.MANIFEST));
            if (manifest == null) {
                throw new IOException("the backup of the move is missing: " + undoneMove);
            }
            changes = files.planUndo(new FrenIdMoveFiles.SavedMove(undoneMove, manifest));
        }
        if (!resumed) {
            pending.backup = net.wcfcarolina13.GameAI.services.BotAliasFileName.sanitize(alias) + "-" + pending.fromId + "-" + STAMP.format(Instant.now());
            queue.put(pending);
        }
        Path backup = files.backups().resolve(pending.backup);
        files.apply(undoneMove == null ? "move" : "undo", alias, pending.fromId, pending.toId, changes, backup, resumed,
                System.currentTimeMillis(), new FrenIdMoveFiles.Finish() {
                    @Override
                    public void run() throws IOException {
                        Frens.CONFIG.setBotProfile(alias, pending.toId);
                        Frens.CONFIG.save();
                        if (!Frens.CONFIG.isBotProfileSaved(alias, pending.toId)) {
                            throw new IOException("the settings file could not be saved");
                        }
                        forgetLoadedStores();
                        UUID now = createFakePlayer.uuidItWouldSpawnWith(alias, server);
                        if (now == null || !now.toString().equals(pending.toId)) {
                            throw new IOException("the saves in this world still give " + alias + " the ID " + now);
                        }
                        if (undoneMove != null) {
                            Files.writeString(undoneMove.resolve(FrenIdMoveFiles.UNDONE), backup.getFileName().toString());
                        }
                        queue.remove(alias);
                    }

                    @Override
                    public void rollBack() {
                        Frens.CONFIG.setBotProfile(alias, pending.fromId);
                        Frens.CONFIG.save();
                        forgetLoadedStores();
                        if (undoneMove != null) {
                            try {
                                Files.deleteIfExists(undoneMove.resolve(FrenIdMoveFiles.UNDONE));
                            } catch (IOException e) {
                                LOGGER.warn("[id-migration] could not remove the undone mark in {}", undoneMove);
                            }
                        }
                    }
                });
        int fields = changes.stream().flatMap(c -> c.fields().values().stream()).mapToInt(Integer::intValue).sum();
        LOGGER.info("[id-migration] {} {} {} -> {} files={} fields={} backup={}", pending.kind == Kind.MOVE ? "moved" : "undone",
                alias, pending.fromId, pending.toId, changes.size(), fields, backup);
        STARTUP_NOTES.add(pending.kind == Kind.MOVE
                ? alias + " now has its own ID, " + pending.toId + ". If it isn't here, use /bot spawn " + alias + "."
                : "The ID move of " + alias + " was undone. It has the ID " + pending.toId + " again.");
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
            ChatUtils.sendSystemMessage(player.getCommandSource(), note);
        }
        STARTUP_NOTES.clear();
    }
}

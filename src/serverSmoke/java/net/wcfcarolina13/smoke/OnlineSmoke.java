package net.wcfcarolina13.smoke;

import net.minecraft.item.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerConfigEntry;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.WorldSavePath;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.GameAI.services.BotInventoryStorageService;
import net.wcfcarolina13.GameAI.services.BotWorldStateService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The bot ID checks of ./gradlew serverSmokeOnline. The server runs in online mode and the stand-in
 * for Mojang has a made-up account for every name. Each bot name has a full stop, which no real
 * account can have. Every problem is collected, so one run shows all of them.
 */
final class OnlineSmoke {
    /** Below the stand-in's answering time (SLOW_ANSWER_SECONDS in server_smoke.py). */
    private static final long SPAWN_LIMIT_MS = 1000;
    private static final int WAIT_TICKS = 400;
    private static final UUID SETTINGS_ID = UUID.fromString("aaaaaaaa-0000-3000-8000-00000000000a");
    private static final UUID PLAYER_ID = UUID.fromString("bbbbbbbb-0000-3000-8000-00000000000b");

    private interface Step {
        /** True when done; asked again next tick until then. */
        boolean done(MinecraftServer server) throws Exception;
    }

    private final Deque<Step> steps = new ArrayDeque<>();
    private final List<String> problems = new ArrayList<>();
    private final List<String> report;
    private int waited;

    OnlineSmoke(List<String> report) {
        this.report = report;
        switch (Integer.getInteger("frens.smoke.phase", 1)) {
            case 1 -> {
                identities();
                queueMove();
            }
            case 2 -> afterMove();
            case 3 -> queueUndo();
            default -> afterUndo();
        }
    }

    private void identities() {
        visit("New.Bot", bot -> {
            expectNot(bot, account(bot), "a new bot took the account ID that Mojang gave for its name");
            expect(bot, savedId("New.Bot"), "a new bot's ID is not the one saved in the settings");
        });
        visit("New.Bot", bot -> expect(bot, savedId("New.Bot"), "a bot's ID changed on its second spawn"));

        act(server -> server.getApiServices().nameToIdCache().add(new PlayerConfigEntry(PLAYER_ID, "Known.Player")));
        visit("Known.Player", bot -> expectNot(bot, PLAYER_ID, "a new bot took the ID of a player in the name cache"));

        visit("No.Session", bot -> expectNot(bot, account(bot), "a new bot took an account ID from the fallback lookup"));

        act(server -> Frens.CONFIG.setBotProfile("Settled.Bot", SETTINGS_ID.toString()));
        visit("Settled.Bot", bot -> expect(bot, SETTINGS_ID, "a bot did not get the ID in the settings"));

        // A bot that has been living under its account's ID while the settings hold another one. It
        // also has an older inventory from its life under the settings' ID.
        act(server -> Frens.CONFIG.setBotProfile("Lived.Bot", account("Lived.Bot").toString()));
        visit("Lived.Bot", bot -> {
            expect(bot, account(bot), "setting up the bot with an account ID failed");
            bot.getInventory().setStack(0, new ItemStack(Items.DIRT));
            BotInventoryStorageService.save(bot);
            copyToOlderSnapshot(bot, SETTINGS_ID);
            bot.getInventory().setStack(0, new ItemStack(Items.DIAMOND));
        });
        act(server -> Frens.CONFIG.getBotGameProfile().clear());
        visit("Lived.Bot", bot -> {
            expect(bot, account(bot), "a bot living under an account ID lost it when the settings had no ID");
            expect(bot, savedId("Lived.Bot"), "the ID of a bot the settings did not know was not saved there");
        });
        act(server -> Frens.CONFIG.setBotProfile("Lived.Bot", SETTINGS_ID.toString()));
        visit("Lived.Bot", bot -> {
            expect(bot, account(bot), "a bot living under an account ID lost it, and the data stored under it");
            if (!bot.getInventory().getStack(0).isOf(Items.DIAMOND)) {
                problems.add("Lived.Bot came back with " + bot.getInventory().getStack(0) + ", not its diamond");
            }
        });

        // Death with Auto Respawn off deletes the bot's inventory snapshots and player data.
        act(server -> Frens.CONFIG.getOrCreateBotControl("Lived.Bot", BotWorldStateService.currentWorldKey(server))
                .setAutoRespawnOnDeath(false));
        spawn("Lived.Bot");
        settle(80); // vanilla protects a player whose client has not loaded yet for 60 ticks
        act(server -> bot(server, "Lived.Bot").kill(server.getOverworld()));
        steps.add(server -> bot(server, "Lived.Bot") == null);
        visit("Lived.Bot", bot -> expect(bot, account(bot), "a bot living under an account ID lost it by dying"));

        // A bot that died before death records held an ID: only its conversation memory is left.
        act(server -> {
            UUID id = account("Dead.Bot");
            Path memory = server.getSavePath(WorldSavePath.ROOT).resolve("frens/souls/v1/" + id);
            Files.createDirectories(memory);
            Files.writeString(memory.resolve("mind.json"), "{}");
            server.getApiServices().nameToIdCache().add(new PlayerConfigEntry(id, "Dead.Bot"));
            Frens.CONFIG.setBotProfile("Dead.Bot", SETTINGS_ID.toString());
        });
        visit("Dead.Bot", bot -> expect(bot, account(bot), "a bot was not found by its conversation memory"));
    }

    // ── The ID move and its undo (/bot admin move_id), over four starts of the same world ──

    private static final String MOVED = "Moved.Bot";
    /** What the bot's memory folder holds: its own ID, and the player's with the same ID as the bot. */
    private static final String MEMORY = "{\"playerMemories\":[{\"playerId\":\"%1$s\",\"fact\":\"likes cake\"}],"
            + "\"threads\":[{\"askerBotId\":\"%1$s\",\"question\":\"cake?\"}]}";

    /** Start 1: a bot as 1.1.316 left it, living under its name's account ID. */
    private void queueMove() {
        act(server -> {
            Frens.CONFIG.setBotProfile(MOVED, account(MOVED).toString());
            Path memory = soul(server, account(MOVED));
            Files.createDirectories(memory);
            Files.writeString(memory.resolve("mind.json"), MEMORY.formatted(account(MOVED)));
        });
        spawn(MOVED);
        act(server -> {
            ServerPlayerEntity bot = bot(server, MOVED);
            expect(bot, account(MOVED), "setting up the bot to move failed");
            bot.getInventory().setStack(0, new ItemStack(Items.DIAMOND));
            ServerSmoke.execute(server, "bot admin move_id " + MOVED);
            check(bot(server, MOVED) != null && !Files.exists(server.getSavePath(WorldSavePath.ROOT).resolve("frens/id-migration")),
                    "the dry run of move_id changed something");
            ServerSmoke.execute(server, "bot admin move_id " + MOVED + " confirm");
        });
        steps.add(server -> bot(server, MOVED) == null);
    }

    /** Start 2: the move has run. */
    private void afterMove() {
        act(server -> {
            UUID old = account(MOVED);
            UUID now = savedId(MOVED);
            report.add("after the move " + MOVED + " has " + now + ", account " + old);
            check(!old.equals(now), "the settings still hold the account ID after the move");
            check(!Files.exists(snapshot(server, old)), "an inventory snapshot is still under the account ID");
            check(now.toString().equals(uuidTag(snapshot(server, now))), "the ID tag in the moved snapshot is not the new ID");
            check(!Files.exists(soul(server, old)), "the memory folder is still under the account ID");
            String mind = Files.readString(soul(server, now).resolve("mind.json"));
            check(mind.contains("\"askerBotId\":\"" + now) && mind.contains("\"playerId\":\"" + old),
                    "the bot's own ID did not change in its memory, or the player's did");
            check(Files.exists(server.getSavePath(WorldSavePath.PLAYERDATA).resolve(old + ".dat")),
                    "the player's .dat did not stay with the account ID");
            try (var files = Files.walk(server.getSavePath(WorldSavePath.ROOT).resolve("frens/id-migration-backup"))) {
                List<String> names = files.map(f -> f.getFileName().toString()).toList();
                check(names.contains("manifest.json") && names.contains("mind.json")
                        && names.contains(snapshot(server, old).getFileName().toString()), "the backup is not complete: " + names);
            }
        });
        visit(MOVED, bot -> {
            expect(bot, savedId(MOVED), "the moved bot did not spawn with its new ID");
            check(bot.getInventory().getStack(0).isOf(Items.DIAMOND), "the moved bot lost its diamond");
            bot.getInventory().setStack(1, new ItemStack(Items.EMERALD));
        });
    }

    /** Start 3: the new ID holds over another restart. */
    private void queueUndo() {
        visit(MOVED, bot -> {
            expectNot(bot, account(MOVED), "the moved bot went back to the account ID after a second restart");
            check(bot.getInventory().getStack(1).isOf(Items.EMERALD), "the moved bot lost what it got after the move");
        });
        act(server -> ServerSmoke.execute(server, "bot admin move_id_undo " + MOVED));
        act(server -> ServerSmoke.execute(server, "bot admin move_id_undo " + MOVED + " confirm"));
    }

    /** Start 4: the undo has run. */
    private void afterUndo() {
        visit(MOVED, bot -> {
            expect(bot, account(MOVED), "the undo did not give the bot its old ID back");
            check(bot.getInventory().getStack(0).isOf(Items.DIAMOND), "the undo did not restore the diamond");
            check(bot.getInventory().getStack(1).isEmpty(), "the undo kept an item from after the move");
        });
        act(server -> check(Files.readString(soul(server, account(MOVED)).resolve("mind.json"))
                .equals(MEMORY.formatted(account(MOVED))), "the undo did not restore the memory as it was"));
    }

    private void check(boolean ok, String problem) {
        if (!ok) {
            problems.add(problem);
        }
    }

    private static Path soul(MinecraftServer server, UUID id) {
        return server.getSavePath(WorldSavePath.ROOT).resolve("frens/souls/v1/" + id);
    }

    private static Path snapshot(MinecraftServer server, UUID id) {
        return BotInventoryStorageService.resolveInventoryPathForAliasUuid(server, MOVED, id.toString());
    }

    private static String uuidTag(Path snapshot) throws IOException {
        return net.minecraft.nbt.NbtIo.readCompressed(snapshot, net.minecraft.nbt.NbtSizeTracker.ofUnlimitedBytes())
                .getString("Uuid").orElse(null);
    }

    /** One step of the run, on the server thread each tick. True when all are done. */
    boolean step(MinecraftServer server) throws Exception {
        if (steps.isEmpty()) {
            return true;
        }
        if (steps.peek().done(server)) {
            steps.remove();
            waited = 0;
        } else if (++waited > WAIT_TICKS) {
            problems.add("gave up waiting, with " + steps.size() + " steps left");
            return true;
        }
        return steps.isEmpty();
    }

    String verdict() {
        return problems.isEmpty() ? "PASS" : "FAIL " + String.join("; ", problems);
    }

    /** Spawns the bot, waits for it to settle, runs the check and despawns it. */
    private void visit(String name, Consumer<ServerPlayerEntity> check) {
        spawn(name);
        act(server -> {
            ServerPlayerEntity bot = bot(server, name);
            report.add(name + " spawned as " + bot.getUuid() + ", account " + account(name)
                    + ", settings " + Frens.CONFIG.getBotProfileUuid(name));
            check.accept(bot);
            ServerSmoke.execute(server, "bot despawn " + name);
        });
        steps.add(server -> bot(server, name) == null);
        settle(10);
    }

    private void spawn(String name) {
        act(server -> {
            long start = System.nanoTime();
            ServerSmoke.execute(server, "bot spawn " + name + " admin");
            long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
            if (ms >= SPAWN_LIMIT_MS) {
                problems.add("spawning " + name + " held the server thread for " + ms + " ms");
            }
        });
        steps.add(server -> bot(server, name) != null);
        settle(10);
    }

    private void settle(int ticks) {
        int[] waited = {0};
        steps.add(server -> ++waited[0] > ticks);
    }

    private interface Action {
        void run(MinecraftServer server) throws Exception;
    }

    private void act(Action action) {
        steps.add(server -> {
            action.run(server);
            return true;
        });
    }

    private void expect(ServerPlayerEntity bot, UUID id, String problem) {
        if (!bot.getUuid().equals(id)) {
            problems.add(problem);
        }
    }

    private void expectNot(ServerPlayerEntity bot, UUID id, String problem) {
        if (bot.getUuid().equals(id)) {
            problems.add(problem);
        }
    }

    private static ServerPlayerEntity bot(MinecraftServer server, String name) {
        return server.getPlayerManager().getPlayer(name) instanceof createFakePlayer bot ? bot : null;
    }

    private static UUID savedId(String name) {
        String saved = Frens.CONFIG.getBotProfileUuid(name);
        return saved == null ? null : UUID.fromString(saved);
    }

    private static UUID account(ServerPlayerEntity bot) {
        return account(bot.getGameProfile().name());
    }

    /** The made-up account the stand-in gives for a name; account_id in server_smoke.py. */
    private static UUID account(String name) {
        return UUID.nameUUIDFromBytes(("made-up account:" + name.toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.UTF_8));
    }

    private static void copyToOlderSnapshot(ServerPlayerEntity bot, UUID id) {
        MinecraftServer server = bot.getEntityWorld().getServer();
        String name = bot.getGameProfile().name();
        Path from = BotInventoryStorageService.resolveInventoryPathForAliasUuid(server, name, bot.getUuidAsString());
        Path to = BotInventoryStorageService.resolveInventoryPathForAliasUuid(server, name, id.toString());
        try {
            Files.copy(from, to);
            Files.setLastModifiedTime(to, FileTime.from(Instant.now().minus(Duration.ofDays(1))));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

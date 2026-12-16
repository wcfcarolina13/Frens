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

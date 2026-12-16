package net.wcfcarolina13.smoke;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerConfigEntry;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerCommonNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.Frens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Runs inside a throwaway dedicated server started by tools/server-smoke/server_smoke.py. Spawns one
 * bot, checks it is really there, checks and runs the /bot commands, removes the bot and stops the
 * server. The verdict goes to the file named by -Dfrens.smoke.result. Never part of the shipped jar.
 */
public final class ServerSmoke implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("frens.smoke");
    private static final String BOT = "Smokey";
    /** A bot named like a player the server already knows. */
    private static final String NAMESAKE = "Namesake";
    private static final UUID PLAYER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID SETTINGS_ID = UUID.fromString("aaaaaaaa-0000-3000-8000-00000000000a");

    private static final int SPAWN_AT = 20;
    private static final int CHECK_AT = 60;
    private static final int COMMANDS_AT = 61;
    private static final int SETTLE_TICKS = 40;

    private record Line(boolean run, String command, String why) {
        String child() {
            return command.split(" ")[1];
        }
    }

    private final List<String> report = new ArrayList<>();
    private List<Line> lines = List.of();
    private int tick;
    private int next;
    private int despawnAt = -1;
    private boolean finished;
    private final OnlineSmoke online = Boolean.getBoolean("frens.smoke.online") ? new OnlineSmoke(report) : null;

    @Override
    public void onInitialize() {
        startWatchdog(Integer.getInteger("frens.smoke.limitSeconds", 120));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (finished) {
                return;
            }
            try {
                step(server, tick++);
            } catch (Failure e) {
                finish(server, "FAIL " + e.getMessage());
            } catch (Throwable e) {
                LOGGER.info("smoke step threw", e);
                finish(server, "FAIL the check itself threw " + e);
            }
        });
    }

    private void step(MinecraftServer server, int now) throws Exception {
        if (online != null) {
            if (now >= SPAWN_AT && online.step(server)) {
                finish(server, online.verdict());
            }
            return;
        }
        if (now == SPAWN_AT) {
            execute(server, "bot spawn " + BOT + " admin");
            server.getApiServices().nameToIdCache().add(new PlayerConfigEntry(PLAYER_ID, NAMESAKE));
            execute(server, "bot spawn " + NAMESAKE + " admin");
        } else if (now == CHECK_AT) {
            checkBotPresent(server);
            checkPacketListener(bot(server));
            checkNamesake(server);
            execute(server, "bot despawn " + NAMESAKE);
        } else if (now == COMMANDS_AT) {
            lines = readLines();
            checkTree(server);
            execute(server, "bot debug on"); // lets the debug-only commands parse
        } else if (now > COMMANDS_AT && next < lines.size()) {
            Line line = lines.get(next++);
            checkParses(server, line);
            if (line.run()) {
                execute(server, line.command());
            }
            if (next == lines.size()) {
                despawnAt = now + SETTLE_TICKS;
            }
        } else if (despawnAt > 0 && now == despawnAt) {
            checkBotPresent(server);
            execute(server, "bot despawn " + BOT);
            // Its inventory was saved under another ID; off an online-mode server the settings win.
            Frens.CONFIG.setBotProfile(NAMESAKE, SETTINGS_ID.toString());
            execute(server, "bot spawn " + NAMESAKE + " admin");
        } else if (despawnAt > 0 && now == despawnAt + SETTLE_TICKS) {
            if (server.getPlayerManager().getPlayer(BOT) != null) {
                throw new Failure("the bot is still on the server after /bot despawn " + BOT);
            }
            ServerPlayerEntity namesake = server.getPlayerManager().getPlayer(NAMESAKE);
            if (namesake == null || !namesake.getUuid().equals(SETTINGS_ID)) {
                throw new Failure("a bot did not get the UUID the settings hold for it");
            }
            report.add("ran " + lines.stream().filter(Line::run).count() + " command lines, parsed "
                    + lines.size() + ", covering all " + lines.stream().map(Line::child).distinct().count()
                    + " direct children of /bot");
            lines.stream().filter(l -> !l.run()).forEach(l -> report.add("NOT-RUN /" + l.command() + " (" + l.why() + ")"));
            finish(server, "PASS");
        }
    }

    private static ServerPlayerEntity bot(MinecraftServer server) {
        return server.getPlayerManager().getPlayer(BOT);
    }

    private static void checkBotPresent(MinecraftServer server) {
        ServerPlayerEntity bot = bot(server);
        if (bot == null) {
            throw new Failure("the bot is not on the player list");
        }
        if (!(bot instanceof createFakePlayer)) {
            throw new Failure("the player named " + BOT + " is not a Frens bot");
        }
        if (bot.isRemoved() || !bot.isAlive() || bot.getEntityWorld().getEntity(bot.getUuid()) != bot) {
            throw new Failure("the bot is on the player list but not alive in the world");
        }
    }

    /** A new bot must not become a player the server already knows. */
    private static void checkNamesake(MinecraftServer server) {
        ServerPlayerEntity namesake = server.getPlayerManager().getPlayer(NAMESAKE);
        if (namesake == null) {
            throw new Failure("the bot named like a known player is not on the player list");
        }
        if (namesake.getUuid().equals(PLAYER_ID)) {
            throw new Failure("a new bot took the UUID of a known player with the same name");
        }
    }

    /** Polymer and similar mods ask the connection for its listener while packets are sent (aec91d7f). */
    private static void checkPacketListener(ServerPlayerEntity bot) throws IllegalAccessException {
        ClientConnection connection = null;
        for (Field field : ServerCommonNetworkHandler.class.getDeclaredFields()) {
            if (ClientConnection.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                connection = (ClientConnection) field.get(bot.networkHandler);
            }
        }
        if (connection == null) {
            throw new Failure("could not find the bot's connection");
        }
        if (connection.getPacketListener() != bot.networkHandler) {
            throw new Failure("the bot's fake connection returns " + connection.getPacketListener()
                    + " as its packet listener, not the bot's handler (Polymer crashes on this)");
        }
    }

    /**
     * /bot ends in a catch-all argument, so a misplaced command still "parses" there. Compare the
     * live children of /bot with the list instead.
     */
    private void checkTree(MinecraftServer server) {
        CommandNode<ServerCommandSource> root = server.getCommandManager().getDispatcher().getRoot().getChild("bot");
        if (root == null) {
            throw new Failure("/bot is not registered");
        }
        TreeSet<String> live = new TreeSet<>();
        for (CommandNode<ServerCommandSource> child : root.getChildren()) {
            if (child instanceof LiteralCommandNode) {
                live.add(child.getName());
            }
        }
        TreeSet<String> listed = new TreeSet<>();
        lines.forEach(l -> listed.add(l.child()));
        for (String name : listed) {
            if (!live.contains(name)) {
                String found = find(root, name, "/bot");
                throw new Failure("/bot " + name + " is not registered under /bot"
                        + (found == null ? "" : ", it is registered as " + found));
            }
        }
        live.removeAll(listed);
        if (!live.isEmpty()) {
            throw new Failure("no line in smoke-commands.txt for /bot " + String.join(", /bot ", live));
        }
    }

    private static String find(CommandNode<ServerCommandSource> node, String name, String path) {
        for (CommandNode<ServerCommandSource> child : node.getChildren()) {
            String here = path + " " + child.getUsageText();
            if (child instanceof LiteralCommandNode && child.getName().equals(name)) {
                return here;
            }
            String deeper = find(child, name, here);
            if (deeper != null) {
                return deeper;
            }
        }
        return null;
    }

    private static void checkParses(MinecraftServer server, Line line) {
        ParseResults<ServerCommandSource> parse = parse(server, line.command());
        String stuckAt = parse.getReader().getRemaining();
        if (!stuckAt.isEmpty()) {
            throw new Failure("/" + line.command() + " does not parse, stuck at '" + stuckAt + "' "
                    + parse.getExceptions().values());
        }
        List<ParsedCommandNode<ServerCommandSource>> nodes = parse.getContext().getNodes();
        if (nodes.size() < 2 || !(nodes.get(1).getNode() instanceof LiteralCommandNode)) {
            throw new Failure("/" + line.command() + " falls through to the catch-all argument of /bot");
        }
        if (parse.getContext().getCommand() == null) {
            throw new Failure("/" + line.command() + " parses but is not a complete command");
        }
    }

    private static ParseResults<ServerCommandSource> parse(MinecraftServer server, String command) {
        CommandDispatcher<ServerCommandSource> dispatcher = server.getCommandManager().getDispatcher();
        return dispatcher.parse(command, server.getCommandSource());
    }

    static void execute(MinecraftServer server, String command) {
        LOGGER.info("run /{}", command);
        try {
            int result = server.getCommandManager().getDispatcher().execute(parse(server, command));
            LOGGER.info("result {} /{}", result, command);
        } catch (Throwable e) {
            LOGGER.info("command threw", e);
            throw new Failure("/" + command + " threw " + e);
        }
    }

    private static List<Line> readLines() throws IOException {
        List<Line> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                ServerSmoke.class.getResourceAsStream("/smoke-commands.txt"), StandardCharsets.UTF_8))) {
            for (String raw; (raw = in.readLine()) != null; ) {
                if (raw.isBlank() || raw.startsWith("#")) {
                    continue;
                }
                String[] parts = raw.split("\\|", -1);
                out.add(new Line(parts[0].trim().equals("RUN"), parts[1].trim(), parts[2].trim()));
            }
        }
        return out;
    }

    private void finish(MinecraftServer server, String verdict) {
        finished = true;
        report.add(0, verdict);
        try {
            Files.write(Path.of(System.getProperty("frens.smoke.result", "smoke-result.txt")), report);
        } catch (IOException e) {
            LOGGER.error("could not write the smoke result", e);
        }
        LOGGER.info("smoke verdict: {}", verdict);
        server.stop(false);
    }

    /** Last resort if the launcher script dies: the server never outlives the limit. */
    private static void startWatchdog(int seconds) {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(seconds * 1000L);
            } catch (InterruptedException e) {
                return;
            }
            System.err.println("smoke watchdog: " + seconds + " s limit reached, halting");
            Runtime.getRuntime().halt(2);
        }, "smoke-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }
}

package net.wcfcarolina13.GameAI.services;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.wcfcarolina13.Entity.createFakePlayer;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;
import net.wcfcarolina13.TickGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Delivers a one-time per-player, per-world chat tip from one fren explaining that players can
 * ask a fren how anything in Frens works (by name, with "Bots, ...", or with the listening key).
 *
 * <p>Works even with AI chat disabled (Guide answers need no AI). Text only, no voice clip.
 * Never fires mid-combat or while another bot is speaking (checks combat state and
 * {@link SpeechFloorService}).
 *
 * <p>Threading: all mutable state is touched on the server thread only; file saves are
 * serialized onto a single async {@link CompletableFuture} chain and joined on server stop.
 */
public final class FirstTimeHowToTipService {

    private static final Logger LOGGER = LoggerFactory.getLogger("frens");
    private static final int CHECK_INTERVAL_TICKS = 20;

    private static final class PendingTip {
        final UUID preferredBotId;
        final FirstTimeHowToTipPolicy.Trigger trigger;
        final long eligibleAtMs;
        FirstTimeHowToTipPolicy.GateVerdict lastLoggedDeferral;

        PendingTip(UUID preferredBotId, FirstTimeHowToTipPolicy.Trigger trigger, long eligibleAtMs) {
            this.preferredBotId = preferredBotId;
            this.trigger = trigger;
            this.eligibleAtMs = eligibleAtMs;
        }
    }

    private static final Set<UUID> SEEN = new HashSet<>();
    private static final Map<UUID, PendingTip> PENDING = new HashMap<>();
    private static Path receiptsPath;
    private static CompletableFuture<Void> saves = CompletableFuture.completedFuture(null);
    private static volatile boolean registered = false;

    private FirstTimeHowToTipService() {
    }

    public static void registerOnce() {
        if (registered) {
            return;
        }
        registered = true;

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            saves = CompletableFuture.completedFuture(null);
            SEEN.clear();
            PENDING.clear();
            receiptsPath = server.getSavePath(WorldSavePath.ROOT).resolve(FirstTimeHowToTipStore.FILE_RELATIVE);
            try {
                SEEN.addAll(FirstTimeHowToTipStore.loadSeen(receiptsPath));
            } catch (Throwable ex) {
                LOGGER.warn("[first-time-tip] could not read receipts: {}", ex.toString());
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            try {
                saves.join();
            } catch (Throwable ex) {
                LOGGER.warn("[first-time-tip] failed waiting for receipt save on shutdown: {}", ex.toString());
            } finally {
                saves = CompletableFuture.completedFuture(null);
                SEEN.clear();
                PENDING.clear();
                receiptsPath = null;
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID playerId = handler.player.getUuid();
            server.execute(() -> PENDING.remove(playerId));
        });

        ServerTickEvents.END_SERVER_TICK.register(TickGuard.endTick(
                "FirstTimeHowToTipService::onServerTick", FirstTimeHowToTipService::onServerTick));
    }

    /** Server thread only. Called when {@code bot} greets {@code player}. */
    public static void noteGreeting(ServerPlayerEntity player, ServerPlayerEntity bot) {
        arm(player, bot, FirstTimeHowToTipPolicy.Trigger.GREETING);
    }

    /** Server thread only. Called when {@code player} issues a command to {@code bot}. */
    public static void notePlayerCommand(ServerPlayerEntity player, ServerPlayerEntity bot) {
        arm(player, bot, FirstTimeHowToTipPolicy.Trigger.COMMAND);
    }

    private static void arm(ServerPlayerEntity player,
                            ServerPlayerEntity bot,
                            FirstTimeHowToTipPolicy.Trigger trigger) {
        boolean validPlayer = player != null && !player.isRemoved() && !(player instanceof createFakePlayer);
        boolean validBot = bot != null && !bot.isRemoved() && BotEventHandler.isRegisteredBot(bot);
        if (!validPlayer || !validBot) {
            return;
        }
        UUID playerId = player.getUuid();
        if (!FirstTimeHowToTipPolicy.shouldArmPending(
                SEEN.contains(playerId), PENDING.containsKey(playerId), true, true)) {
            return;
        }
        long eligibleAt = System.currentTimeMillis() + FirstTimeHowToTipPolicy.DELIVERY_DELAY_MS;
        PENDING.put(playerId, new PendingTip(bot.getUuid(), trigger, eligibleAt));
        LOGGER.debug("[first-time-tip] armed player={} bot={} trigger={}",
                player.getName().getString(), bot.getName().getString(), trigger.label());
    }

    private static void onServerTick(MinecraftServer server) {
        if (PENDING.isEmpty() || server.getTicks() % CHECK_INTERVAL_TICKS != 0) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (UUID playerId : new ArrayList<>(PENDING.keySet())) {
            PendingTip tip = PENDING.get(playerId);
            if (tip == null) {
                continue;
            }
            if (SEEN.contains(playerId)) {
                PENDING.remove(playerId);
                continue;
            }
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerId);
            boolean playerAvailable = player != null && !player.isRemoved() && player.isAlive() && !player.isSleeping();

            ServerPlayerEntity speaker = playerAvailable ? resolveSpeaker(server, player, tip.preferredBotId) : null;
            boolean botAvailable = speaker != null;
            boolean inCombat = (playerAvailable && isPlayerInCombat(player))
                    || (botAvailable && isBotInCombat(speaker));
            boolean speechFloorOpen = SpeechFloorService.isFloorOpen(
                    playerId, SpeechFloorPolicy.Source.SCRIPTED_AMBIENT);

            FirstTimeHowToTipPolicy.GateVerdict verdict = FirstTimeHowToTipPolicy.evaluateGate(
                    SEEN.contains(playerId),
                    nowMs,
                    tip.eligibleAtMs,
                    playerAvailable,
                    botAvailable,
                    inCombat,
                    speechFloorOpen);

            if (verdict == FirstTimeHowToTipPolicy.GateVerdict.ALREADY_SEEN) {
                PENDING.remove(playerId);
                continue;
            }
            if (verdict != FirstTimeHowToTipPolicy.GateVerdict.DELIVER) {
                if (verdict != FirstTimeHowToTipPolicy.GateVerdict.WAITING_DELAY
                        && tip.lastLoggedDeferral != verdict) {
                    tip.lastLoggedDeferral = verdict;
                    LOGGER.debug("[first-time-tip] deferred player={} reason={}",
                            player != null ? player.getName().getString() : playerId, verdict);
                }
                continue;
            }

            // Deliver once and persist per player per world.
            PENDING.remove(playerId);
            if (!SEEN.add(playerId)) {
                continue;
            }
            deliverTip(player, speaker, tip.trigger);
            persistSeenAsync();
        }
    }

    private static void deliverTip(ServerPlayerEntity player,
                                   ServerPlayerEntity speaker,
                                   FirstTimeHowToTipPolicy.Trigger trigger) {
        String botName = speaker.getName().getString();
        FirstTimeHowToTipPolicy.TipParts parts = FirstTimeHowToTipPolicy.buildTipParts(botName);
        MutableText text = Text.literal(parts.beforeKey())
                .append(Text.keybind(FirstTimeHowToTipPolicy.LISTENING_KEY_TRANSLATION))
                .append(Text.literal(parts.afterKey()));
        player.sendMessage(text, false);
        SpeechFloorService.noteSpeech(player.getUuid(), SpeechFloorPolicy.Source.SCRIPTED_AMBIENT);
        LOGGER.info("[first-time-tip] delivered player={} bot={} trigger={}",
                player.getName().getString(), botName, trigger.label());
    }

    private static void persistSeenAsync() {
        Path destination = receiptsPath;
        if (destination == null) {
            return;
        }
        Set<UUID> snapshot = new HashSet<>(SEEN);
        saves = saves.thenRunAsync(() -> {
            try {
                FirstTimeHowToTipStore.saveSeen(destination, snapshot);
            } catch (Throwable ex) {
                LOGGER.warn("[first-time-tip] could not save receipts: {}", ex.toString());
            }
        });
    }

    private static ServerPlayerEntity resolveSpeaker(MinecraftServer server,
                                                     ServerPlayerEntity player,
                                                     UUID preferredBotId) {
        if (preferredBotId != null) {
            ServerPlayerEntity preferred = server.getPlayerManager().getPlayer(preferredBotId);
            if (isEligibleSpeaker(player, preferred)) {
                return preferred;
            }
        }
        ServerPlayerEntity best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        List<ServerPlayerEntity> bots = BotEventHandler.getRegisteredBots(server);
        for (ServerPlayerEntity bot : bots) {
            if (!isEligibleSpeaker(player, bot)) {
                continue;
            }
            double distSq = bot.squaredDistanceTo(player);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                best = bot;
            }
        }
        return best;
    }

    private static boolean isEligibleSpeaker(ServerPlayerEntity player, ServerPlayerEntity bot) {
        if (bot == null || bot.isRemoved() || !bot.isAlive() || bot.isSleeping()) {
            return false;
        }
        if (!BotEventHandler.isRegisteredBot(bot)) {
            return false;
        }
        if (bot.getEntityWorld() != player.getEntityWorld()) {
            return false;
        }
        return bot.squaredDistanceTo(player) <= FirstTimeHowToTipPolicy.MAX_RANGE_SQ;
    }

    private static boolean isPlayerInCombat(ServerPlayerEntity player) {
        return player.hurtTime > 0 || player.getAttacker() != null || player.getAttacking() != null;
    }

    private static boolean isBotInCombat(ServerPlayerEntity bot) {
        return bot.hurtTime > 0
                || bot.getAttacker() != null
                || BotCombatCalloutService.isInCombat(bot.getUuid());
    }
}

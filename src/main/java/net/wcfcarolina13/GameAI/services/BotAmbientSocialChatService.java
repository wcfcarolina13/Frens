package net.wcfcarolina13.GameAI.services;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.wcfcarolina13.GameAI.BotEventHandler;
import net.wcfcarolina13.GameAI.services.dialogue.DialoguePacing;
import net.wcfcarolina13.GameAI.services.dialogue.ScriptedDelivery;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorPolicy;
import net.wcfcarolina13.GameAI.services.dialogue.SpeechFloorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Low-frequency, proximity-based "social" chatter.
 *
 * <p>Goals:
 * <ul>
 *   <li>Greet a player if the bot hasn't seen them in a while</li>
 *   <li>Occasionally remark when a player stands near the bot for some time</li>
 * </ul>
 *
 * <p>This is deliberately conservative to avoid chat spam.
 */
public final class BotAmbientSocialChatService {

    private static final Logger LOGGER = LoggerFactory.getLogger("bot-social");

    private static final double NEAR_RADIUS = 6.0D;
    private static final double NEAR_RADIUS_SQ = NEAR_RADIUS * NEAR_RADIUS;

    private static final long NOT_SEEN_FOR_TICKS = 20L * 60L * 5L;   // 5 minutes
    private static final long GREET_COOLDOWN_TICKS = 20L * 45L;      // 45 seconds

    private static final long NEAR_CHAT_AFTER_TICKS = 20L * 20L;     // 20 seconds (was 25)
    private static final long NEAR_CHAT_COOLDOWN_TICKS = 20L * 75L;  // 75 seconds (was 90)

    private static final double ADVENTURE_BASE_RADIUS = 64.0D;
    private static final double ADVENTURE_BED_RADIUS = 48.0D;
    private static final long ADVENTURE_RECENT_SLEEP_MS = 20L * 60L * 1000L;
    private static final double ADVENTURE_BANTER_CHANCE = 0.55D;     // 55% chance (was 45%)

    private static final String[] ADVENTURE_BANTER = {
            "Look out, creeper! Haha, just kidding.",
            "Relax. If I yell \"run,\" then worry.",
            "I've got your back.",
            "Stay sharp out here."
    };

    private static final ConcurrentHashMap<String, Long> LAST_SEEN_TICK = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> NEAR_SINCE_TICK = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> LAST_CHAT_TICK = new ConcurrentHashMap<>();

    private BotAmbientSocialChatService() {
    }

    public static void onServerTick(MinecraftServer server) {
        if (server == null) {
            return;
        }

        long nowTick = server.getTicks();

        for (ServerPlayerEntity bot : BotEventHandler.getRegisteredBots(server)) {
            if (bot == null || bot.isRemoved()) {
                continue;
            }
            if (!(bot.getEntityWorld() instanceof ServerWorld world)) {
                continue;
            }
            if (world.getRegistryKey() != World.OVERWORLD) {
                continue;
            }
            if (bot.isSleeping()) {
                continue;
            }

            // Avoid competing with skills/tasks that already speak.
            if (TaskService.hasActiveTask(bot.getUuid())) {
                continue;
            }

            List<ServerPlayerEntity> players = world.getPlayers();
            for (ServerPlayerEntity player : players) {
                if (player == null || player.isRemoved()) {
                    continue;
                }
                if (player == bot) {
                    continue;
                }
                if (BotEventHandler.isRegisteredBot(player)) {
                    continue;
                }

                double distSq = player.squaredDistanceTo(bot);
                UUID playerUuid = player.getUuid();
                UUID botUuid = bot.getUuid();
                String key = playerUuid + ":" + botUuid;

                if (distSq <= NEAR_RADIUS_SQ) {
                    long lastSeen = LAST_SEEN_TICK.getOrDefault(key, 0L);
                    LAST_SEEN_TICK.put(key, nowTick);

                    long nearSince = NEAR_SINCE_TICK.getOrDefault(key, 0L);
                    if (nearSince == 0L) {
                        NEAR_SINCE_TICK.put(key, nowTick);
                        nearSince = nowTick;
                    }

                    long lastChat = LAST_CHAT_TICK.getOrDefault(key, 0L);

                    boolean longTimeNoSee = lastSeen > 0L && (nowTick - lastSeen) > NOT_SEEN_FOR_TICKS;
                    boolean firstSeen = lastSeen == 0L;

                    if ((firstSeen || longTimeNoSee) && (nowTick - lastChat) > GREET_COOLDOWN_TICKS) {
                        GreetingPolicy.Pool pool = GreetingPolicy.pool(
                                BotPersistenceService.isFirstEverSpawnThisSession(botUuid),
                                firstSeen,
                                longTimeNoSee);
                        String msg = pickGreetingLine(pool, player.getName().getString());
                        say(bot, msg);
                        FirstTimeHowToTipService.noteGreeting(player, bot);
                        LAST_CHAT_TICK.put(key, nowTick);
                        continue;
                    }

                    // If they've been nearby a while, very occasionally say something.
                    // Cooldown and chance follow the Scripted rate slider (finding 17): rate 0 is
                    // x8 rarer, never off.
                    long nearCooldown = DialoguePacing.scaledTicks(DialoguePacing.Stream.SCRIPTED, NEAR_CHAT_COOLDOWN_TICKS);
                    if ((nowTick - nearSince) > NEAR_CHAT_AFTER_TICKS && (nowTick - lastChat) > nearCooldown) {
                        // ~0.12% chance per tick when eligible at rate 50 => roughly once every ~40-60s while hovering.
                        if (Math.random() < DialoguePacing.scaledChance(DialoguePacing.Stream.SCRIPTED, 0.0012)) {
                            String msg = pickNearbyRemarkLine(player, bot);
                            if (msg != null && !msg.isBlank() && sayRemark(bot, msg)) {
                                LAST_CHAT_TICK.put(key, nowTick);
                            }
                        }
                    }
                } else {
                    NEAR_SINCE_TICK.remove(key);
                }
            }
        }
    }

    private static void say(ServerPlayerEntity bot, String msg) {
        if (bot == null || msg == null || msg.isBlank()) {
            return;
        }
        try {
            // Overhead nameplate dialogue to avoid chat spam.
            CompanionOverheadDialogueService.showOverheadLine(bot, msg, 2_800, 24.0D, "ambient-social", null);
        } catch (Throwable t) {
            LOGGER.debug("Failed to send social chat line: {}", t.getMessage());
        }
    }

    /**
     * A near-remark through the cross-lane speech floor (finding 17). Returns false, without the
     * caller stamping its cooldown, when the floor is closed or nothing surfaced; arms the floor
     * when the line was shown. Greetings stay on {@link #say} (a dropped greeting would be lost).
     */
    private static boolean sayRemark(ServerPlayerEntity bot, String msg) {
        if (bot == null || msg == null || msg.isBlank()) {
            return false;
        }
        UUID audience = resolveAudience(bot);
        if (!SpeechFloorService.isFloorOpen(audience, SpeechFloorPolicy.Source.SCRIPTED_AMBIENT)) {
            return false;
        }
        try {
            ScriptedDelivery.Surface surface =
                    CompanionOverheadDialogueService.showOverheadLine(bot, msg, 2_800, 24.0D, "ambient-social", null);
            boolean delivered = surface != null && ScriptedDelivery.delivered(
                    surface.textShown(), surface.voice(), ScriptedDelivery.VoiceOutcome.NONE, false);
            if (delivered) {
                SpeechFloorService.noteSpeech(audience, SpeechFloorPolicy.Source.SCRIPTED_AMBIENT);
            }
            return delivered;
        } catch (Throwable t) {
            LOGGER.debug("Failed to send social chat line: {}", t.getMessage());
            return false;
        }
    }

    /** The bot's online controller (same resolver the other scripted paths use), or null = no floor. */
    private static UUID resolveAudience(ServerPlayerEntity bot) {
        if (bot == null || !(bot.getEntityWorld() instanceof ServerWorld world)) {
            return null;
        }
        ServerPlayerEntity controller = CompanionCommunicationPolicy.resolveController(world.getServer(), bot);
        return controller == null ? null : controller.getUuid();
    }

    private static String pickGreetingLine(GreetingPolicy.Pool pool, String playerName) {
        return choose(GreetingPolicy.lines(pool, playerName).toArray(new String[0]));
    }

    private static String pickNearbyRemarkLine(ServerPlayerEntity player, ServerPlayerEntity bot) {
        if (bot == null || !(bot.getEntityWorld() instanceof ServerWorld world)) {
            return null;
        }
        long tod = Math.floorMod(world.getTimeOfDay(), 24_000L);
        String time = describeTimePhase(tod);
        String weather = world.isThundering() ? "thundering" : (world.isRaining() ? "raining" : "clear");
        BlockPos pos = bot.getBlockPos();

        // Keep it short and not too LLM-ish.
        if (bot.getHungerManager() != null && bot.getHungerManager().getFoodLevel() <= 6) {
            return choose(
                    "I’m getting hungry…",
                    "We should find food soon.",
                    "My stomach says it’s snack o’clock."
            );
        }
        if (bot.getHealth() <= Math.max(4.0f, bot.getMaxHealth() * 0.35f)) {
            return choose(
                    "I could use a breather.",
                    "Not feeling my best right now.",
                    "I've taken a few too many hits today."
            );
        }
        if (isAdventuring(player, bot) && Math.random() < ADVENTURE_BANTER_CHANCE) {
            return choose(ADVENTURE_BANTER);
        }

        return choose(
                "It’s " + time + "… sky’s " + weather + ".",
                "Just taking it easy.",
                "Enjoying the calm.",
                "Nothing urgent. I'm here if you need me.",
                "If you need me, I'm listening.",
                "We’re at " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "."
        );
    }

    private static String describeTimePhase(long tod) {
        if (tod < 1_000L) return "early morning";
        if (tod < 6_000L) return "morning";
        if (tod < 11_000L) return "daytime";
        if (tod < 13_000L) return "sunset";
        if (tod < 23_000L) return "night";
        return "late night";
    }

    private static boolean isAdventuring(ServerPlayerEntity player, ServerPlayerEntity bot) {
        if (player == null || bot == null) {
            return false;
        }
        if (!BotEventHandler.isFollowingPlayer(bot)) {
            return false;
        }
        UUID followTarget = BotEventHandler.getFollowTargetUuid(bot);
        if (followTarget == null || !followTarget.equals(player.getUuid())) {
            return false;
        }
        if (BotHomeService.isNearAnyBase(bot, ADVENTURE_BASE_RADIUS)) {
            return false;
        }
        return !BotHomeService.isNearRecentSleep(bot, ADVENTURE_BED_RADIUS, ADVENTURE_RECENT_SLEEP_MS);
    }

    private static String choose(String... options) {
        if (options == null || options.length == 0) {
            return "";
        }
        int idx = (int) (Math.random() * options.length);
        idx = Math.max(0, Math.min(idx, options.length - 1));
        return options[idx];
    }
}

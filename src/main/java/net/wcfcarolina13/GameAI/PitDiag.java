package net.wcfcarolina13.GameAI;

import net.minecraft.server.network.ServerPlayerEntity;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** DIAGNOSTIC ONLY (local branch, never pushed): who last moved each bot, logged per tick in guard. */
public final class PitDiag {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("pitdiag");
    private static final Map<UUID, String> LAST = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_TICK = new ConcurrentHashMap<>();

    private PitDiag() {}

    public static void tag(ServerPlayerEntity bot, String what) {
        if (bot == null) return;
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder from = new StringBuilder();
        int added = 0;
        for (int i = 2; i < st.length && added < 3; i++) {
            String c = st[i].getClassName();
            if (c.contains("PitDiag")) continue;
            from.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber()).append(' ');
            added++;
        }
        long tick = bot.getCommandSource().getServer() != null ? bot.getCommandSource().getServer().getTicks() : -1;
        LAST.put(bot.getUuid(), what + " <- " + from.toString().trim() + " @t" + tick);
    }

    private static final Map<UUID, String> NOTE = new ConcurrentHashMap<>();

    /** Context kept beside the last mover (the target of the latest steering call). */
    public static void note(ServerPlayerEntity bot, String what) {
        if (bot != null) NOTE.put(bot.getUuid(), what);
    }

    public static void logTick(ServerPlayerEntity bot, String mode) {
        if (bot == null) return;
        long tick = bot.getCommandSource().getServer() != null ? bot.getCommandSource().getServer().getTicks() : -1;
        Long prev = LAST_TICK.put(bot.getUuid(), tick);
        if (prev != null && prev == tick) return;
        var v = bot.getVelocity();
        LOGGER.info("[pitdiag] t={} {} mode={} pos=({}, {}, {}) vel=({}, {}, {}) onGround={} yaw={} hurtTime={} last={} note={}",
                tick, bot.getName().getString(), mode,
                String.format("%.2f", bot.getX()), String.format("%.2f", bot.getY()), String.format("%.2f", bot.getZ()),
                String.format("%.3f", v.x), String.format("%.3f", v.y), String.format("%.3f", v.z),
                bot.isOnGround(), String.format("%.0f", bot.getYaw()), bot.hurtTime, LAST.get(bot.getUuid()), NOTE.get(bot.getUuid()));
    }
}

package net.wcfcarolina13.GameAI.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What each bot left cooking, food or ore: which furnace, which raw and cooked item, and how many
 * cooked items it is still owed. Written by {@link SmeltingService} when it loads a furnace and
 * debited whenever the bot takes it back; read by {@link BotAutoCookingService} to go back for it. Server thread
 * only, in memory only; cleared at server stop. No Minecraft imports: positions are
 * {@code BlockPos.asLong()}, dimensions and items their identifier strings.
 */
public final class PendingCookLedger {

    /**
     * @param lastSeenOutput the owed cooked item's output count at the last furnace observation, or -1
     *                       when unknown (just recorded); lowered by the bot's own takes so a later
     *                       observation never counts them as someone else's
     * @param failedTrips    collection trips in a row that took nothing
     * @param autoCook       true when this batch was started by hunger auto-cook (eligible for H2
     *                       sequential next-raw queueing once collected); false for player-commanded cooks
     */
    public record Entry(String dimension, long pos, String rawItem, String cookedItem, int owed, long recordedTick,
                        int lastSeenOutput, int failedTrips, boolean autoCook) {
    }

    private static final Map<UUID, Map<String, Entry>> ENTRIES = new ConcurrentHashMap<>();
    private static final Set<UUID> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    private PendingCookLedger() {
    }

    private static String key(String dimension, long pos) {
        return dimension + "|" + pos;
    }

    /**
     * Adds {@code count} cooked items owed at this furnace. The same cooked item adds to the entry
     * and refreshes its tick; a different item replaces it (the old food is no longer in that slot).
     *
     * @return what is owed there now
     */
    public static int record(UUID bot, String dimension, long pos, String rawItem, String cookedItem,
                             int count, long nowTick) {
        return record(bot, dimension, pos, rawItem, cookedItem, count, nowTick, false);
    }

    public static int record(UUID bot, String dimension, long pos, String rawItem, String cookedItem,
                             int count, long nowTick, boolean autoCook) {
        if (bot == null || dimension == null || rawItem == null || cookedItem == null || count <= 0) {
            return 0;
        }
        Map<String, Entry> forBot = ENTRIES.computeIfAbsent(bot, id -> new ConcurrentHashMap<>());
        Entry merged = forBot.compute(key(dimension, pos), (k, old) -> {
            boolean same = old != null && old.cookedItem().equals(cookedItem);
            int owed = same ? old.owed() + count : count;
            boolean mergedAuto = same ? (old.autoCook() || autoCook) : autoCook;
            // A fresh load: baseline unknown until the next observation, trip count restarts.
            return new Entry(dimension, pos, rawItem, cookedItem, owed, nowTick, -1, 0, mergedAuto);
        });
        return merged.owed();
    }

    /** Marks an existing entry at this furnace as hunger auto-cook owned (H2 multi-raw continuation). */
    public static void markAutoCook(UUID bot, String dimension, long pos) {
        if (bot == null || dimension == null) {
            return;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot == null) {
            return;
        }
        forBot.computeIfPresent(key(dimension, pos), (k, old) -> old.autoCook() ? old
                : new Entry(old.dimension(), old.pos(), old.rawItem(), old.cookedItem(), old.owed(),
                        old.recordedTick(), old.lastSeenOutput(), old.failedTrips(), true));
    }

    public static boolean hasEntry(UUID bot, String dimension, long pos) {
        return get(bot, dimension, pos) != null;
    }

    /** What the bot is owed of {@code cookedItem} at this furnace (0 when none or another item). */
    public static int owed(UUID bot, String dimension, long pos, String cookedItem) {
        Entry entry = get(bot, dimension, pos);
        return entry != null && entry.cookedItem().equals(cookedItem) ? entry.owed() : 0;
    }

    public static Entry get(UUID bot, String dimension, long pos) {
        if (bot == null || dimension == null) {
            return null;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        return forBot == null ? null : forBot.get(key(dimension, pos));
    }

    /**
     * The bot took {@code taken} of {@code cookedItem} from this furnace (any path). Removes the
     * entry at 0.
     *
     * @return what is still owed there
     */
    public static int debit(UUID bot, String dimension, long pos, String cookedItem, int taken) {
        if (bot == null || dimension == null || cookedItem == null || taken <= 0) {
            return owed(bot, dimension, pos, cookedItem);
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot == null) {
            return 0;
        }
        Entry left = forBot.computeIfPresent(key(dimension, pos), (k, old) -> {
            if (!old.cookedItem().equals(cookedItem)) {
                return old;
            }
            int owed = old.owed() - taken;
            // The bot's own take lowers the baseline by all it took, so the next observation does
            // not read the drop as someone else's.
            int seen = old.lastSeenOutput() < 0 ? -1 : Math.max(0, old.lastSeenOutput() - taken);
            return owed <= 0 ? null : new Entry(old.dimension(), old.pos(), old.rawItem(), old.cookedItem(), owed,
                    old.recordedTick(), seen, old.failedTrips(), old.autoCook());
        });
        if (forBot.isEmpty()) {
            ENTRIES.remove(bot, forBot);
        }
        // Another bot waiting at the same furnace must not read this take as someone emptying it.
        String key = key(dimension, pos);
        ENTRIES.forEach((other, entries) -> {
            if (!other.equals(bot)) {
                entries.computeIfPresent(key, (k, old) -> !old.cookedItem().equals(cookedItem) || old.lastSeenOutput() < 0
                        ? old : withOwed(old, old.owed(), Math.max(0, old.lastSeenOutput() - taken)));
            }
        });
        return left != null && left.cookedItem().equals(cookedItem) ? left.owed() : 0;
    }

    private static Entry withOwed(Entry e, int owed, int lastSeenOutput) {
        return new Entry(e.dimension(), e.pos(), e.rawItem(), e.cookedItem(), owed, e.recordedTick(),
                lastSeenOutput, e.failedTrips(), e.autoCook());
    }

    /**
     * The bot took {@code taken} of its raw items back out of the input: that many fewer will cook.
     * The output did not change, so the baseline stays. Removes the entry at 0.
     */
    public static void debitRaw(UUID bot, String dimension, long pos, int taken) {
        Entry entry = get(bot, dimension, pos);
        if (entry == null || taken <= 0) {
            return;
        }
        setOwed(bot, entry, entry.owed() - taken);
    }

    private static void setOwed(UUID bot, Entry entry, int owed) {
        if (owed <= 0) {
            remove(bot, entry.dimension(), entry.pos());
            return;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot != null) {
            forBot.computeIfPresent(key(entry.dimension(), entry.pos()), (k, old) -> withOwed(old, owed, old.lastSeenOutput()));
        }
    }

    /**
     * The furnace was looked at. Every bot's entry there is reconciled ({@link #observe}), and
     * together they can be owed no more than is in the furnace: when somebody took some of it, the
     * newest loads give way first, so no two bots ever count the same item and a player's later load
     * is never needed to make up the difference. Null item ids mean an empty slot.
     */
    public static void observeFurnace(String dimension, long pos, String outputItem, int outputCount,
                                      String inputItem, int inputCount) {
        if (dimension == null) {
            return;
        }
        record Claim(UUID bot, Entry entry) {
        }
        List<Claim> claims = new ArrayList<>();
        for (UUID bot : new ArrayList<>(ENTRIES.keySet())) {
            Entry entry = get(bot, dimension, pos);
            if (entry == null) {
                continue;
            }
            observe(bot, dimension, pos, entry.cookedItem().equals(outputItem) ? outputCount : 0,
                    entry.rawItem().equals(inputItem) ? inputCount : 0);
            Entry left = get(bot, dimension, pos);
            if (left != null) {
                claims.add(new Claim(bot, left));
            }
        }
        if (claims.size() < 2) {
            return;
        }
        claims.sort(java.util.Comparator.comparingLong((Claim c) -> c.entry().recordedTick()));
        int cookedLeft = Math.max(0, outputCount);
        int rawLeft = Math.max(0, inputCount);
        for (Claim claim : claims) {
            Entry entry = claim.entry();
            int fromOutput = entry.cookedItem().equals(outputItem) ? Math.min(entry.owed(), cookedLeft) : 0;
            int fromInput = entry.rawItem().equals(inputItem) ? Math.min(entry.owed() - fromOutput, rawLeft) : 0;
            cookedLeft -= fromOutput;
            rawLeft -= fromInput;
            if (fromOutput + fromInput < entry.owed()) {
                setOwed(claim.bot(), entry, fromOutput + fromInput);
            }
        }
    }

    /** Every bot with something in a furnace, online or not. */
    public static Set<UUID> bots() {
        return Set.copyOf(ENTRIES.keySet());
    }

    public static void remove(UUID bot, String dimension, long pos) {
        if (bot == null || dimension == null) {
            return;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot == null) {
            return;
        }
        forBot.remove(key(dimension, pos));
        if (forBot.isEmpty()) {
            ENTRIES.remove(bot, forBot);
        }
    }

    /**
     * The furnace was looked at: {@code outputCooked} of the owed cooked item in the output and
     * {@code inputRaw} of the raw item in the input. Applies {@link PendingCookCollectPolicy#reconcileOwed}
     * and stores the new baseline. Removes the entry at 0.
     *
     * @return what is still owed there (0 when none or no entry)
     */
    public static int observe(UUID bot, String dimension, long pos, int outputCooked, int inputRaw) {
        if (bot == null || dimension == null) {
            return 0;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot == null) {
            return 0;
        }
        Entry left = forBot.computeIfPresent(key(dimension, pos), (k, old) -> {
            int owed = PendingCookCollectPolicy.reconcileOwed(old.owed(), old.lastSeenOutput(), outputCooked, inputRaw);
            return owed <= 0 ? null : new Entry(old.dimension(), old.pos(), old.rawItem(), old.cookedItem(), owed,
                    old.recordedTick(), Math.max(0, outputCooked), old.failedTrips(), old.autoCook());
        });
        if (forBot.isEmpty()) {
            ENTRIES.remove(bot, forBot);
        }
        return left == null ? 0 : left.owed();
    }

    /**
     * A collection trip for this entry ended having taken {@code taken} (0 or less: failed or empty).
     * A take resets the count; a miss adds one. No-op when the entry is gone (a stop cleared it).
     *
     * @return failed trips in a row now, or 0 when there is no entry
     */
    public static int noteTrip(UUID bot, String dimension, long pos, int taken) {
        if (bot == null || dimension == null) {
            return 0;
        }
        Map<String, Entry> forBot = ENTRIES.get(bot);
        if (forBot == null) {
            return 0;
        }
        Entry updated = forBot.computeIfPresent(key(dimension, pos), (k, old) -> new Entry(old.dimension(), old.pos(),
                old.rawItem(), old.cookedItem(), old.owed(), old.recordedTick(), old.lastSeenOutput(),
                taken > 0 ? 0 : old.failedTrips() + 1, old.autoCook()));
        return updated == null ? 0 : updated.failedTrips();
    }

    /** Forgets every entry of this bot ({@code /bot stop}). A trip in flight ends on its own and takes nothing. */
    public static void clearBot(UUID bot) {
        if (bot != null) {
            ENTRIES.remove(bot);
        }
    }

    public static boolean hasEntries(UUID bot) {
        Map<String, Entry> forBot = bot == null ? null : ENTRIES.get(bot);
        return forBot != null && !forBot.isEmpty();
    }

    /** A snapshot of this bot's entries. */
    public static List<Entry> entriesFor(UUID bot) {
        Map<String, Entry> forBot = bot == null ? null : ENTRIES.get(bot);
        return forBot == null ? List.of() : new ArrayList<>(forBot.values());
    }

    /** Marks a collection trip in flight; false when one already is. */
    public static boolean beginTrip(UUID bot) {
        return bot != null && IN_FLIGHT.add(bot);
    }

    public static void endTrip(UUID bot) {
        if (bot != null) {
            IN_FLIGHT.remove(bot);
        }
    }

    public static boolean tripInFlight(UUID bot) {
        return bot != null && IN_FLIGHT.contains(bot);
    }

    public static void clear() {
        ENTRIES.clear();
        IN_FLIGHT.clear();
    }
}

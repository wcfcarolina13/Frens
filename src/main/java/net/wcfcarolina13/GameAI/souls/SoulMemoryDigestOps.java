package net.wcfcarolina13.GameAI.souls;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.random.RandomGenerator;

/**
 * Pure, deterministic rules for the player-memory digest: gathering transcript material for a
 * (bot, player) pair, validating the summarizer's output, merging accepted facts into a mind's
 * {@link SoulTypes.PlayerMemory} list, day decay, recall bumps, banter anchors, the prompt
 * {@code ABOUT} block, and reset archival. No LLM, no I/O, no game classes — every method
 * returns a new value (or the same instance when nothing changed) so callers can hand the
 * result straight to {@code SoulStore.updateMind}.
 */
final class SoulMemoryDigestOps {

    // === gathering ===
    /** Below this many player lines since the cursor the digest does not run at all. */
    static final int MIN_PLAYER_LINES = 4;
    /** Newest records considered per (bot, player) material. */
    static final int MAX_RECORDS = 40;
    /** Hard cap on the rendered material handed to the summarizer. */
    static final int MAX_MATERIAL_CHARS = 2_000;

    // === validation ===
    /** More fact lines than this means the model ran away; the whole output is rejected. */
    static final int RUNAWAY_LINES = 8;
    static final int MAX_FACTS = 5;
    static final int MAX_FACT_CHARS = 100;

    // === salience ===
    static final int INITIAL_SALIENCE = 10;
    static final int MAX_SALIENCE = 10;
    /** Salience granted when a scene recalls a memory. */
    static final int RECALL_BUMP = 3;
    /** Salience granted when a new digest restates an existing memory. */
    static final int DUP_BUMP = 2;
    /** Word-set overlap at or above which two facts are the same memory. */
    static final double DUP_JACCARD = 0.6d;
    static final int MAX_PER_PLAYER = 24;
    static final int MAX_ARCHIVED = 100;

    // === injection ===
    static final int MAX_ABOUT_LINES = 5;
    static final int MAX_ABOUT_CHARS = 300;

    /** Fact keys are {@code said:<8 hex>} so an anchor can carry one without an index. */
    static final String FACT_KEY_PREFIX = "said:";

    private static final Pattern THEY = Pattern.compile("\\bthey\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_TOKEN = Pattern.compile("[^a-z0-9 ]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    /** Package-private: SoulNoveltyPolicy reuses the same vocabulary rather than duplicating it. */
    static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "the", "and", "or", "to", "of", "in", "on", "is", "are", "was", "were",
            "be", "it", "that", "this", "they", "their", "them");

    private SoulMemoryDigestOps() {
    }

    /**
     * Transcript material for one (bot, player) pair: the records that survived filtering and
     * the caps, the rendered {@code Name: line} text, how many of the kept records were player
     * speech, the cursor to store once this material has been digested, and the sequence an
     * open party scene was held back from ({@code null} when nothing was held; logged only).
     */
    record Material(List<SoulTypes.ConversationRecord> records, String text, int playerLines,
                    SoulTypes.ConversationCursor next, Long heldFromSequence) {
        Material {
            records = records == null ? List.of() : List.copyOf(records);
            text = text == null ? "" : text;
        }

        Material(List<SoulTypes.ConversationRecord> records, String text, int playerLines,
                 SoulTypes.ConversationCursor next) {
            this(records, text, playerLines, next, null);
        }
    }

    // === gathering ===

    /**
     * Filters, caps and renders {@code sinceRecords} (one epoch, file order) into material.
     * FAILUREs and synthetic banter narrator lines are dropped; in {@code party} mode a scene
     * is kept whole only when the bot was in it. The returned cursor advances past every input
     * record — including the dropped ones — so nothing is re-read; an empty input keeps
     * {@code from}.
     */
    static Material gather(List<SoulTypes.ConversationRecord> sinceRecords,
                           SoulTypes.ConversationCursor from, UUID botId, String botName,
                           String playerName, boolean party) {
        return gather(sinceRecords, from, botId, botName, playerName, party, null);
    }

    /**
     * As {@link #gather(List, SoulTypes.ConversationCursor, UUID, String, String, boolean)}, for
     * the digest of {@code playerId}: a record marked private to anyone else is dropped
     * ({@link SoulPrivacyPolicy#digestible}); a null {@code playerId} drops every marked record.
     * Records private to {@code playerId} are kept, and make the resulting memories PRIVATE
     * ({@link SoulPrivacyPolicy#digestVisibility} over {@link Material#records()}).
     */
    static Material gather(List<SoulTypes.ConversationRecord> sinceRecords,
                           SoulTypes.ConversationCursor from, UUID botId, String botName,
                           String playerName, boolean party, UUID playerId) {
        return gather(sinceRecords, from, botId, botName, playerName, party, playerId, null);
    }

    /**
     * How long a party scene that has only HEARD lines so far is treated as still being answered.
     * A slow local model can take well over a minute per scene, plus queueing; a scene that got no
     * reply at all for this long is digested as it stands.
     */
    static final java.time.Duration OPEN_SCENE_HOLD = java.time.Duration.ofMinutes(10);

    /**
     * As {@link #gather(List, SoulTypes.ConversationCursor, UUID, String, String, boolean, UUID)},
     * holding back an open party scene when {@code now} is given. A scene whose records so far are
     * all HEARD, the newest within {@link #OPEN_SCENE_HOLD} of {@code now}, is still being
     * answered: its privacy is set by the SPOKEN or FAILURE lines it has not written yet. Digesting
     * its HEARD now would make a PUBLIC memory from a private scene's owner line (the 1.1.296 cursor
     * split), and the cursor would never come back to it. So the batch stops before the earliest
     * open scene's first record, and the cursor stops there too: that scene and everything after it
     * are read whole by a later digest, never twice.
     */
    static Material gather(List<SoulTypes.ConversationRecord> sinceRecords,
                           SoulTypes.ConversationCursor from, UUID botId, String botName,
                           String playerName, boolean party, UUID playerId, java.time.Instant now) {
        List<SoulTypes.ConversationRecord> input = sinceRecords;
        Long holdFrom = party && now != null ? openSceneHoldFrom(sinceRecords, now) : null;
        if (holdFrom != null) {
            input = new ArrayList<>();
            for (SoulTypes.ConversationRecord record : sinceRecords) {
                if (record != null && record.sequence() < holdFrom) {
                    input.add(record);
                }
            }
        }
        // 1.1.296: a HEARD record takes the privateTo of its scene's marked SPOKEN lines in this
        // batch, so digestible/digestVisibility treat the owner's own reply as private too.
        List<SoulTypes.ConversationRecord> all = SoulPrivacyPolicy.withInheritedPrivacy(input);
        if (all.isEmpty()) {
            return new Material(List.of(), "", 0, from, holdFrom);
        }
        long maxSequence = all.get(0).sequence();
        for (SoulTypes.ConversationRecord record : all) {
            maxSequence = Math.max(maxSequence, record.sequence());
        }
        SoulTypes.ConversationCursor next = holdFrom != null
                ? new SoulTypes.ConversationCursor(all.get(0).epoch(), holdFrom)
                : new SoulTypes.ConversationCursor(all.get(0).epoch(), maxSequence + 1);

        List<SoulTypes.ConversationRecord> usable = new ArrayList<>();
        for (SoulTypes.ConversationRecord record : all) {
            if (record.kind() != SoulTypes.TurnKind.HEARD && record.kind() != SoulTypes.TurnKind.SPOKEN) {
                continue;
            }
            if (record.kind() == SoulTypes.TurnKind.HEARD
                    && record.content().startsWith(SoulGroupPromptAssembler.BANTER_HEARD_PREFIX)) {
                continue;
            }
            if (!SoulPrivacyPolicy.digestible(record, playerId)) {
                continue;
            }
            usable.add(record);
        }
        if (party) {
            usable = scenesTheBotWasIn(usable, botId, botName);
        }
        if (usable.size() > MAX_RECORDS) {
            usable = new ArrayList<>(usable.subList(usable.size() - MAX_RECORDS, usable.size()));
        }

        List<SoulTypes.ConversationRecord> kept = new ArrayList<>(usable);
        List<String> lines = new ArrayList<>(kept.size());
        for (SoulTypes.ConversationRecord record : kept) {
            lines.add(render(record, botName, playerName, party));
        }
        while (!lines.isEmpty() && length(lines) > MAX_MATERIAL_CHARS) {
            lines.remove(0);
            kept.remove(0);
        }

        int playerLines = 0;
        for (SoulTypes.ConversationRecord record : kept) {
            if (record.kind() == SoulTypes.TurnKind.HEARD) {
                playerLines++;
            }
        }
        return new Material(kept, String.join("\n", lines), playerLines, next, holdFrom);
    }

    /**
     * The first sequence of the earliest open scene in {@code records}, or null when none is open.
     * Open: every record of that {@code correlationId} so far is HEARD, and the newest of them is
     * within {@link #OPEN_SCENE_HOLD} of {@code now}. Past that window a scene is never held, so
     * the cursor can not stall on a scene that was simply never answered.
     */
    static Long openSceneHoldFrom(List<SoulTypes.ConversationRecord> records, java.time.Instant now) {
        if (records == null || records.isEmpty() || now == null) {
            return null;
        }
        Map<UUID, Long> firstSequence = new LinkedHashMap<>();
        Map<UUID, java.time.Instant> newestHeard = new java.util.HashMap<>();
        Set<UUID> settled = new java.util.HashSet<>();
        for (SoulTypes.ConversationRecord record : records) {
            if (record == null || record.correlationId() == null) {
                continue;
            }
            UUID scene = record.correlationId();
            firstSequence.merge(scene, record.sequence(), Math::min);
            if (record.kind() != SoulTypes.TurnKind.HEARD) {
                settled.add(scene);
            } else {
                newestHeard.merge(scene, record.occurredAt(),
                        (a, b) -> a.isAfter(b) ? a : b);
            }
        }
        java.time.Instant cutoff = now.minus(OPEN_SCENE_HOLD);
        Long holdFrom = null;
        for (Map.Entry<UUID, Long> entry : firstSequence.entrySet()) {
            UUID scene = entry.getKey();
            java.time.Instant newest = newestHeard.get(scene);
            if (settled.contains(scene) || newest == null
                    || newest.isBefore(cutoff)) {
                continue;
            }
            if (holdFrom == null || entry.getValue() < holdFrom) {
                holdFrom = entry.getValue();
            }
        }
        return holdFrom;
    }

    /** Party records already carry their speaker tag; DM records are tagged here. */
    private static String render(SoulTypes.ConversationRecord record, String botName,
                                 String playerName, boolean party) {
        if (party) {
            return record.content();
        }
        String speaker = record.kind() == SoulTypes.TurnKind.HEARD ? playerName : botName;
        return speaker + ": " + record.content();
    }

    private static int length(List<String> lines) {
        int total = lines.isEmpty() ? 0 : lines.size() - 1;
        for (String line : lines) {
            total += line.length();
        }
        return total;
    }

    /**
     * Keeps or drops each {@code correlationId} scene whole: the bot was there if its id is in a
     * HEARD record's participants, or (records written before participants existed) it has a
     * SPOKEN line tagged with its name.
     */
    private static List<SoulTypes.ConversationRecord> scenesTheBotWasIn(
            List<SoulTypes.ConversationRecord> records, UUID botId, String botName) {
        Map<UUID, List<SoulTypes.ConversationRecord>> scenes = new LinkedHashMap<>();
        for (SoulTypes.ConversationRecord record : records) {
            scenes.computeIfAbsent(record.correlationId(), k -> new ArrayList<>()).add(record);
        }
        String tag = botName + ": ";
        List<SoulTypes.ConversationRecord> out = new ArrayList<>();
        for (List<SoulTypes.ConversationRecord> scene : scenes.values()) {
            boolean present = false;
            for (SoulTypes.ConversationRecord record : scene) {
                if (record.kind() == SoulTypes.TurnKind.HEARD && record.participants().contains(botId)) {
                    present = true;
                    break;
                }
                if (record.kind() == SoulTypes.TurnKind.SPOKEN && record.content().startsWith(tag)) {
                    present = true;
                    break;
                }
            }
            if (present) {
                out.addAll(scene);
            }
        }
        out.sort(Comparator.comparingLong(SoulTypes.ConversationRecord::sequence));
        return out;
    }

    // === validation ===

    /**
     * Turns the summarizer's raw output into accepted facts: {@code "- "} lines only, ≤
     * {@link #MAX_FACT_CHARS}, free of formatting codes and control characters, and about the
     * player by name or as "they". {@code "- none"} alone, an empty output, or a runaway of more
     * than {@link #RUNAWAY_LINES} fact lines all yield an empty list.
     */
    static List<String> validate(String raw, String playerName) {
        String text = SoulResponseValidator.sanitizeBase(raw == null ? "" : raw);
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            return List.of();
        }
        if (lines.size() == 1 && lines.get(0).equalsIgnoreCase("- none")) {
            return List.of();
        }
        List<String> dashed = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith("- ")) {
                dashed.add(line);
            }
        }
        if (dashed.size() > RUNAWAY_LINES) {
            return List.of();
        }
        String needle = playerName == null ? "" : playerName.toLowerCase(Locale.ROOT);
        List<String> facts = new ArrayList<>();
        for (String line : dashed) {
            String body = line.substring(2).trim();
            if (body.isEmpty() || body.length() > MAX_FACT_CHARS || body.indexOf('§') >= 0) {
                continue;
            }
            if (hasControlChar(body)) {
                continue;
            }
            boolean aboutPlayer = (!needle.isEmpty() && body.toLowerCase(Locale.ROOT).contains(needle))
                    || THEY.matcher(body).find();
            if (!aboutPlayer) {
                continue;
            }
            facts.add(body);
            if (facts.size() == MAX_FACTS) {
                break;
            }
        }
        return List.copyOf(facts);
    }

    private static boolean hasControlChar(String body) {
        for (int i = 0; i < body.length(); i++) {
            if (body.charAt(i) < 0x20) {
                return true;
            }
        }
        return false;
    }

    // === merge ===

    /**
     * Merges {@code facts} into {@code existing} for one player: a fact whose word set overlaps
     * an existing memory by {@link #DUP_JACCARD} bumps and re-sources that memory in place,
     * anything else is appended at {@link #INITIAL_SALIENCE}. Past {@link #MAX_PER_PLAYER} the
     * lowest-salience then oldest memory of that player is evicted. Other players' memories and
     * their order are untouched. New memories carry {@code visibility}; a dup-merge keeps the
     * stricter of the old and incoming tags ({@link SoulPrivacyPolicy#stricter}: private wins).
     */
    static List<SoulTypes.PlayerMemory> merge(List<SoulTypes.PlayerMemory> existing, UUID playerId,
                                              List<String> facts, int day, List<UUID> sources,
                                              SoulTypes.MemoryVisibility visibility) {
        SoulTypes.MemoryVisibility incoming = visibility == null ? SoulTypes.MemoryVisibility.PRIVATE : visibility;
        List<SoulTypes.PlayerMemory> out = new ArrayList<>(existing == null ? List.of() : existing);
        List<UUID> newSources = dedupe(sources);
        for (String fact : facts == null ? List.<String>of() : facts) {
            if (fact == null || fact.isBlank()) {
                continue;
            }
            Set<String> tokens = tokens(fact);
            int match = -1;
            for (int i = 0; i < out.size(); i++) {
                SoulTypes.PlayerMemory memory = out.get(i);
                if (!memory.playerId().equals(playerId)) {
                    continue;
                }
                if (jaccard(tokens, tokens(memory.fact())) >= DUP_JACCARD) {
                    match = i;
                    break;
                }
            }
            if (match >= 0) {
                SoulTypes.PlayerMemory old = out.get(match);
                List<UUID> merged = new ArrayList<>(old.sourceCorrelationIds());
                for (UUID source : newSources) {
                    if (!merged.contains(source)) {
                        merged.add(source);
                    }
                }
                out.set(match, new SoulTypes.PlayerMemory(old.playerId(), old.day(), old.fact(),
                        Math.min(MAX_SALIENCE, old.salience() + DUP_BUMP), old.lastRecalledDay(), merged,
                        SoulPrivacyPolicy.stricter(old.visibility(), incoming)));
            } else {
                out.add(new SoulTypes.PlayerMemory(playerId, day, fact, INITIAL_SALIENCE, -1, newSources,
                        incoming));
            }
        }
        evict(out, playerId);
        return List.copyOf(out);
    }

    private static void evict(List<SoulTypes.PlayerMemory> memories, UUID playerId) {
        while (countFor(memories, playerId) > MAX_PER_PLAYER) {
            int worst = -1;
            for (int i = 0; i < memories.size(); i++) {
                SoulTypes.PlayerMemory memory = memories.get(i);
                if (!memory.playerId().equals(playerId)) {
                    continue;
                }
                if (worst < 0) {
                    worst = i;
                    continue;
                }
                SoulTypes.PlayerMemory current = memories.get(worst);
                if (memory.salience() < current.salience()
                        || (memory.salience() == current.salience() && memory.day() < current.day())) {
                    worst = i;
                }
            }
            memories.remove(worst);
        }
    }

    private static int countFor(List<SoulTypes.PlayerMemory> memories, UUID playerId) {
        int count = 0;
        for (SoulTypes.PlayerMemory memory : memories) {
            if (memory.playerId().equals(playerId)) {
                count++;
            }
        }
        return count;
    }

    private static List<UUID> dedupe(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return List.copyOf(new LinkedHashSet<>(ids));
    }

    static Set<String> tokens(String fact) {
        String normalized = normalize(fact);
        Set<String> tokens = new HashSet<>();
        for (String token : WHITESPACE.split(normalized)) {
            if (!token.isEmpty() && !STOP_WORDS.contains(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    /** Package-private (1.1.213) so {@link SoulRelationOps} can reuse the same overlap test. */
    static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0d;
        }
        int shared = 0;
        for (String token : a) {
            if (b.contains(token)) {
                shared++;
            }
        }
        return (double) shared / (a.size() + b.size() - shared);
    }

    static String normalize(String fact) {
        String lower = (fact == null ? "" : fact).toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(NON_TOKEN.matcher(lower).replaceAll("")).replaceAll(" ").trim();
    }

    // === salience lifecycle ===

    /** One consolidation day of forgetting: every memory loses a point, and zero is gone. */
    static SoulTypes.SoulMind decay(SoulTypes.SoulMind mind) {
        if (mind.playerMemories().isEmpty()) {
            return mind;
        }
        List<SoulTypes.PlayerMemory> kept = new ArrayList<>();
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            int salience = memory.salience() - 1;
            if (salience > 0) {
                kept.add(new SoulTypes.PlayerMemory(memory.playerId(), memory.day(), memory.fact(),
                        salience, memory.lastRecalledDay(), memory.sourceCorrelationIds(),
                        memory.visibility()));
            }
        }
        return SoulMindOps.withPlayerMemories(mind, kept);
    }

    /** {@code "said:"} plus 8 hex of the normalized fact's hash — stable across renderings. */
    static String factKey(String fact) {
        return FACT_KEY_PREFIX + String.format("%08x", normalize(fact).hashCode());
    }

    /** A delivered scene recalled this memory: {@link #RECALL_BUMP} salience, once per day. */
    static SoulTypes.SoulMind noteRecalled(SoulTypes.SoulMind mind, String factKey, int day) {
        if (factKey == null || mind.playerMemories().isEmpty()) {
            return mind;
        }
        boolean changed = false;
        List<SoulTypes.PlayerMemory> out = new ArrayList<>(mind.playerMemories().size());
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (factKey.equals(factKey(memory.fact())) && memory.lastRecalledDay() != day) {
                out.add(new SoulTypes.PlayerMemory(memory.playerId(), memory.day(), memory.fact(),
                        Math.min(MAX_SALIENCE, memory.salience() + RECALL_BUMP), day,
                        memory.sourceCorrelationIds(), memory.visibility()));
                changed = true;
            } else {
                out.add(memory);
            }
        }
        return changed ? SoulMindOps.withPlayerMemories(mind, out) : mind;
    }

    // === injection ===

    /**
     * At most one banter anchor for the player: the strongest memory {@code audience} may hear
     * ({@link SoulPrivacyPolicy}) not recalled within {@link SoulMindOps#RECALL_COOLDOWN_DAYS}.
     * {@code random} is accepted for symmetry with the other seed sources and to leave room for
     * tie-breaking; the choice is deterministic today.
     */
    static List<SoulBanterSeed.Anchor> anchors(SoulTypes.SoulMind mind, UUID playerId, String playerName,
                                               int currentDay, RandomGenerator random,
                                               SoulPrivacyPolicy.Audience audience) {
        List<SoulTypes.PlayerMemory> eligible = new ArrayList<>();
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (!memory.playerId().equals(playerId) || !SoulPrivacyPolicy.admits(memory, audience)) {
                continue;
            }
            if (memory.lastRecalledDay() < 0
                    || currentDay - memory.lastRecalledDay() >= SoulMindOps.RECALL_COOLDOWN_DAYS) {
                eligible.add(memory);
            }
        }
        if (eligible.isEmpty()) {
            return List.of();
        }
        eligible.sort(Comparator.comparingInt(SoulTypes.PlayerMemory::salience).reversed());
        SoulTypes.PlayerMemory pick = eligible.get(0);
        // Provenance travels with the anchor: a PRIVATE memory names its owner, so the director
        // marks the seed private without re-deriving it from the phrase text.
        UUID privateOwner = pick.visibility() == SoulTypes.MemoryVisibility.PRIVATE ? pick.playerId() : null;
        return List.of(new SoulBanterSeed.Anchor(SoulMindOps.MEMORY_TOPIC_PREFIX + factKey(pick.fact()),
                playerName + " once said: " + pick.fact(), SoulMindOps.MEMORY_ANCHOR_WEIGHT, privateOwner));
    }

    /**
     * The prompt {@code ABOUT} block: the player's strongest, newest memories that
     * {@code audience} may hear ({@link SoulPrivacyPolicy}), as {@code - fact}.
     */
    static List<String> aboutLines(SoulTypes.SoulMind mind, UUID playerId, SoulPrivacyPolicy.Audience audience) {
        List<SoulTypes.PlayerMemory> mine = new ArrayList<>();
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (memory.playerId().equals(playerId) && SoulPrivacyPolicy.admits(memory, audience)) {
                mine.add(memory);
            }
        }
        if (mine.isEmpty()) {
            return List.of();
        }
        mine.sort(Comparator.comparingInt(SoulTypes.PlayerMemory::salience)
                .thenComparingInt(SoulTypes.PlayerMemory::day).reversed());
        List<String> lines = new ArrayList<>();
        int total = 0;
        for (SoulTypes.PlayerMemory memory : mine) {
            if (lines.size() == MAX_ABOUT_LINES) {
                break;
            }
            String line = "- " + memory.fact();
            int projected = total + line.length() + (lines.isEmpty() ? 0 : 1);
            if (projected > MAX_ABOUT_CHARS) {
                break;
            }
            lines.add(line);
            total = projected;
        }
        return List.copyOf(lines);
    }

    /**
     * How many of {@code playerId}'s memories {@code audience} may not hear — the count the
     * group assembler and banter director log (never the content).
     */
    static int withheldFor(SoulTypes.SoulMind mind, UUID playerId, SoulPrivacyPolicy.Audience audience) {
        int withheld = 0;
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (memory.playerId().equals(playerId) && !SoulPrivacyPolicy.admits(memory, audience)) {
                withheld++;
            }
        }
        return withheld;
    }

    /**
     * How many of {@code playerId}'s PRIVATE memories {@code audience} admits — nonzero only
     * under the alone-on-server exception. Counts policy-admitted memories, not the ones that
     * survive the ABOUT/anchor budgets, so it errs toward marking a scene privately seeded.
     */
    static int admittedPrivateFor(SoulTypes.SoulMind mind, UUID playerId, SoulPrivacyPolicy.Audience audience) {
        int admitted = 0;
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (memory.playerId().equals(playerId)
                    && memory.visibility() == SoulTypes.MemoryVisibility.PRIVATE
                    && SoulPrivacyPolicy.admits(memory, audience)) {
                admitted++;
            }
        }
        return admitted;
    }

    // === reset ===

    /**
     * Reset for one player: their memories move to the front of the archive (newest kept, capped
     * at {@link #MAX_ARCHIVED}) and their digest cursors go, so the next digest starts clean.
     */
    static SoulTypes.SoulMind archiveFor(SoulTypes.SoulMind mind, UUID playerId) {
        return archiveFor(mind, playerId, Map.of());
    }

    /**
     * As {@link #archiveFor(SoulTypes.SoulMind, UUID)}, then stores {@code restartAt} as this
     * player's digest cursors (#176). A deleted cursor reads as (0,0), which (a) makes the next
     * party digest re-read the whole party transcript a DM reset never archives, resurrecting the
     * memories the reset just archived, and (b) equals the {@code from} of a first-ever digest
     * still in flight, so its write-back check passes. Explicit post-reset cursors
     * ({@link #resetRestartCursors}) fix both: nothing written before the reset is read again, and
     * no pre-reset {@code from} can equal them, so {@link #digestSuperseded} discards the write.
     */
    static SoulTypes.SoulMind archiveFor(SoulTypes.SoulMind mind, UUID playerId,
                                         Map<String, SoulTypes.ConversationCursor> restartAt) {
        List<SoulTypes.PlayerMemory> mine = new ArrayList<>();
        List<SoulTypes.PlayerMemory> rest = new ArrayList<>();
        for (SoulTypes.PlayerMemory memory : mind.playerMemories()) {
            if (memory.playerId().equals(playerId)) {
                mine.add(memory);
            } else {
                rest.add(memory);
            }
        }
        String suffix = ":" + playerId;
        Map<String, SoulTypes.ConversationCursor> cursors = new LinkedHashMap<>();
        for (Map.Entry<String, SoulTypes.ConversationCursor> entry : mind.digestCursors().entrySet()) {
            if (!entry.getKey().endsWith(suffix)) {
                cursors.put(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<String, SoulTypes.ConversationCursor> entry : restartAt.entrySet()) {
            if (entry.getKey().endsWith(suffix) && entry.getValue() != null) {
                cursors.put(entry.getKey(), entry.getValue());
            }
        }
        if (mine.isEmpty() && cursors.equals(mind.digestCursors())) {
            return mind;
        }
        List<SoulTypes.PlayerMemory> archived = new ArrayList<>(mine);
        archived.addAll(mind.archivedPlayerMemories());
        if (archived.size() > MAX_ARCHIVED) {
            archived = new ArrayList<>(archived.subList(0, MAX_ARCHIVED));
        }
        return SoulMindOps.withDigestCursors(
                SoulMindOps.withArchivedPlayerMemories(
                        SoulMindOps.withPlayerMemories(mind, rest), archived),
                cursors);
    }

    /**
     * The digest cursors a reset of {@code playerId}'s DM thread leaves behind (#176): the DM
     * cursor at the start of the new epoch the reset opened, and the party cursor just past the
     * last record of the party transcript as it stood at the reset ({@code partyEnd}, from
     * {@link #transcriptEnd}; null when there is none, so no party cursor is written). Undigested
     * party lines from before the reset are pending digest input the reset clears.
     */
    static Map<String, SoulTypes.ConversationCursor> resetRestartCursors(
            UUID playerId, long newDirectEpoch, SoulTypes.ConversationCursor partyEnd) {
        Map<String, SoulTypes.ConversationCursor> out = new LinkedHashMap<>();
        out.put(SoulTypes.Channel.DIRECT.name() + ":" + playerId,
                new SoulTypes.ConversationCursor(newDirectEpoch, 0L));
        if (partyEnd != null) {
            out.put(SoulTypes.Channel.PARTY.name() + ":" + playerId, partyEnd);
        }
        return out;
    }

    /** The cursor just past the newest record of {@code records} (current epoch), or null when empty. */
    static SoulTypes.ConversationCursor transcriptEnd(List<SoulTypes.ConversationRecord> records) {
        if (records == null || records.isEmpty()) {
            return null;
        }
        long epoch = Long.MIN_VALUE;
        for (SoulTypes.ConversationRecord record : records) {
            epoch = Math.max(epoch, record.epoch());
        }
        long next = 0L;
        for (SoulTypes.ConversationRecord record : records) {
            if (record.epoch() == epoch) {
                next = Math.max(next, record.sequence() + 1);
            }
        }
        return new SoulTypes.ConversationCursor(epoch, next);
    }

    /**
     * The discard decision for a digest whose provider call finished: its write is abandoned when
     * the cursor it gathered from is no longer the stored one (a reset, or another digest, moved
     * it while the call was in flight).
     */
    static boolean digestSuperseded(SoulTypes.ConversationCursor gatheredFrom,
                                    SoulTypes.ConversationCursor storedNow) {
        return !Objects.equals(gatheredFrom, storedNow);
    }

    // === cursors ===

    /** The stored cursor for {@code cursorKey}, or the start of time when nothing is stored. */
    static SoulTypes.ConversationCursor cursorFor(SoulTypes.SoulMind mind, String cursorKey) {
        SoulTypes.ConversationCursor cursor = mind.digestCursors().get(cursorKey);
        return cursor == null ? new SoulTypes.ConversationCursor(0L, 0L) : cursor;
    }

    static SoulTypes.SoulMind withCursor(SoulTypes.SoulMind mind, String cursorKey,
                                         SoulTypes.ConversationCursor cursor) {
        Map<String, SoulTypes.ConversationCursor> cursors = new LinkedHashMap<>(mind.digestCursors());
        cursors.put(cursorKey, cursor);
        return SoulMindOps.withDigestCursors(mind, cursors);
    }
}

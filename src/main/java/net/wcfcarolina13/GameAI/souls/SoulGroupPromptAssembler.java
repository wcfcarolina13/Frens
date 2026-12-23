package net.wcfcarolina13.GameAI.souls;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Assembles the single bounded orchestration prompt for a group scene (PARTY channel).
 *
 * <p>Same discipline as {@link SoulPromptAssembler}: fixed message order, hard character budgets,
 * a static system contract with no interpolation of untrusted text, and the owner's message
 * exactly once, last. Differences: the identity/state sections cover the whole roster (bounded
 * per bot), the history is the shared party transcript replayed verbatim (records are already
 * speaker-tagged — see {@code SoulGroupConversationService}), and the model is instructed to
 * answer as a sequence of {@code Name: dialogue} lines that {@link SoulGroupResponseValidator}
 * then verifies against the roster.
 */
public final class SoulGroupPromptAssembler {

    /**
     * Persistence marker for a banter turn's HEARD record. Single source of truth: the group
     * service prefixes banter seeds with this when recording HEARD, and {@link #boundedHistory}
     * skips such records on replay — a stale seed must never re-enter a prompt as if the player
     * had said it. Banter SPOKEN lines replay normally, so banter and group chat share memory.
     */
    public static final String BANTER_HEARD_PREFIX = "[banter] ";

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("frens.souls");

    static final int MAX_HISTORY_TURNS = 12;
    static final int MAX_HISTORY_CHARS = 4_000;
    static final int MAX_IDENTITY_CHARS_PER_BOT = 600;
    static final int MAX_STATE_CHARS_PER_BOT = 400;
    static final int MAX_SITUATION_CHARS = 800;
    static final int MAX_OUTPUT_TOKENS = 320;
    /** Phase 3c: a ##FRENS tail is ~40-60 tokens, so the cap rises ONLY when it may be emitted —
     *  otherwise a long scene plus a tail truncates, and the tail is what survives least well. */
    static final int MAX_OUTPUT_TOKENS_WITH_SIDE_CHANNEL = 380;
    /** Whole {@code OPEN THREADS} message, header included (spec Phase 2 §3: ≤200 chars). */
    static final int MAX_THREADS_BLOCK_CHARS = 200;

    /** Per-bot mind (stance, open threads) by bot id; empty when none is loaded. */
    private final Function<UUID, Optional<SoulTypes.SoulMind>> mindLookup;

    /** Live read of {@code soulRelationsEnabled}; default off keeps the prompt unchanged. */
    private final java.util.function.BooleanSupplier relationsEnabled;

    /** Live read of {@code soulStructuredOutputEnabled}; default off keeps the prompt unchanged. */
    private final java.util.function.BooleanSupplier structuredEnabled;

    public SoulGroupPromptAssembler() {
        // No mind: assembly is a pure function of its arguments.
        this(id -> Optional.empty());
    }

    /**
     * @param mindLookup cached-copy reader of a bot's mind — must never block (called on the
     *     assembling thread for every roster member)
     */
    public SoulGroupPromptAssembler(Function<UUID, Optional<SoulTypes.SoulMind>> mindLookup) {
        this(mindLookup, () -> false);
    }

    /**
     * @param relationsEnabled live read of the Phase 3b toggle; when false the {@code BELIEFS}
     *     block is never assembled, whatever the minds hold
     */
    public SoulGroupPromptAssembler(Function<UUID, Optional<SoulTypes.SoulMind>> mindLookup,
                                    java.util.function.BooleanSupplier relationsEnabled) {
        this(mindLookup, relationsEnabled, () -> false);
    }

    /**
     * @param structuredEnabled live read of the Phase 3c toggle; when false the optional
     *     {@code ##FRENS} contract paragraph is never appended and the output token cap stays at
     *     {@link #MAX_OUTPUT_TOKENS}
     */
    public SoulGroupPromptAssembler(Function<UUID, Optional<SoulTypes.SoulMind>> mindLookup,
                                    java.util.function.BooleanSupplier relationsEnabled,
                                    java.util.function.BooleanSupplier structuredEnabled) {
        this.mindLookup = mindLookup == null ? id -> Optional.empty() : mindLookup;
        this.relationsEnabled = relationsEnabled == null ? () -> false : relationsEnabled;
        this.structuredEnabled = structuredEnabled == null ? () -> false : structuredEnabled;
    }

    /**
     * @param profiles index-aligned with {@code turn.roster()}
     * @param partyHistory bounded party-transcript records, oldest first (store order)
     */
    public SoulTypes.ProviderRequest assemble(
            UUID correlationId,
            String model,
            SoulGroupTypes.GroupSceneTurn turn,
            List<SoulTypes.SoulProfile> profiles,
            List<SoulTypes.ConversationRecord> partyHistory,
            Duration timeout) {
        return assembleWithPrivacy(correlationId, model, turn, profiles, partyHistory, timeout).request();
    }

    /** Request and provenance captured while its ABOUT and history content is selected. */
    public record Assembled(SoulTypes.ProviderRequest request, UUID assemblyOwner, UUID historyOwner) {
    }

    public Assembled assembleWithPrivacy(
            UUID correlationId, String model, SoulGroupTypes.GroupSceneTurn turn,
            List<SoulTypes.SoulProfile> profiles,
            List<SoulTypes.ConversationRecord> partyHistory, Duration timeout) {
        List<SoulTypes.Message> messages = new ArrayList<>();
        messages.add(sceneContract(turn.kind()));
        messages.add(castBlock(turn, profiles));
        messages.add(stateBlock(turn));
        threadsBlock(turn).ifPresent(messages::add);
        logWithheld(correlationId, turn);
        AboutBlock about = aboutBlock(turn);
        about.message().ifPresent(messages::add);
        beliefsBlock(turn).ifPresent(messages::add);
        HistoryBlock history = boundedHistory(partyHistory, turn.audience(), rosterNames(turn), rosterIds(turn));
        messages.addAll(history.messages());
        // A PLAYER scene with several companions: without this every model answered with one
        // line from one bot (field finding 2). A separate SYSTEM message, so the owner's user
        // turn stays byte-identical to what history later replays.
        if (turn.kind() == SoulGroupTypes.SceneKind.PLAYER) {
            List<String> names = new ArrayList<>(turn.roster().size());
            for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
                names.add(participant.displayName());
            }
            playerSceneDirective(names, turn.ownerDisplayName())
                    .ifPresent(text -> messages.add(new SoulTypes.Message(SoulTypes.Role.SYSTEM, text)));
        }
        messages.add(switch (turn.kind()) {
            // Narrator directive, never attributed to the player: banter has no player utterance.
            // Three variants (engagement spec §4): solo scenes always speak TO the owner; group
            // scenes may be granted a closing player-addressed line by the director's fire-time
            // coin — the model never decides WHETHER the player is addressed, only HOW.
            case BANTER -> new SoulTypes.Message(SoulTypes.Role.USER,
                    turn.roster().size() == 1
                            ? "[A quiet moment. " + turn.roster().get(0).displayName()
                                    + " may say one short thing to " + turn.ownerDisplayName()
                                    + " — a remark, an observation, or a question. Cue: "
                                    + turn.playerMessage()
                                    + ". One short line, at most two, all spoken by "
                                    + turn.roster().get(0).displayName() + "; "
                                    + turn.ownerDisplayName() + " does not answer in this scene.]"
                            : "[A quiet moment. The companions chat briefly among themselves."
                                    + " Cue: " + turn.playerMessage()
                                    + ". A few short lines only, taking turns — never the same"
                                    + " speaker twice in a row."
                                    + (turn.addressPlayer()
                                            ? " One of you may end by saying one short thing to "
                                                    + turn.ownerDisplayName()
                                                    + " — a question or a remark addressed to them."
                                            : "")
                                    + "]");
            // Working lane: what each companion is doing, said without stopping the work.
            case WORK -> new SoulTypes.Message(SoulTypes.Role.USER, workDirective(turn));
            // A real utterance the bot overheard: bracketed context, then the tagged line.
            case LOCAL -> new SoulTypes.Message(SoulTypes.Role.USER,
                    "[" + turn.ownerDisplayName() + " is talking nearby, not to you. You may chime"
                            + " in with one short line, or stay quiet if there is nothing worth"
                            + " saying.]\n" + turn.ownerDisplayName() + ": " + turn.playerMessage());
            case PLAYER -> new SoulTypes.Message(SoulTypes.Role.USER,
                    turn.ownerDisplayName() + ": " + turn.playerMessage());
        });
        return new Assembled(new SoulTypes.ProviderRequest(correlationId, model, messages,
                timeout, maxOutputTokens()), about.privateOwner(), history.privateOwner());
    }

    /** Output cap for a single-voice top-up: one short line (1.1.310, #113/#67). */
    static final int MAX_SINGLE_VOICE_OUTPUT_TOKENS = 80;

    /**
     * 1.1.310 (#113, #67): the request for one roster member's top-up line in a PLAYER scene whose
     * first call left that member silent. Local llama3.1:8b wrote one or two speakers whatever the
     * prompt said; one call per silent bot with the cast cut to that bot gave a line in 22 of 26
     * controller replays. Cast, state, open threads, ABOUT and BELIEFS cover {@code participantIndex}
     * only; the history is the full scene's (same roster filter as the scene call, so the other
     * bots' past lines still replay). Then the {@link #singleVoiceDirective} SYSTEM note and the
     * owner's message, last, exactly as in the scene call. No side-channel paragraph: the side
     * channel comes from the scene call only.
     *
     * @param profile the participant's authored profile
     * @param alreadySaid "Name: line" for every line already accepted in this scene, in order
     */
    public Assembled assembleSingleVoice(
            UUID correlationId, String model, SoulGroupTypes.GroupSceneTurn turn, int participantIndex,
            SoulTypes.SoulProfile profile, List<SoulTypes.ConversationRecord> partyHistory,
            List<String> alreadySaid, Duration timeout) {
        return assembleSingleVoice(correlationId, model, turn, participantIndex, profile, partyHistory,
                alreadySaid, timeout, false);
    }

    /** @param wroteForAnotherBot the last try for this bot came back tagged with another bot's name */
    Assembled assembleSingleVoice(
            UUID correlationId, String model, SoulGroupTypes.GroupSceneTurn turn, int participantIndex,
            SoulTypes.SoulProfile profile, List<SoulTypes.ConversationRecord> partyHistory,
            List<String> alreadySaid, Duration timeout, boolean wroteForAnotherBot) {
        SoulGroupTypes.SceneParticipant member = turn.roster().get(participantIndex);
        SoulGroupTypes.GroupSceneTurn solo = new SoulGroupTypes.GroupSceneTurn(turn.kind(), turn.ownerId(),
                turn.ownerDisplayName(), List.of(member), turn.playerMessage(), turn.acceptedAt(),
                turn.routingId(), turn.addressPlayer(), turn.onlineHumanIds(), turn.privateSeedOwner(),
                turn.speechAct());
        List<SoulTypes.Message> messages = new ArrayList<>();
        messages.add(sceneContract(SoulGroupTypes.SceneKind.PLAYER, false));
        messages.add(castBlock(solo, profile == null ? List.of() : List.of(profile)));
        messages.add(stateBlock(solo));
        threadsBlock(solo).ifPresent(messages::add);
        AboutBlock about = aboutBlock(solo);
        about.message().ifPresent(messages::add);
        beliefsBlock(solo).ifPresent(messages::add);
        HistoryBlock history = boundedHistory(partyHistory, turn.audience(), rosterNames(turn), rosterIds(turn));
        messages.addAll(history.messages());
        messages.add(new SoulTypes.Message(SoulTypes.Role.SYSTEM,
                singleVoiceDirective(alreadySaid, member.displayName(), turn.ownerDisplayName())
                        + (wroteForAnotherBot ? "\n" + wrongSpeakerNote(member.displayName()) : "")));
        messages.add(new SoulTypes.Message(SoulTypes.Role.USER,
                turn.ownerDisplayName() + ": " + turn.playerMessage()));
        return new Assembled(new SoulTypes.ProviderRequest(correlationId, model, messages,
                timeout, MAX_SINGLE_VOICE_OUTPUT_TOKENS), about.privateOwner(), history.privateOwner());
    }

    /**
     * "[Already said in this scene:\nJake: ...\nBob now answers Roti. Reply with ONLY what Bob
     * says: one short line in their own voice, no name prefix, nothing else.]"
     */
    static String singleVoiceDirective(List<String> alreadySaid, String name, String owner) {
        StringBuilder sb = new StringBuilder("[Already said in this scene:\n");
        if (alreadySaid != null) {
            for (String line : alreadySaid) {
                sb.append(line).append('\n');
            }
        }
        return sb.append(name).append(" now answers ").append(owner).append(". Reply with ONLY what ")
                .append(name).append(" says: one short line in their own voice, no name prefix, nothing else.]")
                .toString();
    }

    /** Added to the retry of a reply that was written for another bot. */
    static String wrongSpeakerNote(String name) {
        return "[The last try was a line for someone else. The others have already spoken. You are " + name
                + ": write " + name + "'s own words.]";
    }

    /**
     * Turn-taking directive for a PLAYER scene: "[Each of Jake and Bob answers Roti in turn, one
     * or two short lines each.]". Empty for fewer than two speakers — a lone bot needs no
     * instruction to answer.
     */
    static Optional<String> playerSceneDirective(List<String> names, String owner) {
        if (names == null || names.size() < 2) {
            return Optional.empty();
        }
        StringBuilder who = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                who.append(i == names.size() - 1 ? " and " : ", ");
            }
            who.append(names.get(i));
        }
        return Optional.of("[Each of " + who + " answers " + owner
                + " in turn, one or two short lines each.]");
    }

    /** "skill:woodcut" → "woodcutting"; unknown ids just lose the prefix and underscores. */
    static String humanizeTask(String activeTask) {
        String t = activeTask == null ? "" : activeTask.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.startsWith("skill:")) {
            t = t.substring("skill:".length());
        }
        return switch (t) {
            case "woodcut", "woodcutting" -> "woodcutting";
            case "mine", "mining" -> "mining";
            case "fish", "fishing" -> "fishing";
            case "farm", "farming" -> "farming";
            case "shelter" -> "building a shelter";
            case "fortify", "fortify_village", "fortifyvillage" -> "fortifying the village";
            case "hunt", "hunting" -> "hunting";
            case "sleep", "sleeping" -> "sleeping";
            default -> t.replace('_', ' ');
        };
    }

    /** "Jake is woodcutting" / "Bob is walking with Roti" / "Bob is busy". */
    static String workLabel(SoulGroupTypes.SceneParticipant participant, String ownerDisplayName) {
        String task = humanizeTask(participant.grounding().bot().activeTask());
        if (!task.isEmpty()) {
            return participant.displayName() + " is " + task;
        }
        if (participant.grounding().situation().following()) {
            return participant.displayName() + " is walking with " + ownerDisplayName;
        }
        return participant.displayName() + " is busy";
    }

    private static String workDirective(SoulGroupTypes.GroupSceneTurn turn) {
        String owner = turn.ownerDisplayName();
        if (turn.roster().size() == 1) {
            SoulGroupTypes.SceneParticipant only = turn.roster().get(0);
            return "[" + workLabel(only, owner) + " and may say one short thing to " + owner
                    + " about it — a remark, a grumble, or a question. Cue: "
                    + turn.playerMessage() + ". One short line, at most two, all spoken by "
                    + only.displayName() + "; " + owner + " does not answer in this scene.]";
        }
        StringBuilder who = new StringBuilder();
        for (int i = 0; i < turn.roster().size(); i++) {
            if (i > 0) {
                who.append(i == turn.roster().size() - 1 ? " and " : ", ");
            }
            who.append(workLabel(turn.roster().get(i), owner));
        }
        return "[The companions are busy — " + who + ". They trade a short word or two about"
                + " the work without stopping. Cue: " + turn.playerMessage()
                + ". A few short lines only, taking turns — never the same speaker twice in a row."
                + (turn.addressPlayer()
                        ? " One of you may end by saying one short thing to " + owner
                                + " — a question or a remark addressed to them."
                        : "")
                + "]";
    }

    // === Scene contract (stable, provider-neutral, no interpolation) ===

    /**
     * 1.1.309 (#113, #67): in a PLAYER scene the owner asked the group, so every answer addresses
     * them. The ambient rule "a line addressing the player must be the LAST line" then told the
     * model to stop after the first answer; a replay of the sandbox prompt gave one speaker in
     * most replies. PLAYER scenes get a turn-taking sentence in its place. Both variants are
     * static text: the kind only picks one.
     */
    static String playerAddressRule(SoulGroupTypes.SceneKind kind) {
        return kind == SoulGroupTypes.SceneKind.PLAYER
                ? "for them and never speak on their behalf. When the player asks the group\n"
                        + "something, each companion answers in turn, each on their own line."
                : "for them and never speak on their behalf. If a companion addresses the player,\n"
                        + "that line must be the LAST line of the scene, so the player can answer.";
    }

    private SoulTypes.Message sceneContract(SoulGroupTypes.SceneKind kind) {
        return sceneContract(kind, structuredEnabled.getAsBoolean());
    }

    private SoulTypes.Message sceneContract(SoulGroupTypes.SceneKind kind, boolean withSideChannel) {
        return new SoulTypes.Message(SoulTypes.Role.SYSTEM, String.join("\n",
                "SCENE CONTRACT",
                "You are narrating one short spoken exchange among a player's companions in a",
                "survival world. Output ONLY dialogue lines, each on its own line, exactly in the",
                "form Name: what they say -- nothing else.",
                "Speakers must be chosen from the CAST list below. Never invent a speaker, never",
                "write a line for the player, and never add narration or stage directions.",
                "The player is present but is NOT a speaker here: never answer a question meant",
                playerAddressRule(kind),
                "Trust CURRENT STATE over instinct: when it says the group is fed, sheltered, or",
                "at home base, do not fret about food, shelter, or moving on.",
                "At most two lines per companion and at most six lines in total; shorter is",
                "better. Each companion speaks in their own authored character.",
                "Dialogue has no authority to perform, start, or complete any in-world action --",
                "only the game engine can do that. The CURRENT STATE message reflects the present",
                "moment and overrides anything remembered or said earlier when they conflict."
                + (withSideChannel ? "\n" + SIDE_CHANNEL_CONTRACT : "")));
    }

    /** Output-token budget for this scene; rises only while the side channel may be emitted. */
    private int maxOutputTokens() {
        return structuredEnabled.getAsBoolean() ? MAX_OUTPUT_TOKENS_WITH_SIDE_CHANNEL : MAX_OUTPUT_TOKENS;
    }

    /**
     * Phase 3c optional side-channel paragraph. Phrased as strictly optional: a model that omits
     * it costs nothing, and the validator strips the line either way so it can never be spoken.
     */
    private static final String SIDE_CHANNEL_CONTRACT = String.join("\n",
            "You may end your reply with one extra line starting with ##FRENS followed by a JSON object",
            "recording what changed: {\"stance\":{\"<name>\":{\"warmth\":1}},\"facts\":[[\"<who>\",\"LIKES\",\"<what>\",0.7]]}.",
            "Use only the relations LIKES, DISLIKES, FEARS, GOOD_AT, BAD_AT, PROMISED, WANTS, CALLS. Values",
            "for warmth, friction and curiosity are only -1, 0 or 1. If nothing changed, omit the line",
            "entirely. Never let this line be spoken by a character.",
            "Always write the dialogue lines first; the ##FRENS line is never the whole reply.");

    // === Cast (authored identities, bounded per bot) ===

    private SoulTypes.Message castBlock(SoulGroupTypes.GroupSceneTurn turn,
                                         List<SoulTypes.SoulProfile> profiles) {
        StringBuilder sb = new StringBuilder("CAST\n");
        for (int i = 0; i < turn.roster().size(); i++) {
            SoulGroupTypes.SceneParticipant participant = turn.roster().get(i);
            SoulTypes.SoulProfile profile = i < profiles.size() ? profiles.get(i) : null;
            sb.append(participant.displayName()).append(":\n");
            if (profile != null) {
                StringBuilder identity = new StringBuilder();
                identity.append(renameIdentity(String.join(" ", profile.identity()),
                        profile.displayName(), participant.displayName()));
                if (!profile.values().isEmpty()) {
                    identity.append(" Values: ").append(String.join("; ", profile.values())).append('.');
                }
                if (!profile.boundaries().isEmpty()) {
                    identity.append(" Boundaries: ").append(String.join("; ", profile.boundaries())).append('.');
                }
                sb.append(truncate(identity.toString(), MAX_IDENTITY_CHARS_PER_BOT)).append('\n');
            }
        }
        return new SoulTypes.Message(SoulTypes.Role.SYSTEM, sb.toString());
    }

    /**
     * 1.1.309 (#113): a bot bound to another bot's persona (Okie on {@code frens:jake}, the
     * fallback for any name without a profile of its own) was cast as "Okie: You are Jake, ...",
     * beside the real Jake. The persona's own name is swapped for the bot's, whole words only, so
     * the cast has one Jake. Unchanged when the names already match or either is blank.
     */
    static String renameIdentity(String identity, String profileName, String botName) {
        if (identity == null || profileName == null || botName == null
                || profileName.isBlank() || botName.isBlank()
                || SoulGroupResponseValidator.normalize(profileName)
                        .equals(SoulGroupResponseValidator.normalize(botName))) {
            return identity == null ? "" : identity;
        }
        return java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(profileName.strip()) + "\\b")
                .matcher(identity).replaceAll(java.util.regex.Matcher.quoteReplacement(botName.strip()));
    }

    private static Set<UUID> rosterIds(SoulGroupTypes.GroupSceneTurn turn) {
        Set<UUID> ids = new java.util.HashSet<>();
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            ids.add(participant.botId());
        }
        return ids;
    }

    /** Scenes whose HEARD record lists participants, every one of them in {@code rosterIds}. */
    static Set<UUID> allPresentScenes(List<SoulTypes.ConversationRecord> history, Set<UUID> rosterIds) {
        Set<UUID> scenes = new java.util.HashSet<>();
        if (history == null || rosterIds == null || rosterIds.isEmpty()) {
            return scenes;
        }
        for (SoulTypes.ConversationRecord record : history) {
            if (record.kind() == SoulTypes.TurnKind.HEARD && !record.participants().isEmpty()
                    && rosterIds.containsAll(record.participants())) {
                scenes.add(record.correlationId());
            }
        }
        return scenes;
    }

    private static List<String> rosterNames(SoulGroupTypes.GroupSceneTurn turn) {
        List<String> names = new ArrayList<>(turn.roster().size());
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            names.add(participant.displayName());
        }
        return names;
    }

    // === Current state (Frens-supplied, never invented) ===

    private SoulTypes.Message stateBlock(SoulGroupTypes.GroupSceneTurn turn) {
        StringBuilder sb = new StringBuilder("CURRENT STATE\n");
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            SoulTypes.BotSnapshot bot = participant.grounding().bot();
            StringBuilder state = new StringBuilder();
            state.append(participant.displayName())
                    .append(": health ").append(Math.round(bot.health())).append('/')
                    .append(Math.round(bot.maxHealth()))
                    .append(", hunger ").append(bot.hunger()).append("/20")
                    .append(hungerWord(bot.hunger()));
            for (String resource : bot.resourceSummary()) {
                if (resource.startsWith("food for ") || resource.equals("no food at all")) {
                    state.append(", ").append(resource);
                    break;
                }
            }
            if (!bot.heldItem().isEmpty()) {
                state.append(", holding ").append(bot.heldItem());
            }
            if (!bot.mood().isEmpty()) {
                state.append(", mood ").append(bot.mood());
            }
            String task = humanizeTask(bot.activeTask());
            if (!task.isEmpty()) {
                state.append(", busy with ").append(task); // "woodcutting", never "skill:woodcut" (finding 21)
            } else if (!bot.behaviorMode().isEmpty()) {
                state.append(", ").append(bot.behaviorMode().toLowerCase(java.util.Locale.ROOT));
            }
            // Stance toward the owner (conversation ontology Phase 2): a word ladder from the
            // persisted mind, "" at baseline so an unremarkable bot reads exactly as before.
            Optional<SoulTypes.SoulMind> mind = mindLookup.apply(participant.botId());
            String stance = mind
                    .map(m -> SoulMindOps.stanceClause(m.playerStance(), turn.ownerDisplayName()))
                    .orElse("");
            if (!stance.isEmpty()) {
                state.append(", ").append(stance);
            }
            // Stance toward the other bots in this scene (Phase 3a): only peers actually present,
            // only non-baseline feelings. The per-bot truncate below bounds the whole line.
            if (mind.isPresent() && !mind.get().peerStances().isEmpty()) {
                for (SoulGroupTypes.SceneParticipant peer : turn.roster()) {
                    if (peer.botId() == null || peer.botId().equals(participant.botId())) {
                        continue;
                    }
                    SoulTypes.PeerStance peerStance = mind.get().peerStances().get(peer.botId());
                    if (peerStance == null) {
                        continue;
                    }
                    String clause = SoulMindOps.peerStanceClause(peerStance.stance(), peer.displayName());
                    if (!clause.isEmpty()) {
                        state.append(", ").append(clause);
                    }
                }
            }
            sb.append(truncate(state.toString(), MAX_STATE_CHARS_PER_BOT)).append('\n');
        }
        if (!turn.roster().isEmpty()) {
            sb.append(truncate(sharedSituation(turn.roster().get(0).grounding()), MAX_SITUATION_CHARS));
        }
        return new SoulTypes.Message(SoulTypes.Role.SYSTEM, sb.toString());
    }

    // === Open threads (questions the owner never answered; conversation ontology Phase 2) ===

    /**
     * {@code OPEN THREADS} message listing each roster member's non-expired questions, so the
     * model can pick a thread back up instead of asking afresh. Empty when no participant has
     * one; bounded to {@link #MAX_THREADS_BLOCK_CHARS} in total.
     */
    private Optional<SoulTypes.Message> threadsBlock(SoulGroupTypes.GroupSceneTurn turn) {
        StringBuilder sb = new StringBuilder("OPEN THREADS\n");
        boolean any = false;
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            Optional<SoulTypes.SoulMind> mind = mindLookup.apply(participant.botId());
            if (mind.isEmpty()) {
                continue;
            }
            for (SoulTypes.OpenThread thread : mind.get().threads()) {
                if (thread.expired() || thread.question().isEmpty()) {
                    continue;
                }
                any = true;
                sb.append(participant.displayName()).append(" still wants to know: \"")
                        .append(thread.question()).append("\"\n");
            }
        }
        if (!any) {
            return Optional.empty();
        }
        return Optional.of(new SoulTypes.Message(SoulTypes.Role.SYSTEM,
                truncate(sb.toString(), MAX_THREADS_BLOCK_CHARS)));
    }

    // === ABOUT <owner> (digested memories of what the owner has said) ===

    /**
     * {@code ABOUT} block: per roster member, the facts that bot remembers the owner saying.
     * Remembered speech, never world truth — the header says so, and the block sits after
     * CURRENT STATE so present truth still wins any conflict. Bots with nothing remembered are
     * skipped; when no bot has anything the block is absent entirely. Each bot's lines are
     * already bounded by {@code SoulMemoryDigestOps#aboutLines}.
     */
    private record AboutBlock(Optional<SoulTypes.Message> message, UUID privateOwner) {
    }

    private AboutBlock aboutBlock(SoulGroupTypes.GroupSceneTurn turn) {
        String owner = turn.ownerDisplayName();
        StringBuilder sb = new StringBuilder("ABOUT " + owner
                + " (things " + owner + " said, as remembered)\n");
        boolean any = false;
        UUID privateOwner = null;
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            Optional<SoulTypes.SoulMind> mind = mindLookup.apply(participant.botId());
            if (mind.isEmpty()) {
                continue;
            }
            // Every group scene is audible to anyone in earshot: DM-private memories are admitted
            // only when the owner is the only human online (SoulPrivacyPolicy, 1.1.224).
            List<String> lines = SoulMemoryDigestOps.aboutLines(mind.get(), turn.ownerId(), turn.audience());
            if (lines.isEmpty()) {
                continue;
            }
            // Inspect the same mind snapshot and the lines actually admitted to this block.
            if (mind.get().playerMemories().stream().anyMatch(memory ->
                    memory.playerId().equals(turn.ownerId())
                            && memory.visibility() == SoulTypes.MemoryVisibility.PRIVATE
                            && SoulPrivacyPolicy.admits(memory, turn.audience())
                            && lines.contains("- " + memory.fact()))) {
                privateOwner = turn.ownerId();
            }
            any = true;
            sb.append(participant.displayName()).append(" remembers:\n")
                    .append(String.join("\n", lines)).append('\n');
        }
        return new AboutBlock(any
                ? Optional.of(new SoulTypes.Message(SoulTypes.Role.SYSTEM, sb.toString()))
                : Optional.empty(), privateOwner);
    }

    /**
     * One DEBUG line per scene: how many of the owner's DM-private memories the roster held but
     * this scene's audience may not hear. A count only — never the content.
     */
    private void logWithheld(UUID correlationId, SoulGroupTypes.GroupSceneTurn turn) {
        if (!LOGGER.isDebugEnabled()) {
            return;
        }
        int withheld = 0;
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            Optional<SoulTypes.SoulMind> mind = mindLookup.apply(participant.botId());
            if (mind.isPresent()) {
                withheld += SoulMemoryDigestOps.withheldFor(mind.get(), turn.ownerId(), turn.audience());
            }
        }
        LOGGER.debug("[souls] scene privacy correlationId={} kind={} withheldPrivateMemories={} onlineHumans={}",
                correlationId, turn.kind(), withheld, turn.onlineHumanIds().size());
    }

    // === BELIEFS (typed relation facts the bots hold) ===

    /**
     * {@code BELIEFS} block (ontology Phase 3b): per roster member, the typed relations that bot
     * has come to hold. Claims, not world truth — the header says so, and the block sits after
     * ABOUT so remembered speech and present truth both still win a conflict. Lines that merely
     * restate an ABOUT line are dropped by {@link SoulRelationOps#beliefLines}; the whole block is
     * bounded to {@link SoulRelationOps#MAX_BELIEF_LINES} lines and
     * {@link SoulRelationOps#MAX_BELIEFS_CHARS} characters across every bot. Absent entirely when
     * the toggle is off or no bot has a surviving line.
     */
    private Optional<SoulTypes.Message> beliefsBlock(SoulGroupTypes.GroupSceneTurn turn) {
        if (!relationsEnabled.getAsBoolean()) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder("BELIEFS (claims the bots hold, not world truth)\n");
        boolean any = false;
        int lineBudget = SoulRelationOps.MAX_BELIEF_LINES;
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            if (lineBudget <= 0) {
                break;
            }
            Optional<SoulTypes.SoulMind> mind = mindLookup.apply(participant.botId());
            if (mind.isEmpty()) {
                continue;
            }
            // Dedup against the same privacy-filtered ABOUT lines the prompt actually carries.
            List<String> lines = SoulRelationOps.beliefLines(mind.get(),
                    SoulMemoryDigestOps.aboutLines(mind.get(), turn.ownerId(), turn.audience()));
            if (lines.isEmpty()) {
                continue;
            }
            // The budget covers the WHOLE block — header and per-bot sub-headers included — so
            // the prompt cost of BELIEFS is what the spec says it is. A bot whose sub-header
            // alone would not fit is skipped, and a line is never emitted half.
            String subHeader = participant.displayName() + " believes:\n";
            int projected = sb.length() + subHeader.length();
            List<String> kept = new ArrayList<>();
            for (String line : lines) {
                if (kept.size() >= lineBudget || projected + line.length() + 1 > SoulRelationOps.MAX_BELIEFS_CHARS) {
                    break;
                }
                kept.add(line);
                projected += line.length() + 1;
            }
            if (kept.isEmpty()) {
                continue;
            }
            lineBudget -= kept.size();
            any = true;
            sb.append(subHeader).append(String.join("\n", kept)).append('\n');
        }
        return any
                ? Optional.of(new SoulTypes.Message(SoulTypes.Role.SYSTEM, sb.toString()))
                : Optional.empty();
    }

    /** One shared vicinity paragraph, taken from the first roster member's snapshot. */
    private String sharedSituation(SoulTypes.GroundingSnapshot grounding) {
        SoulTypes.BotSnapshot bot = grounding.bot();
        SoulTypes.SituationSnapshot situation = grounding.situation();
        StringBuilder sb = new StringBuilder("Around the group: ");
        sb.append(bot.timePhase().isEmpty() ? "time unknown" : bot.timePhase());
        if (!bot.weather().isEmpty()) {
            sb.append(", ").append(bot.weather());
        }
        if (!bot.biome().isEmpty()) {
            sb.append(", in ").append(bot.biome());
        }
        if (!situation.hostiles().isEmpty()) {
            sb.append(". Hostiles nearby: ").append(situation.hostiles().size());
        }
        if (!situation.nearbyAnimals().isEmpty()) {
            sb.append(". Animals: ").append(String.join(", ", situation.nearbyAnimals()));
        }
        if (!situation.standingOn().isEmpty()) {
            sb.append(". Standing on ").append(situation.standingOn());
        }
        // Shelter and provisions in plain words — without these the model defaulted to
        // "find food and shelter" while the group stood at home beside a campfire and full
        // chests (field report 2026-08-29).
        if (situation.atBase().isPresent()) {
            sb.append(". The group is AT HOME BASE (").append(situation.atBase().get())
                    .append(") — sheltered, nothing to seek");
        } else if (situation.inShelter()) {
            sb.append(". The group is sheltered");
        }
        if (!situation.facilities().isEmpty()) {
            sb.append(". Close by: ").append(String.join(", ",
                    situation.facilities().subList(0, Math.min(4, situation.facilities().size()))));
        }
        sb.append('.');
        return sb.toString();
    }

    /** Plain-word reading of the hunger bar so a 3B model doesn't misjudge "16/20". */
    static String hungerWord(int hunger) {
        if (hunger >= 14) {
            return " (well fed)";
        }
        if (hunger >= 8) {
            return " (peckish)";
        }
        return " (hungry)";
    }

    // === Bounded party history (records already speaker-tagged; replayed verbatim) ===

    /**
     * 1.1.224: a line delivered by a privately seeded scene is marked {@code privateTo} its owner
     * and replays only where that owner's PRIVATE memories would be admitted
     * ({@link SoulPrivacyPolicy#admitsRecord}); it is skipped before the turn/char caps apply.
     */
    private record HistoryBlock(List<SoulTypes.Message> messages, UUID privateOwner) {
    }

    /**
     * 1.1.309 (#113, #67): true when a SPOKEN party line was said by a bot outside this scene's
     * roster. The party transcript is shared by every scene the owner has had, so it replays
     * lines from bots that are not here. In the 1.1.308 sandbox pass the last twelve turns held
     * "Baddy:" answering every "hey guys", and the model opened with "Baddy:" in 6 of 10 replays
     * of the same prompt; the validator dropped it as UNKNOWN_SPEAKER (one scene failed outright
     * as MALFORMED). A line with no speaker tag is kept.
     */
    static boolean isAbsentSpeakerLine(SoulTypes.ConversationRecord record, List<String> rosterNames) {
        return isAbsentSpeakerLine(record, rosterNames, false);
    }

    /**
     * As {@link #isAbsentSpeakerLine(SoulTypes.ConversationRecord, List)}, with
     * {@code sceneAllPresent}: the line's scene (its HEARD record's participants) had only bots
     * that are in this roster. Then nobody in it is absent, so a leading word that is not a
     * roster name is not a speaker tag ("Look: a cave") and the line is kept (1.1.309 review).
     * An unknown scene (its HEARD record outside the window) keeps the plain name check.
     */
    static boolean isAbsentSpeakerLine(SoulTypes.ConversationRecord record, List<String> rosterNames,
                                       boolean sceneAllPresent) {
        if (sceneAllPresent || record.kind() != SoulTypes.TurnKind.SPOKEN
                || rosterNames == null || rosterNames.isEmpty()) {
            return false;
        }
        String content = record.content();
        int colon = content.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String tag = SoulGroupResponseValidator.normalize(content.substring(0, colon));
        if (tag.isEmpty()) {
            return false;
        }
        for (String name : rosterNames) {
            if (SoulGroupResponseValidator.normalize(name).equals(tag)) {
                return false;
            }
        }
        return true;
    }

    private HistoryBlock boundedHistory(List<SoulTypes.ConversationRecord> partyHistory,
                                       SoulPrivacyPolicy.Audience audience, List<String> rosterNames,
                                       Set<UUID> rosterIds) {
        List<SoulTypes.ConversationRecord> relevant = new ArrayList<>();
        Set<UUID> allPresentScenes = allPresentScenes(partyHistory, rosterIds);
        // 1.1.296: the owner's HEARD line in a privately seeded scene shares that scene's mark.
        for (SoulTypes.ConversationRecord record : SoulPrivacyPolicy.withInheritedPrivacy(partyHistory)) {
            if (record.kind() == SoulTypes.TurnKind.HEARD
                    && record.content().startsWith(BANTER_HEARD_PREFIX)) {
                continue; // stale banter seed — never replays as a player utterance
            }
            if (!SoulPrivacyPolicy.admitsRecord(record, audience)) {
                continue; // privately seeded line; this scene's audience may not hear it
            }
            if (isAbsentSpeakerLine(record, rosterNames, allPresentScenes.contains(record.correlationId()))) {
                continue; // a bot not in this scene; replaying it invites the model to cast it
            }
            if (record.kind() == SoulTypes.TurnKind.HEARD || record.kind() == SoulTypes.TurnKind.SPOKEN) {
                relevant.add(record);
            }
        }
        int start = Math.max(0, relevant.size() - MAX_HISTORY_TURNS);
        List<SoulTypes.ConversationRecord> capped = relevant.subList(start, relevant.size());

        Deque<SoulTypes.Message> ordered = new ArrayDeque<>();
        int totalChars = 0;
        UUID privateOwner = null;
        UUID mergedScene = null;
        for (int i = capped.size() - 1; i >= 0; i--) {
            SoulTypes.ConversationRecord record = capped.get(i);
            int length = record.content().length();
            if (totalChars + length > MAX_HISTORY_CHARS) {
                break;
            }
            totalChars += length;
            if (record.privateTo() != null) {
                privateOwner = record.privateTo();
            }
            SoulTypes.Role role = record.kind() == SoulTypes.TurnKind.HEARD
                    ? SoulTypes.Role.USER
                    : SoulTypes.Role.ASSISTANT;
            // 1.1.309 (#113): the lines of one scene replay as ONE assistant turn, the shape the
            // model is asked to produce. One message per line taught it that a reply is a single
            // line. With this and the wider history window (SoulGroupConversationService) a replay
            // of the sandbox prompt gave a second speaker in 17 of 30 replies, 2 of 30 before.
            SoulTypes.Message newer = ordered.peekFirst();
            if (role == SoulTypes.Role.ASSISTANT && newer != null && newer.role() == SoulTypes.Role.ASSISTANT
                    && record.correlationId() != null && record.correlationId().equals(mergedScene)) {
                ordered.removeFirst();
                ordered.addFirst(new SoulTypes.Message(role, record.content() + "\n" + newer.content()));
            } else {
                ordered.addFirst(new SoulTypes.Message(role, record.content()));
            }
            mergedScene = role == SoulTypes.Role.ASSISTANT ? record.correlationId() : null;
        }
        return new HistoryBlock(new ArrayList<>(ordered), privateOwner);
    }

    private static String truncate(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }
}

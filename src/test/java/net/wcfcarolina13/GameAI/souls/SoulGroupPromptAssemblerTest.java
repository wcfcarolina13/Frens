package net.wcfcarolina13.GameAI.souls;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks in the group-scene prompt: fixed message order (scene contract first, owner message
 * last exactly once), cast/state blocks for every roster member, verbatim speaker-tagged party
 * history under the group budgets, and request metadata.
 */
class SoulGroupPromptAssemblerTest {

    private final SoulGroupPromptAssembler assembler = new SoulGroupPromptAssembler();

    private static SoulTypes.GroundingSnapshot grounding(UUID botId, String name) {
        SoulTypes.BotSnapshot bot = new SoulTypes.BotSnapshot(botId, name, "overworld", "plains",
                0, 64, 0, true, "dusk", "clear", 17f, 20f, 14, 5, "iron sword", 10, 36,
                List.of(), "cheerful", "FOLLOW", "skill:woodcut", "running", "home", "Bradley",
                true, 0, true, Optional.empty());
        return new SoulTypes.GroundingSnapshot(SoulTypes.Reachability.LOCAL, bot,
                Optional.empty(), Instant.EPOCH);
    }

    private static SoulGroupTypes.GroupSceneTurn turn(String message) {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        return new SoulGroupTypes.GroupSceneTurn(owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")),
                        new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"))),
                message, Instant.EPOCH, UUID.randomUUID());
    }

    private static SoulGroupTypes.GroupSceneTurn localTurn(String message) {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.LOCAL, owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake"))),
                message, Instant.EPOCH, UUID.randomUUID());
    }

    private static SoulTypes.SoulProfile profile(String id, String displayName) {
        return new SoulTypes.SoulProfile(id, displayName,
                List.of("A loyal companion who loves mining.", "Wry sense of humor."),
                List.of("honesty"), List.of("never spoils quests"), List.of());
    }

    private static SoulTypes.ConversationRecord record(long seq, SoulTypes.TurnKind kind, String content) {
        return new SoulTypes.ConversationRecord(UUID.randomUUID(), 0L, seq, kind, content,
                Instant.EPOCH, "", "", null, null);
    }

    @Test
    void messageOrderContractFirstOwnerMessageLastExactlyOnce() {
        SoulGroupTypes.GroupSceneTurn turn = turn("what should we do tonight");
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "llama3.1:8b",
                turn, List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(60));

        List<SoulTypes.Message> messages = request.messages();
        assertEquals(SoulTypes.Role.SYSTEM, messages.get(0).role());
        assertTrue(messages.get(0).content().startsWith("SCENE CONTRACT"));
        SoulTypes.Message last = messages.get(messages.size() - 1);
        assertEquals(SoulTypes.Role.USER, last.role());
        assertEquals("Bradley: what should we do tonight", last.content());
        long ownerMessages = messages.stream()
                .filter(m -> m.content().equals("Bradley: what should we do tonight")).count();
        assertEquals(1, ownerMessages);
    }

    @Test
    void stateLineNamesTheTaskInWords() {
        // Finding 21: "busy with skill:woodcut" put a raw id in front of the model.
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("what are you up to"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(60));
        String all = request.messages().stream().map(SoulTypes.Message::content)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(all.contains("busy with woodcutting"), all);
        assertFalse(all.contains("skill:woodcut"), all);
    }

    @Test
    void twoBotPlayerSceneGetsATurnTakingDirectiveJustBeforeTheOwnerLine() {
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("what should we do tonight"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(60));
        List<SoulTypes.Message> messages = request.messages();
        SoulTypes.Message directive = messages.get(messages.size() - 2);
        assertEquals(SoulTypes.Role.SYSTEM, directive.role());
        assertEquals("[Each of Jake and Sara answers Bradley in turn, one or two short lines each.]",
                directive.content());
        // The owner's turn is unchanged: history replays exactly this string.
        assertEquals("Bradley: what should we do tonight", messages.get(messages.size() - 1).content());
    }

    @Test
    void playerSceneDirectiveNamesEveryoneAndSkipsALoneBot() {
        assertEquals(Optional.of("[Each of Jake, Bob and Sara answers Roti in turn, one or two short lines each.]"),
                SoulGroupPromptAssembler.playerSceneDirective(List.of("Jake", "Bob", "Sara"), "Roti"));
        assertEquals(Optional.empty(), SoulGroupPromptAssembler.playerSceneDirective(List.of("Jake"), "Roti"));
        assertEquals(Optional.empty(), SoulGroupPromptAssembler.playerSceneDirective(List.of(), "Roti"));
    }

    @Test
    void oneBotPlayerSceneAndTwoBotBanterGetNoTurnTakingDirective() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulGroupTypes.SceneParticipant jakeP =
                new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake"));
        SoulGroupTypes.SceneParticipant saraP =
                new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"));
        SoulGroupTypes.GroupSceneTurn solo = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER,
                owner, "Bradley", List.of(jakeP), "hi", Instant.EPOCH, UUID.randomUUID());
        SoulGroupTypes.GroupSceneTurn banter = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER,
                owner, "Bradley", List.of(jakeP, saraP), "the sun is setting", Instant.EPOCH, UUID.randomUUID());
        for (SoulGroupTypes.GroupSceneTurn t : List.of(solo, banter)) {
            SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m", t,
                    List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                    List.of(), Duration.ofSeconds(60));
            assertTrue(request.messages().stream().noneMatch(m -> m.content().startsWith("[Each of ")),
                    t.kind() + " scene got the player directive");
        }
    }

    @Test
    void sideChannelContractSaysDialogueComesFirstOnlyWhenEnabled() {
        String sentence = "Always write the dialogue lines first; the ##FRENS line is never the whole reply.";
        String on = new SoulGroupPromptAssembler(id -> Optional.empty(), () -> false, () -> true)
                .assemble(UUID.randomUUID(), "m", turn("hi"),
                        List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                        List.of(), Duration.ofSeconds(60))
                .messages().get(0).content();
        assertTrue(on.contains(sentence), on);
        String off = assembler.assemble(UUID.randomUUID(), "m", turn("hi"),
                        List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                        List.of(), Duration.ofSeconds(60))
                .messages().get(0).content();
        assertFalse(off.contains("##FRENS"), off);
    }

    @Test
    void castAndStateBlocksNameEveryRosterMember() {
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("hi"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(60));
        String allSystem = request.messages().stream()
                .filter(m -> m.role() == SoulTypes.Role.SYSTEM)
                .map(SoulTypes.Message::content)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(allSystem.contains("CAST"));
        assertTrue(allSystem.contains("Jake"));
        assertTrue(allSystem.contains("Sara"));
        assertTrue(allSystem.contains("CURRENT STATE"));
        assertTrue(allSystem.contains("iron sword"));
    }

    @Test
    void partyHistoryReplaysVerbatimWithRolesAndSkipsFailures() {
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.HEARD, "Bradley: evening plans?"),
                record(1, SoulTypes.TurnKind.SPOKEN, "Jake: mining, obviously."),
                record(2, SoulTypes.TurnKind.FAILURE, ""),
                record(3, SoulTypes.TurnKind.SPOKEN, "Sara: fishing is safer."));
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("ok"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                history, Duration.ofSeconds(60));
        List<SoulTypes.Message> messages = request.messages();
        int n = messages.size();
        // ... history..., the two-bot PLAYER turn-taking directive, final USER message
        assertTrue(messages.get(n - 2).content().startsWith("[Each of "), messages.get(n - 2).content());
        assertEquals("Sara: fishing is safer.", messages.get(n - 3).content());
        assertEquals(SoulTypes.Role.ASSISTANT, messages.get(n - 3).role());
        assertEquals("Bradley: evening plans?", messages.get(n - 5).content());
        assertEquals(SoulTypes.Role.USER, messages.get(n - 5).role());
        assertTrue(messages.stream().noneMatch(m -> m.content().isEmpty() && m.role() == SoulTypes.Role.ASSISTANT));
    }

    @Test
    void historyTurnBudgetKeepsOnlyTheNewestTwelve() {
        List<SoulTypes.ConversationRecord> history = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            history.add(record(i, SoulTypes.TurnKind.SPOKEN, "Jake: line " + i));
        }
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("ok"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                history, Duration.ofSeconds(60));
        long historyMessages = request.messages().stream()
                .filter(m -> m.content().startsWith("Jake: line ")).count();
        assertEquals(SoulGroupPromptAssembler.MAX_HISTORY_TURNS, historyMessages);
        assertTrue(request.messages().stream().anyMatch(m -> m.content().equals("Jake: line 14")));
        assertTrue(request.messages().stream().noneMatch(m -> m.content().equals("Jake: line 2")));
    }

    @Test
    void historyCharBudgetTrimsOldestFirst() {
        String big = "x".repeat(3_900);
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.SPOKEN, "Jake: OLDEST " + big),
                record(1, SoulTypes.TurnKind.SPOKEN, "Jake: newer " + big.substring(0, 100)));
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("ok"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                history, Duration.ofSeconds(60));
        assertTrue(request.messages().stream().noneMatch(m -> m.content().startsWith("Jake: OLDEST")));
        assertTrue(request.messages().stream().anyMatch(m -> m.content().startsWith("Jake: newer")));
    }

    @Test
    void identityBlocksAreTruncatedPerBot() {
        List<String> identity = List.of("y".repeat(2_000));
        SoulTypes.SoulProfile huge = new SoulTypes.SoulProfile("frens:jake", "Jake",
                identity, List.of(), List.of(), List.of());
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("ok"), List.of(huge, huge), List.of(), Duration.ofSeconds(60));
        String cast = request.messages().stream()
                .filter(m -> m.content().startsWith("CAST"))
                .findFirst().orElseThrow().content();
        // Two members, each identity bounded — the whole cast block stays under 2 * (cap + names/labels).
        assertTrue(cast.length() < 2 * (SoulGroupPromptAssembler.MAX_IDENTITY_CHARS_PER_BOT + 200),
                "cast block length " + cast.length());
    }

    private static SoulGroupTypes.GroupSceneTurn banterTurn(String seed) {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")),
                        new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"))),
                seed, Instant.EPOCH, UUID.randomUUID());
    }

    @Test
    void banterFinalMessageIsANarratorDirectiveNotAPlayerLine() {
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                banterTurn("it is dusk, rain; Jake slew a mob"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(60));
        SoulTypes.Message last = request.messages().get(request.messages().size() - 1);
        assertEquals(SoulTypes.Role.USER, last.role());
        assertTrue(last.content().startsWith("[") && last.content().endsWith("]"), last.content());
        assertTrue(last.content().contains("it is dusk, rain; Jake slew a mob"), last.content());
        assertTrue(request.messages().stream().noneMatch(m -> m.content().startsWith("Bradley: ")));
    }

    @Test
    void banterHeardRecordsAreSkippedInHistoryReplayButSpokenReplay() {
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.HEARD, SoulGroupPromptAssembler.BANTER_HEARD_PREFIX + "old seed"),
                record(1, SoulTypes.TurnKind.SPOKEN, "Jake: banter line."),
                record(2, SoulTypes.TurnKind.HEARD, "Bradley: real question"));
        SoulTypes.ProviderRequest request = assembler.assemble(UUID.randomUUID(), "m",
                turn("ok"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                history, Duration.ofSeconds(60));
        assertTrue(request.messages().stream().noneMatch(m -> m.content().contains("old seed")));
        assertTrue(request.messages().stream().anyMatch(m -> m.content().equals("Jake: banter line.")));
        assertTrue(request.messages().stream().anyMatch(m -> m.content().equals("Bradley: real question")));
    }

    @Test
    void requestCarriesModelTimeoutTokensAndCorrelation() {
        UUID correlationId = UUID.randomUUID();
        SoulTypes.ProviderRequest request = assembler.assemble(correlationId, "llama3.2:3b",
                turn("ok"), List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")),
                List.of(), Duration.ofSeconds(45));
        assertEquals(correlationId, request.correlationId());
        assertEquals("llama3.2:3b", request.model());
        assertEquals(Duration.ofSeconds(45), request.timeout());
        assertEquals(SoulGroupPromptAssembler.MAX_OUTPUT_TOKENS, request.maxOutputTokens());
    }

    @Test
    void localSceneDirectiveMarksTheLineAsNotAddressedToTheBot() {
        SoulGroupTypes.GroupSceneTurn turn = localTurn("heading to the ravine");
        SoulTypes.ProviderRequest request = new SoulGroupPromptAssembler().assemble(
                UUID.randomUUID(), "model", turn, List.of(profile("frens:jake", "Jake")), List.of(),
                Duration.ofSeconds(30));

        SoulTypes.Message last = request.messages().get(request.messages().size() - 1);
        assertEquals(SoulTypes.Role.USER, last.role());
        assertTrue(last.content().contains("not to you"),
                "the model must know it is chiming in, not answering");
        assertTrue(last.content().contains("Bradley: heading to the ravine"),
                "the real utterance is speaker-tagged, unlike a banter seed");
    }

    // === Engagement spec §4: three banter directive variants ===

    private static SoulGroupTypes.GroupSceneTurn banterTurn(int rosterSize, boolean addressPlayer) {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        List<SoulGroupTypes.SceneParticipant> roster = new ArrayList<>();
        roster.add(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")));
        if (rosterSize > 1) {
            UUID sara = UUID.randomUUID();
            roster.add(new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara")));
        }
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, owner, "Bradley",
                roster, "seed-text", Instant.EPOCH, UUID.randomUUID(), addressPlayer);
    }

    private SoulTypes.ProviderRequest assembleBanter(SoulGroupTypes.GroupSceneTurn turn) {
        List<SoulTypes.SoulProfile> profiles = new ArrayList<>();
        for (SoulGroupTypes.SceneParticipant participant : turn.roster()) {
            profiles.add(profile("frens:jake", participant.displayName()));
        }
        return assembler.assemble(UUID.randomUUID(), "m", turn, profiles, List.of(),
                Duration.ofSeconds(30));
    }

    private static String lastMessage(SoulTypes.ProviderRequest request) {
        return request.messages().get(request.messages().size() - 1).content();
    }

    @Test
    void groupBanterWithoutFlagKeepsTheShippedDirective() {
        String last = lastMessage(assembleBanter(banterTurn(2, false)));
        assertTrue(last.contains("chat briefly among themselves"));
        assertFalse(last.contains("to Bradley"), "unflagged banter never addresses the player");
    }

    @Test
    void groupBanterWithFlagAppendsThePlayerAddressedOption() {
        String last = lastMessage(assembleBanter(banterTurn(2, true)));
        assertTrue(last.contains("chat briefly among themselves"), "appends, not replaces");
        assertTrue(last.contains("may end by saying one short thing to Bradley"));
    }

    @Test
    void soloBanterDirectiveSpeaksToThePlayerByName() {
        String last = lastMessage(assembleBanter(banterTurn(1, true)));
        assertFalse(last.contains("among themselves"), "there is no 'themselves' for one bot");
        assertTrue(last.contains("Jake may say one short thing to Bradley"));
        assertTrue(last.contains("seed-text"), "the seed still steers the topic");
    }
    private SoulGroupTypes.GroupSceneTurn workTurn(int rosterSize, boolean addressPlayer) {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        List<SoulGroupTypes.SceneParticipant> roster = new ArrayList<>();
        roster.add(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")));
        if (rosterSize > 1) {
            UUID sara = UUID.randomUUID();
            roster.add(new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara")));
        }
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.WORK, owner, "Bradley",
                roster, "seed-text", Instant.EPOCH, UUID.randomUUID(), addressPlayer);
    }

    @Test
    void humanizeTaskStripsThePrefixAndMapsKnownSkills() {
        assertEquals("woodcutting", SoulGroupPromptAssembler.humanizeTask("skill:woodcut"));
        assertEquals("mining", SoulGroupPromptAssembler.humanizeTask("skill:mining"));
        assertEquals("collect dirt", SoulGroupPromptAssembler.humanizeTask("skill:collect_dirt"));
        assertEquals("", SoulGroupPromptAssembler.humanizeTask(""));
        assertEquals("", SoulGroupPromptAssembler.humanizeTask(null));
    }

    @Test
    void groupWorkDirectiveNamesWhatEachBotIsDoing() {
        String last = lastMessage(assembleBanter(workTurn(2, false)));
        assertTrue(last.contains("Jake is woodcutting"), last);
        assertTrue(last.contains("Sara is woodcutting"), last);
        assertTrue(last.contains("without stopping"));
        assertTrue(last.contains("seed-text"));
        assertFalse(last.contains("to Bradley"), "unflagged work scenes never address the player");
    }

    @Test
    void groupWorkDirectiveWithFlagAppendsThePlayerAddressedOption() {
        String last = lastMessage(assembleBanter(workTurn(2, true)));
        assertTrue(last.contains("may end by saying one short thing to Bradley"));
    }

    @Test
    void soloWorkDirectiveSpeaksToThePlayerAndForbidsAnAnswer() {
        String last = lastMessage(assembleBanter(workTurn(1, true)));
        assertTrue(last.contains("Jake is woodcutting and may say one short thing to Bradley"), last);
        assertTrue(last.contains("Bradley does not answer in this scene"));
        assertFalse(last.contains("among themselves"));
    }
    @Test
    void contractForbidsAnsweringForThePlayerAndTrustsStateOverInstinct() {
        String contract = assembleBanter(banterTurn(2, false)).messages().get(0).content();
        assertTrue(contract.contains("never speak on their behalf"), contract);
        assertTrue(contract.contains("must be the LAST line"), contract);
        assertTrue(contract.contains("do not fret about food, shelter"), contract);
    }

    @Test
    void stateBlockSaysWhenTheGroupIsHomeFedAndProvisioned() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        SoulTypes.BotSnapshot bot = new SoulTypes.BotSnapshot(jake, "Jake", "overworld", "plains",
                0, 64, 0, true, "dusk", "clear", 17f, 20f, 18, 5, "iron sword", 10, 36,
                List.of("food for 12 meals", "40x oak logs"), "cheerful", "IDLE", "", "", "home", "Bradley",
                true, 0, true, Optional.empty());
        SoulTypes.SituationSnapshot base = SoulTypes.SituationSnapshot.empty();
        SoulTypes.SituationSnapshot situation = new SoulTypes.SituationSnapshot(base.dangerDistance(), base.hostiles(),
                base.nearbyAnimals(), "oak planks", base.nearbyBlocks(), List.of("campfire (cook food)", "3x chest (storage)"),
                base.facilitySightings(), base.armorStands(), base.blockLight(), base.skyLight(), base.enclosed(),
                base.hasHeadroom(), base.hasEscapeRoute(), base.behaviorMode(), base.following(), base.inCombat(),
                base.postCombatLinger(), base.recentKillCount(), true, base.surfaceRecoveryActive(),
                base.breakingFree(), base.nightTravelActive(), base.companionDays(), base.deathCount(), base.mount(),
                1, base.lastSleepLabel(), Optional.of("Riverside"), base.hunt(), base.lastHobby());
        SoulTypes.GroundingSnapshot grounding = new SoulTypes.GroundingSnapshot(SoulTypes.Reachability.LOCAL, bot,
                Optional.empty(), situation, Instant.EPOCH, List.of());
        SoulGroupTypes.GroupSceneTurn turn = new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, owner,
                "Bradley", List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding)),
                "seed-text", Instant.EPOCH, UUID.randomUUID(), false);
        String all = String.join("\n", assembleBanter(turn).messages().stream().map(SoulTypes.Message::content).toList());
        assertTrue(all.contains("hunger 18/20 (well fed)"), all);
        assertTrue(all.contains("food for 12 meals"), all);
        assertTrue(all.contains("AT HOME BASE (Riverside)"), all);
        assertTrue(all.contains("Close by: campfire (cook food), 3x chest (storage)"), all);
        assertEquals(" (hungry)", SoulGroupPromptAssembler.hungerWord(5));
        assertEquals(" (peckish)", SoulGroupPromptAssembler.hungerWord(10));
    }

    // === Conversation ontology Phase 2: the mind reaches the prompt ===

    private static SoulGroupTypes.GroupSceneTurn twoBotBanterTurn(UUID jake) {
        UUID owner = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")),
                        new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"))),
                "seed-text", Instant.EPOCH, UUID.randomUUID(), false);
    }

    private static List<SoulTypes.SoulProfile> twoProfiles() {
        return List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Sara"));
    }

    @Test
    void stanceClauseAndOpenThreadsReachThePrompt() {
        UUID jake = UUID.randomUUID();
        SoulTypes.SoulMind mind = new SoulTypes.SoulMind(1, new SoulTypes.Stance(1, 2, 3),
                List.of(new SoulTypes.OpenThread(jake, "Did you find the iron?", 0L, false)),
                List.of(), Set.of(), 0L, 1, -1);
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(jake) ? Optional.of(mind) : Optional.empty());
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m", twoBotBanterTurn(jake),
                twoProfiles(), List.of(), Duration.ofSeconds(5));
        String state = req.messages().get(2).content();
        assertTrue(state.contains("Jake:") && state.contains("wary of Bradley, fed up with being ignored"), state);
        String saraLine = state.lines().filter(l -> l.startsWith("Sara:")).findFirst().orElse("");
        assertFalse(saraLine.contains("wary"), "only Jake has a mind: " + saraLine);
        String threads = req.messages().get(3).content();
        assertTrue(threads.startsWith("OPEN THREADS"), threads);
        assertTrue(threads.contains("Jake still wants to know: \"Did you find the iron?\""), threads);
        assertEquals(SoulTypes.Role.SYSTEM, req.messages().get(3).role());
    }

    @Test
    void expiredThreadsAndBaselineStanceLeaveThePromptUntouched() {
        UUID jake = UUID.randomUUID();
        SoulTypes.SoulMind mind = new SoulTypes.SoulMind(1, SoulTypes.Stance.BASELINE,
                List.of(new SoulTypes.OpenThread(jake, "Did you find the iron?", 0L, true)),
                List.of(), Set.of(), 0L, 1, -1);
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(id -> Optional.of(mind));
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m", twoBotBanterTurn(jake),
                twoProfiles(), List.of(), Duration.ofSeconds(5));
        assertFalse(req.messages().stream().anyMatch(m -> m.content().startsWith("OPEN THREADS")));
        assertFalse(req.messages().get(2).content().contains("wary"), req.messages().get(2).content());
    }

    @Test
    void openThreadsBlockIsBounded() {
        UUID jake = UUID.randomUUID();
        String longQuestion = "Did you find the iron " + "and the coal ".repeat(40) + "yet?";
        SoulTypes.SoulMind mind = new SoulTypes.SoulMind(1, SoulTypes.Stance.BASELINE,
                List.of(new SoulTypes.OpenThread(jake, longQuestion, 0L, false),
                        new SoulTypes.OpenThread(jake, longQuestion, 1L, false)),
                List.of(), Set.of(), 0L, 1, -1);
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(id -> Optional.of(mind));
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m", twoBotBanterTurn(jake),
                twoProfiles(), List.of(), Duration.ofSeconds(5));
        String threads = req.messages().get(3).content();
        assertTrue(threads.startsWith("OPEN THREADS"), threads);
        assertTrue(threads.length() <= SoulGroupPromptAssembler.MAX_THREADS_BLOCK_CHARS, "" + threads.length());
    }

    @Test
    void noMindMeansNoThreadsBlock() {
        SoulTypes.ProviderRequest req = new SoulGroupPromptAssembler().assemble(UUID.randomUUID(), "m",
                twoBotBanterTurn(UUID.randomUUID()), twoProfiles(), List.of(), Duration.ofSeconds(5));
        assertFalse(req.messages().stream().anyMatch(m -> m.content().startsWith("OPEN THREADS")));
    }

    // === ABOUT <owner> block (memory digest: what the owner has said, as each bot remembers) ===

    private static SoulGroupTypes.GroupSceneTurn playerTurnWithOwner(UUID owner, UUID jake, UUID sara) {
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.PLAYER, owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")),
                        new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"))),
                "hi", Instant.EPOCH, UUID.randomUUID(), false);
    }

    /** Party-sourced (PUBLIC) memories: admitted to any group scene. */
    private static SoulTypes.SoulMind mindRemembering(UUID owner, String... facts) {
        return mindRemembering(owner, SoulTypes.MemoryVisibility.PUBLIC, facts);
    }

    private static SoulTypes.SoulMind mindRemembering(UUID owner, SoulTypes.MemoryVisibility visibility,
                                                      String... facts) {
        List<SoulTypes.PlayerMemory> memories = new ArrayList<>();
        for (String fact : facts) {
            memories.add(new SoulTypes.PlayerMemory(owner, 3, fact, 8, -1, List.of(), visibility));
        }
        return new SoulTypes.SoulMind(1, SoulTypes.Stance.BASELINE, List.of(), List.of(), Set.of(),
                0L, 1, -1, memories, List.of(), java.util.Map.of());
    }

    private static SoulGroupTypes.GroupSceneTurn sceneWithOnline(SoulGroupTypes.SceneKind kind, UUID owner,
                                                                  UUID jake, UUID sara, Set<UUID> online) {
        return new SoulGroupTypes.GroupSceneTurn(kind, owner, "Bradley",
                List.of(new SoulGroupTypes.SceneParticipant(jake, "frens:jake", "Jake", grounding(jake, "Jake")),
                        new SoulGroupTypes.SceneParticipant(sara, "frens:jake", "Sara", grounding(sara, "Sara"))),
                "hi", Instant.EPOCH, UUID.randomUUID(), false, online);
    }

    private static String aboutOf(SoulTypes.ProviderRequest req) {
        return req.messages().stream().map(SoulTypes.Message::content)
                .filter(c -> c.startsWith("ABOUT ")).findFirst().orElse("");
    }

    // === 1.1.224 P2: DM-private memories never reach an audible group prompt ===

    @Test
    void privateMemoryIsWithheldFromGroupSceneWhenAnotherHumanIsOnline() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind mind = SoulMindOps.withPlayerMemories(SoulTypes.SoulMind.empty(), List.of(
                new SoulTypes.PlayerMemory(owner, 3, "Bradley is scared of the dark", 9, -1, List.of(),
                        SoulTypes.MemoryVisibility.PRIVATE),
                new SoulTypes.PlayerMemory(owner, 3, "Bradley wants a farm", 5, -1, List.of(),
                        SoulTypes.MemoryVisibility.PUBLIC)));
        SoulGroupPromptAssembler assembler = new SoulGroupPromptAssembler(id -> Optional.of(mind));
        for (SoulGroupTypes.SceneKind kind : SoulGroupTypes.SceneKind.values()) {
            String about = aboutOf(assembler.assemble(UUID.randomUUID(), "m",
                    sceneWithOnline(kind, owner, jake, sara, Set.of(owner, UUID.randomUUID())),
                    twoProfiles(), List.of(), Duration.ofSeconds(5)));
            assertTrue(about.contains("- Bradley wants a farm"), kind + ": " + about);
            assertFalse(about.contains("scared of the dark"), kind + " leaked a DM memory: " + about);
        }
    }

    @Test
    void privateMemoryReachesGroupSceneWhenOwnerIsAloneOnServer() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind mind = mindRemembering(owner, SoulTypes.MemoryVisibility.PRIVATE,
                "Bradley is scared of the dark");
        String about = aboutOf(new SoulGroupPromptAssembler(id -> Optional.of(mind)).assemble(UUID.randomUUID(), "m",
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner)),
                twoProfiles(), List.of(), Duration.ofSeconds(5)));
        assertTrue(about.contains("- Bradley is scared of the dark"), about);
    }

    @Test
    void privateMemoryIsWithheldWhenTheOnlineSetIsUnknown() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind mind = mindRemembering(owner, SoulTypes.MemoryVisibility.PRIVATE,
                "Bradley is scared of the dark");
        // The pre-1.1.224 constructor carries no online set: fail closed.
        SoulTypes.ProviderRequest req = new SoulGroupPromptAssembler(id -> Optional.of(mind)).assemble(
                UUID.randomUUID(), "m", playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(),
                Duration.ofSeconds(5));
        assertFalse(req.messages().stream().anyMatch(m -> m.content().startsWith("ABOUT ")));
    }

    // === 1.1.224 fix wave: privately seeded scenes are flagged for per-line playback gating ===

    private static UUID assemblyOwner(SoulGroupPromptAssembler assembler, SoulGroupTypes.GroupSceneTurn turn) {
        return assembler.assembleWithPrivacy(UUID.randomUUID(), "m", turn, twoProfiles(),
                List.of(), Duration.ofSeconds(5)).assemblyOwner();
    }

    @Test
    void sceneIsPrivatelySeededOnlyWhenAPrivateMemoryIsAdmitted() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind privateMind = mindRemembering(owner, SoulTypes.MemoryVisibility.PRIVATE,
                "Bradley is scared of the dark");
        SoulGroupPromptAssembler assembler = new SoulGroupPromptAssembler(id -> Optional.of(privateMind));
        // Alone on the server: admitted, so the scene is privately seeded.
        assertEquals(owner, assemblyOwner(assembler,
                sceneWithOnline(SoulGroupTypes.SceneKind.BANTER, owner, jake, sara, Set.of(owner))));
        // Another human online: withheld, so nothing private to guard.
        assertEquals(null, assemblyOwner(assembler,
                sceneWithOnline(SoulGroupTypes.SceneKind.BANTER, owner, jake, sara, Set.of(owner, UUID.randomUUID()))));
        // Unknown online set: withheld.
        assertEquals(null, assemblyOwner(assembler, playerTurnWithOwner(owner, jake, sara)));
    }

    @Test
    void publicMemoriesNeverMarkASceneAsPrivatelySeeded() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind publicMind = mindRemembering(owner, "Bradley wants a farm");
        SoulGroupPromptAssembler assembler = new SoulGroupPromptAssembler(id -> Optional.of(publicMind));
        assertEquals(null, assemblyOwner(assembler,
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner))));
        assertEquals(null, assemblyOwner(new SoulGroupPromptAssembler(),
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner))));
    }

    // === 1.1.224 follow-up: privately seeded lines in the party transcript ===

    private static SoulTypes.ConversationRecord spokenPrivateTo(long seq, String content, UUID privateTo) {
        return new SoulTypes.ConversationRecord(UUID.randomUUID(), 0L, seq, SoulTypes.TurnKind.SPOKEN, content,
                Instant.EPOCH, "", "", null, null, List.of(), privateTo);
    }

    private static List<String> contents(SoulTypes.ProviderRequest request) {
        return request.messages().stream().map(SoulTypes.Message::content).toList();
    }

    @Test
    void privatelySeededHistoryLineIsSkippedWhenAnotherHumanIsOnline() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.HEARD, "Bradley: evening plans?"),
                spokenPrivateTo(1, "Jake: still scared of the dark, Bradley?", owner),
                record(2, SoulTypes.TurnKind.SPOKEN, "Sara: fishing is safer."));
        for (SoulGroupTypes.SceneKind kind : SoulGroupTypes.SceneKind.values()) {
            SoulGroupTypes.GroupSceneTurn turn =
                    sceneWithOnline(kind, owner, jake, sara, Set.of(owner, UUID.randomUUID()));
            List<String> replayed = contents(assembler.assemble(UUID.randomUUID(), "m", turn, twoProfiles(),
                    history, Duration.ofSeconds(5)));
            assertFalse(replayed.contains("Jake: still scared of the dark, Bradley?"), kind + " replayed a private line");
            assertTrue(replayed.contains("Sara: fishing is safer."), kind.toString());
            assertTrue(replayed.contains("Bradley: evening plans?"), kind.toString());
            assertEquals(null, assembler.assembleWithPrivacy(UUID.randomUUID(), "m", turn,
                    twoProfiles(), history, Duration.ofSeconds(5)).historyOwner(), kind.toString());
        }
    }

    @Test
    void privatelySeededHistoryLineReplaysWhenOwnerIsAloneAndSeedsTheNewScene() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                spokenPrivateTo(1, "Jake: still scared of the dark, Bradley?", owner));
        SoulGroupTypes.GroupSceneTurn turn =
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner));
        assertTrue(contents(assembler.assemble(UUID.randomUUID(), "m", turn, twoProfiles(), history,
                Duration.ofSeconds(5))).contains("Jake: still scared of the dark, Bradley?"));
        // Continuing a privately seeded scene keeps the new one privately seeded (per-line gate + mark).
        SoulGroupPromptAssembler.Assembled assembled = assembler.assembleWithPrivacy(UUID.randomUUID(), "m",
                turn, twoProfiles(), history, Duration.ofSeconds(5));
        assertEquals(owner, assembled.historyOwner());
        assertEquals(null, assembled.assemblyOwner(), "no private memory in the minds — history alone seeds it");
    }

    @Test
    void privatelySeededHistoryLineIsSkippedWhenTheOnlineSetIsUnknown() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                spokenPrivateTo(1, "Jake: still scared of the dark, Bradley?", owner),
                record(2, SoulTypes.TurnKind.SPOKEN, "Sara: fishing is safer."));
        SoulGroupTypes.GroupSceneTurn turn = playerTurnWithOwner(owner, jake, sara);
        List<String> replayed = contents(assembler.assemble(UUID.randomUUID(), "m", turn, twoProfiles(),
                history, Duration.ofSeconds(5)));
        assertFalse(replayed.contains("Jake: still scared of the dark, Bradley?"));
        assertTrue(replayed.contains("Sara: fishing is safer."));
        assertEquals(null, assembler.assembleWithPrivacy(UUID.randomUUID(), "m", turn,
                twoProfiles(), history, Duration.ofSeconds(5)).historyOwner());
    }

    @Test
    void privateMemoryStillSeedsTheSceneForItsOwner() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind privateMind = mindRemembering(owner, SoulTypes.MemoryVisibility.PRIVATE,
                "Bradley is scared of the dark");
        SoulGroupPromptAssembler minds = new SoulGroupPromptAssembler(id -> Optional.of(privateMind));
        assertEquals(owner, assemblyOwner(minds,
                sceneWithOnline(SoulGroupTypes.SceneKind.BANTER, owner, jake, sara, Set.of(owner))));
    }

    @Test
    void aboutProvenanceSurvivesMemoryRemovalAfterAssembly() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        java.util.concurrent.atomic.AtomicReference<SoulTypes.SoulMind> current =
                new java.util.concurrent.atomic.AtomicReference<>(mindRemembering(owner,
                        SoulTypes.MemoryVisibility.PRIVATE, "Bradley is scared of the dark"));
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(id -> Optional.of(current.get()));
        SoulGroupPromptAssembler.Assembled assembled = withMind.assembleWithPrivacy(UUID.randomUUID(), "m",
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner)),
                twoProfiles(), List.of(), Duration.ofSeconds(5));
        current.set(SoulTypes.SoulMind.empty());

        assertTrue(aboutOf(assembled.request()).contains("scared of the dark"));
        assertEquals(owner, assembled.assemblyOwner());
    }

    private static SoulTypes.SoulMind mindBelieving(SoulTypes.RelationFact... facts) {
        return SoulMindOps.withRelations(SoulTypes.SoulMind.empty(), List.of(facts));
    }

    private static SoulTypes.RelationFact belief(String subject, SoulTypes.Relation relation, String object) {
        return new SoulTypes.RelationFact(subject, relation, object, 0.4d,
                SoulTypes.RelationSource.SEEN, 3, 6);
    }

    @Test
    void beliefsBlockFollowsAboutAndNamesEachBelievingBot() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind jakeMind = mindBelieving(belief("Jake", SoulTypes.Relation.GOOD_AT, "mining"));
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(jake) ? Optional.of(jakeMind) : Optional.empty(), () -> true);
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(), Duration.ofSeconds(5));
        int idx = -1;
        for (int i = 0; i < req.messages().size(); i++) {
            if (req.messages().get(i).content().startsWith("BELIEFS ")) {
                idx = i;
            }
        }
        assertTrue(idx > 0, "no BELIEFS block");
        String beliefs = req.messages().get(idx).content();
        assertTrue(beliefs.startsWith("BELIEFS (claims the bots hold, not world truth)\n"), beliefs);
        assertTrue(beliefs.contains("Jake believes:"), beliefs);
        assertTrue(beliefs.contains("- Jake is good at mining"), beliefs);
        assertFalse(beliefs.contains("Sara believes:"), beliefs);
        assertEquals(SoulTypes.Role.SYSTEM, req.messages().get(idx).role());
        assertTrue(req.messages().get(idx - 1).content().startsWith("CURRENT STATE"),
                req.messages().get(idx - 1).content());
    }

    @Test
    void beliefsBlockIsAbsentWithoutRelationsOrWithTheToggleOff() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind jakeMind = mindBelieving(belief("Jake", SoulTypes.Relation.GOOD_AT, "mining"));
        SoulTypes.ProviderRequest toggledOff = new SoulGroupPromptAssembler(id -> Optional.of(jakeMind))
                .assemble(UUID.randomUUID(), "m", playerTurnWithOwner(owner, jake, sara), twoProfiles(),
                        List.of(), Duration.ofSeconds(5));
        assertFalse(toggledOff.messages().stream().anyMatch(m -> m.content().startsWith("BELIEFS ")));

        SoulTypes.ProviderRequest noRelations = new SoulGroupPromptAssembler(
                id -> Optional.of(SoulTypes.SoulMind.empty()), () -> true)
                .assemble(UUID.randomUUID(), "m", playerTurnWithOwner(owner, jake, sara), twoProfiles(),
                        List.of(), Duration.ofSeconds(5));
        assertFalse(noRelations.messages().stream().anyMatch(m -> m.content().startsWith("BELIEFS ")));
    }

    @Test
    void beliefsBlockIsBoundedAcrossTheWholeRoster() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.RelationFact[] many = new SoulTypes.RelationFact[6];
        for (int i = 0; i < many.length; i++) {
            many[i] = belief("Jake", SoulTypes.Relation.WANTS, ("word" + i + " ").repeat(12).trim());
        }
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> Optional.of(mindBelieving(many)), () -> true);
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(), Duration.ofSeconds(5));
        String beliefs = req.messages().stream().map(SoulTypes.Message::content)
                .filter(c -> c.startsWith("BELIEFS ")).findFirst().orElse("");
        long lines = beliefs.lines().filter(l -> l.startsWith("- ")).count();
        assertTrue(lines <= SoulRelationOps.MAX_BELIEF_LINES, "lines=" + lines);
        assertTrue(lines >= 1, beliefs);
        // The budget is the WHOLE block: header and "<name> believes:" sub-headers included.
        assertTrue(beliefs.length() <= SoulRelationOps.MAX_BELIEFS_CHARS,
                "block was " + beliefs.length() + " chars:\n" + beliefs);
        assertFalse(beliefs.contains("Sara believes:"), "roster budget already spent");
    }

    @Test
    void aboutOwnerBlockNamesEachBotThatRemembersSomething() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind jakeMind = mindRemembering(owner, "Bradley hates the Nether");
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(jake) ? Optional.of(jakeMind) : Optional.empty());
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(),
                Duration.ofSeconds(5));
        String about = req.messages().stream()
                .map(SoulTypes.Message::content)
                .filter(c -> c.startsWith("ABOUT Bradley"))
                .findFirst().orElse("");
        assertTrue(about.startsWith("ABOUT Bradley (things Bradley said, as remembered)\n"), about);
        assertTrue(about.contains("Jake remembers:"), about);
        assertTrue(about.contains("- Bradley hates the Nether"), about);
        assertFalse(about.contains("Sara remembers:"), about);
        int idx = 0;
        for (int i = 0; i < req.messages().size(); i++) {
            if (req.messages().get(i).content().startsWith("ABOUT Bradley")) {
                idx = i;
            }
        }
        assertEquals(SoulTypes.Role.SYSTEM, req.messages().get(idx).role());
        // Right after CURRENT STATE (no OPEN THREADS in this fixture).
        assertTrue(req.messages().get(idx - 1).content().startsWith("CURRENT STATE"),
                req.messages().get(idx - 1).content());
    }

    @Test
    void noPlayerMemoriesMeansNoAboutBlock() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.ProviderRequest none = new SoulGroupPromptAssembler().assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(), Duration.ofSeconds(5));
        assertFalse(none.messages().stream().anyMatch(m -> m.content().startsWith("ABOUT ")));

        SoulGroupPromptAssembler emptyMinds = new SoulGroupPromptAssembler(
                id -> Optional.of(mindRemembering(owner)));
        SoulTypes.ProviderRequest req = emptyMinds.assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(), Duration.ofSeconds(5));
        assertFalse(req.messages().stream().anyMatch(m -> m.content().startsWith("ABOUT ")));
    }

    @Test
    void aboutBlockIgnoresMemoriesAboutOtherPlayers() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulTypes.SoulMind other = mindRemembering(UUID.randomUUID(), "Someone else likes fishing");
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(id -> Optional.of(other));
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                playerTurnWithOwner(owner, jake, sara), twoProfiles(), List.of(), Duration.ofSeconds(5));
        assertFalse(req.messages().stream().anyMatch(m -> m.content().startsWith("ABOUT ")));
    }

    // === Conversation ontology Phase 3a: peer stance reaches the prompt ===

    private static SoulGroupTypes.GroupSceneTurn rosterTurn(List<UUID> ids, List<String> names) {
        List<SoulGroupTypes.SceneParticipant> roster = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            roster.add(new SoulGroupTypes.SceneParticipant(ids.get(i), "frens:jake", names.get(i),
                    grounding(ids.get(i), names.get(i))));
        }
        return new SoulGroupTypes.GroupSceneTurn(SoulGroupTypes.SceneKind.BANTER, UUID.randomUUID(), "Bradley",
                roster, "seed-text", Instant.EPOCH, UUID.randomUUID(), false);
    }

    private static SoulTypes.SoulMind mindWithPeer(UUID peer, SoulTypes.Stance stance) {
        return SoulMindOps.withPeerStances(SoulTypes.SoulMind.empty(),
                java.util.Map.of(peer, new SoulTypes.PeerStance(stance, -1)));
    }

    private static String lineFor(SoulTypes.ProviderRequest req, String name) {
        return req.messages().get(2).content().lines()
                .filter(l -> l.startsWith(name + ":")).findFirst().orElse("");
    }

    @Test
    void peerStanceClauseReachesTheStateBlockForPresentPeersOnly() {
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        UUID absent = UUID.randomUUID();
        SoulTypes.SoulMind mind = SoulMindOps.withPeerStances(SoulTypes.SoulMind.empty(), java.util.Map.of(
                sara, new SoulTypes.PeerStance(new SoulTypes.Stance(5, 0, 3), -1),
                absent, new SoulTypes.PeerStance(new SoulTypes.Stance(0, 6, 6), -1)));
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(jake) ? Optional.of(mind) : Optional.empty());
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                rosterTurn(List.of(jake, sara), List.of("Jake", "Sara")), twoProfiles(), List.of(),
                Duration.ofSeconds(5));
        String jakeLine = lineFor(req, "Jake");
        assertTrue(jakeLine.contains("thick as thieves with Sara"), jakeLine);
        assertFalse(jakeLine.contains("wary of"), "the absent peer never reaches the prompt: " + jakeLine);
        assertFalse(lineFor(req, "Sara").contains("thick as thieves"), "Sara has no mind");
    }

    @Test
    void baselinePeerStanceAddsNothing() {
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(jake) ? Optional.of(mindWithPeer(sara, SoulTypes.Stance.BASELINE))
                        : Optional.empty());
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                rosterTurn(List.of(jake, sara), List.of("Jake", "Sara")), twoProfiles(), List.of(),
                Duration.ofSeconds(5));
        String jakeLine = lineFor(req, "Jake");
        assertFalse(jakeLine.contains("Sara"), jakeLine);
    }

    @Test
    void stateLineStaysBoundedWithFivePeerStances() {
        List<UUID> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<SoulTypes.SoulProfile> profiles = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ids.add(UUID.randomUUID());
            names.add("Companion" + i);
            profiles.add(profile("frens:jake", "Companion" + i));
        }
        java.util.Map<UUID, SoulTypes.PeerStance> peers = new java.util.LinkedHashMap<>();
        for (int i = 1; i < 6; i++) {
            peers.put(ids.get(i), new SoulTypes.PeerStance(new SoulTypes.Stance(0, 6, 6), -1));
        }
        SoulTypes.SoulMind mind = SoulMindOps.withPeerStances(SoulTypes.SoulMind.empty(), peers);
        SoulGroupPromptAssembler withMind = new SoulGroupPromptAssembler(
                id -> id.equals(ids.get(0)) ? Optional.of(mind) : Optional.empty());
        SoulTypes.ProviderRequest req = withMind.assemble(UUID.randomUUID(), "m",
                rosterTurn(ids, names), profiles, List.of(), Duration.ofSeconds(5));
        String line = lineFor(req, "Companion0");
        assertFalse(line.isEmpty());
        assertTrue(line.length() <= SoulGroupPromptAssembler.MAX_STATE_CHARS_PER_BOT, "" + line.length());
    }

    // === 1.1.296: the owner's HEARD line in a privately seeded scene is private too ===

    private static SoulTypes.ConversationRecord sceneLine(UUID scene, long seq, SoulTypes.TurnKind kind,
                                                          String content, UUID privateTo) {
        return new SoulTypes.ConversationRecord(scene, 0L, seq, kind, content, Instant.EPOCH, "", "", null, null,
                List.of(), privateTo);
    }

    @Test
    void heardOfAPrivatelySeededSceneIsSkippedWhenAnotherHumanIsOnline() {
        UUID owner = UUID.randomUUID();
        UUID jake = UUID.randomUUID();
        UUID sara = UUID.randomUUID();
        UUID privateScene = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.HEARD, "Bradley: evening plans?"),
                sceneLine(privateScene, 1, SoulTypes.TurnKind.HEARD, "Bradley: yes, still scared of the dark", null),
                sceneLine(privateScene, 2, SoulTypes.TurnKind.SPOKEN, "Jake: we will keep a torch lit.", owner));
        SoulGroupTypes.GroupSceneTurn shared =
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner, UUID.randomUUID()));
        List<String> replayed = contents(assembler.assemble(UUID.randomUUID(), "m", shared, twoProfiles(),
                history, Duration.ofSeconds(5)));
        assertFalse(replayed.contains("Bradley: yes, still scared of the dark"), "owner's reply leaked");
        assertFalse(replayed.contains("Jake: we will keep a torch lit."));
        assertTrue(replayed.contains("Bradley: evening plans?"), "unrelated HEARD still replays");
        assertEquals(null, assembler.assembleWithPrivacy(UUID.randomUUID(), "m", shared, twoProfiles(),
                history, Duration.ofSeconds(5)).historyOwner());

        // Owner alone: both replay and the new scene is seeded by the history.
        SoulGroupTypes.GroupSceneTurn alone =
                sceneWithOnline(SoulGroupTypes.SceneKind.PLAYER, owner, jake, sara, Set.of(owner));
        SoulGroupPromptAssembler.Assembled assembled = assembler.assembleWithPrivacy(UUID.randomUUID(), "m",
                alone, twoProfiles(), history, Duration.ofSeconds(5));
        assertTrue(contents(assembled.request()).contains("Bradley: yes, still scared of the dark"));
        assertEquals(owner, assembled.historyOwner());
    }

    // === 1.1.309 (#113, #67): party scenes cast only the bots that are here ===

    private static SoulTypes.ConversationRecord inScene(UUID scene, long seq, SoulTypes.TurnKind kind, String content) {
        return new SoulTypes.ConversationRecord(scene, 0L, seq, kind, content, Instant.EPOCH, "", "", null, null);
    }

    @Test
    void historyLinesFromBotsOutsideTheRosterAreNotReplayed() {
        List<SoulTypes.ConversationRecord> history = List.of(
                record(0, SoulTypes.TurnKind.HEARD, "Bradley: hey guys, we have wood"),
                record(1, SoulTypes.TurnKind.SPOKEN, "Baddy: Good timing, we could use one."),
                record(2, SoulTypes.TurnKind.SPOKEN, "**Sara**: fishing is safer."),
                record(3, SoulTypes.TurnKind.SPOKEN, "an untagged line"));
        List<String> replayed = contents(assembler.assemble(UUID.randomUUID(), "m", turn("ok"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")), history,
                Duration.ofSeconds(5)));
        assertFalse(replayed.stream().anyMatch(c -> c.contains("Baddy")), replayed.toString());
        assertTrue(replayed.contains("**Sara**: fishing is safer."));
        assertTrue(replayed.contains("an untagged line"));
        assertTrue(replayed.contains("Bradley: hey guys, we have wood"), "the owner's line still replays");
    }

    @Test
    void absentSpeakerCheckIgnoresHeardAndUntaggedLines() {
        List<String> roster = List.of("Jake", "Okie");
        assertTrue(SoulGroupPromptAssembler.isAbsentSpeakerLine(
                record(0, SoulTypes.TurnKind.SPOKEN, "Baddy: hi"), roster));
        assertFalse(SoulGroupPromptAssembler.isAbsentSpeakerLine(
                record(0, SoulTypes.TurnKind.SPOKEN, "okie: hi"), roster));
        assertFalse(SoulGroupPromptAssembler.isAbsentSpeakerLine(
                record(0, SoulTypes.TurnKind.HEARD, "Bradley: hi"), roster));
        assertFalse(SoulGroupPromptAssembler.isAbsentSpeakerLine(
                record(0, SoulTypes.TurnKind.SPOKEN, "no tag here"), roster));
    }

    // 1.1.309 review (#113): a colon in a line from a scene with only present bots is not a tag.
    @Test
    void colonInALineFromAnAllPresentSceneIsNotASpeakerTag() {
        List<String> roster = List.of("Jake", "Okie");
        SoulTypes.ConversationRecord look = record(1, SoulTypes.TurnKind.SPOKEN, "Look: a cave");
        assertFalse(SoulGroupPromptAssembler.isAbsentSpeakerLine(look, roster, true));
        assertTrue(SoulGroupPromptAssembler.isAbsentSpeakerLine(
                record(1, SoulTypes.TurnKind.SPOKEN, "Baddy: hi"), roster, false));

        UUID jake = UUID.randomUUID();
        UUID baddy = UUID.randomUUID();
        UUID presentScene = UUID.randomUUID();
        UUID absentScene = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                new SoulTypes.ConversationRecord(presentScene, 0L, 0L, SoulTypes.TurnKind.HEARD,
                        "Bradley: what's that", Instant.EPOCH, "", "", null, null, List.of(jake)),
                new SoulTypes.ConversationRecord(absentScene, 0L, 1L, SoulTypes.TurnKind.HEARD,
                        "Bradley: hey guys", Instant.EPOCH, "", "", null, null, List.of(jake, baddy)),
                new SoulTypes.ConversationRecord(UUID.randomUUID(), 0L, 2L, SoulTypes.TurnKind.HEARD,
                        "Bradley: old", Instant.EPOCH, "", "", null, null, List.of()));
        Set<UUID> scenes = SoulGroupPromptAssembler.allPresentScenes(history, Set.of(jake));
        assertEquals(Set.of(presentScene), scenes);
    }

    @Test
    void linesOfOneSceneReplayAsOneAssistantTurn() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        List<SoulTypes.ConversationRecord> history = List.of(
                inScene(first, 0, SoulTypes.TurnKind.HEARD, "Bradley: plans?"),
                inScene(first, 1, SoulTypes.TurnKind.SPOKEN, "Jake: mining."),
                inScene(first, 2, SoulTypes.TurnKind.SPOKEN, "Sara: fishing."),
                inScene(second, 3, SoulTypes.TurnKind.SPOKEN, "Jake: still mining."));
        List<SoulTypes.Message> messages = assembler.assemble(UUID.randomUUID(), "m", turn("ok"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")), history,
                Duration.ofSeconds(5)).messages();
        List<String> replayed = messages.stream().map(SoulTypes.Message::content).toList();
        int merged = replayed.indexOf("Jake: mining.\nSara: fishing.");
        assertTrue(merged > 0, replayed.toString());
        assertEquals(SoulTypes.Role.ASSISTANT, messages.get(merged).role());
        assertEquals("Bradley: plans?", replayed.get(merged - 1));
        assertEquals("Jake: still mining.", replayed.get(merged + 1), "another scene stays its own turn");
    }

    @Test
    void aBotOnAnotherBotsPersonaIsCastUnderItsOwnName() {
        assertEquals("You are Okie, a field engineer. Okie likes tools.",
                SoulGroupPromptAssembler.renameIdentity("You are Jake, a field engineer. Jake likes tools.",
                        "Jake", "Okie"));
        assertEquals("You are Jake.", SoulGroupPromptAssembler.renameIdentity("You are Jake.", "Jake", "jake"));
        assertEquals("Jakeson stays.", SoulGroupPromptAssembler.renameIdentity("Jakeson stays.", "Jake", "Okie"));
        SoulTypes.SoulProfile jakeProfile = new SoulTypes.SoulProfile("frens:jake", "Jake",
                List.of("You are Jake, an engineer."), List.of(), List.of(), List.of());
        String cast = contents(assembler.assemble(UUID.randomUUID(), "m", turn("ok"),
                List.of(jakeProfile, jakeProfile), List.of(), Duration.ofSeconds(5))).stream()
                .filter(c -> c.startsWith("CAST")).findFirst().orElseThrow();
        assertTrue(cast.contains("Jake:\nYou are Jake, an engineer."), cast);
        assertTrue(cast.contains("Sara:\nYou are Sara, an engineer."), cast);
    }

    @Test
    void playerSceneContractAsksEveryCompanionToAnswer() {
        String contract = assembler.assemble(UUID.randomUUID(), "m", turn("ok"),
                List.of(profile("frens:jake", "Jake"), profile("frens:jake", "Jake")), List.of(),
                Duration.ofSeconds(5)).messages().get(0).content();
        assertTrue(contract.contains("each companion answers in turn"), contract);
        assertFalse(contract.contains("must be the LAST line"), contract);
        assertTrue(contract.contains("never speak on their behalf"), contract);
    }

    // === 1.1.310 (#113, #67): single-voice top-up request ===

    @Test
    void singleVoiceDirectiveListsWhatWasSaidAndAsksForOneUntaggedLine() {
        assertEquals("[Already said in this scene:\nBob: Let's mine.\nJake: Torches first.\n"
                        + "Okie now answers Roti. Reply with ONLY what Okie says: one short line in their own"
                        + " voice, no name prefix, nothing else.]",
                SoulGroupPromptAssembler.singleVoiceDirective(List.of("Bob: Let's mine.", "Jake: Torches first."),
                        "Okie", "Roti"));
    }

    @Test
    void singleVoiceRequestCastsOnlyTheTargetButReplaysTheWholeScenesHistory() {
        SoulGroupTypes.GroupSceneTurn turn = turn("bots, what next?");
        List<SoulTypes.ConversationRecord> history = List.of(
                record(1, SoulTypes.TurnKind.HEARD, "Bradley: hey guys"),
                record(2, SoulTypes.TurnKind.SPOKEN, "Jake: Hey."),
                record(3, SoulTypes.TurnKind.SPOKEN, "Sara: Hi there."));
        SoulGroupPromptAssembler.Assembled assembled = assembler.assembleSingleVoice(UUID.randomUUID(), "m",
                turn, 1, profile("frens:jake", "Jake"), history, List.of("Jake: Mining."), Duration.ofSeconds(60));
        List<SoulTypes.Message> messages = assembled.request().messages();

        assertTrue(messages.get(0).content().startsWith("SCENE CONTRACT"));
        assertTrue(messages.get(0).content().contains("each companion answers in turn"));
        assertFalse(messages.get(0).content().contains("##FRENS"));
        String cast = messages.get(1).content();
        assertTrue(cast.startsWith("CAST\nSara:"), cast);
        assertFalse(cast.contains("Jake:"), cast);
        assertFalse(messages.get(2).content().contains("Jake:"), messages.get(2).content());
        // Both bots' past lines replay: the history filter uses the whole scene roster.
        assertTrue(messages.stream().anyMatch(m -> m.content().contains("Jake: Hey.")));
        assertTrue(messages.stream().anyMatch(m -> m.content().contains("Sara: Hi there.")));
        SoulTypes.Message directive = messages.get(messages.size() - 2);
        assertEquals(SoulTypes.Role.SYSTEM, directive.role());
        assertEquals(SoulGroupPromptAssembler.singleVoiceDirective(List.of("Jake: Mining."), "Sara", "Bradley"),
                directive.content());
        SoulTypes.Message last = messages.get(messages.size() - 1);
        assertEquals(SoulTypes.Role.USER, last.role());
        assertEquals("Bradley: bots, what next?", last.content());
        assertEquals(SoulGroupPromptAssembler.MAX_SINGLE_VOICE_OUTPUT_TOKENS,
                assembled.request().maxOutputTokens());
    }
}

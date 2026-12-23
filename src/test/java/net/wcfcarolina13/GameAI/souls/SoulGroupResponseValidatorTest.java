package net.wcfcarolina13.GameAI.souls;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks in the scene-line parse: speaker-tagged plain lines against the roster, hard caps,
 * unknown speakers and narration dropped, zero survivors = MALFORMED.
 */
class SoulGroupResponseValidatorTest {

    private final SoulGroupResponseValidator validator = new SoulGroupResponseValidator();
    private static final List<String> ROSTER = List.of("Jake", "Sara");

    @Test
    void quotedSentinelIsDroppedWithoutApplyingOrEndingScene() {
        for (String quoted : List.of("\"##FRENS {}\"", "\"##FRENS {\"facts\":[]}\"",
                "'##FRENS {\"facts\":[]}'")) {
            for (List<String> roster : List.of(ROSTER, List.of("Jake"))) {
                var parse = validator.parse("Jake: Morning.\n" + quoted + "\nJake: Still here.", roster);
                assertTrue(parse.accepted());
                assertTrue(parse.sideChannelRaw().isEmpty());
                assertTrue(parse.lines().stream().anyMatch(line -> line.text().contains("Still here.")));
                assertFalse(parse.lines().stream().anyMatch(line -> line.text().contains("##FRENS")));
                assertEquals(1, parse.dropped().size());
                assertEquals(SoulGroupResponseValidator.DropReason.SCAFFOLD, parse.dropped().getFirst().reason());
            }
        }
    }

    @Test
    void bareOwnerAddressCutsOffReplyOnPlayersBehalf() {
        var parse = validator.parse("Jake: Roti you should open the gate\nSara: Sure I will.",
                ROSTER, 4, "RotiWokeman", true);
        assertEquals(1, parse.lines().size());
        assertEquals(1, parse.ownerCutDropped());
    }

    @Test
    void happyParsePreservesSpeakerOrderAndIndices() {
        var parse = validator.parse("Jake: I say we mine tonight.\nSara: Too dangerous.\nJake: Fine, fishing then.", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(3, parse.lines().size());
        assertEquals(0, parse.lines().get(0).participantIndex());
        assertEquals("I say we mine tonight.", parse.lines().get(0).text());
        assertEquals(1, parse.lines().get(1).participantIndex());
        assertEquals(0, parse.lines().get(2).participantIndex());
    }

    @Test
    void unknownSpeakerAndNarrationLinesAreDropped() {
        var parse = validator.parse(
                "The two look at each other.\nVillager: hello!\nJake: Who said that?", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals(0, parse.lines().get(0).participantIndex());
    }

    @Test
    void speakerMatchIsCaseAndPunctuationInsensitive() {
        var parse = validator.parse("jake: hi\n**Sara**: hello", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(2, parse.lines().size());
        assertEquals(1, parse.lines().get(1).participantIndex());
    }

    @Test
    void perBotCapDropsTheThirdTurnForThatBot() {
        var parse = validator.parse(
                "Jake: one\nSara: hi\nJake: two\nSara: bye\nJake: three", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(4, parse.lines().size());
        assertEquals("bye", parse.lines().get(3).text());
    }

    @Test
    void sceneCapDropsTheTail() {
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            raw.append(i % 2 == 0 ? "Jake" : "Sara").append(": line ").append(i).append('\n');
        }
        // 8 candidate lines, per-bot cap trims to 2+2=4 first, so the scene cap never binds here;
        // use 4 speakers' worth by allowing 2 each — with a 2-name roster max survivors = 4.
        var parse = validator.parse(raw.toString(), ROSTER);
        assertTrue(parse.accepted());
        assertEquals(4, parse.lines().size());
    }

    @Test
    void banterSceneCapBindsAtFourLines() {
        List<String> roster = List.of("A", "B", "C", "D");
        StringBuilder raw = new StringBuilder();
        for (String name : roster) {
            raw.append(name).append(": one\n").append(name).append(": two\n");
        }
        var parse = validator.parse(raw.toString(), roster, SoulGroupTypes.BANTER_MAX_SCENE_LINES);
        assertTrue(parse.accepted());
        assertEquals(4, parse.lines().size());
    }

    @Test
    void sceneCapBindsWithALargerRoster() {
        List<String> roster = List.of("A", "B", "C", "D");
        StringBuilder raw = new StringBuilder();
        for (String word : List.of("one", "two")) {
            for (String name : roster) {
                raw.append(name).append(": ").append(word).append('\n');
            }
        }
        var parse = validator.parse(raw.toString(), roster); // 8 turns survive per-bot caps
        assertTrue(parse.accepted());
        assertEquals(SoulGroupTypes.MAX_SCENE_LINES, parse.lines().size());
    }

    @Test
    void overlongLineIsTruncatedAtASentenceBoundaryWhenOneExists() {
        String sentence = "This is a sentence that runs on for a while to build length. ";
        String raw = "Jake: " + sentence.repeat(8); // ~496 chars
        var parse = validator.parse(raw, ROSTER);
        assertTrue(parse.accepted());
        String text = parse.lines().get(0).text();
        assertTrue(text.length() <= SoulGroupTypes.MAX_LINE_CHARS);
        assertTrue(text.endsWith("."), "expected sentence-boundary truncation, got: ..." + text.substring(text.length() - 12));
    }

    @Test
    void thinkBlocksAreStrippedBeforeParsing() {
        var parse = validator.parse("<think>Jake: fake plan</think>Jake: real line", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("real line", parse.lines().get(0).text());
    }

    @Test
    void zeroSurvivingLinesIsMalformed() {
        var parse = validator.parse("nothing tagged here\nVillager: nope", ROSTER);
        assertFalse(parse.accepted());
        assertEquals(SoulTypes.FailureCode.MALFORMED, parse.failureCode());
        assertFalse(parse.reason().isEmpty());
    }

    @Test
    void blankAndNullInputAreMalformed() {
        assertFalse(validator.parse("", ROSTER).accepted());
        assertFalse(validator.parse(null, ROSTER).accepted());
    }

    // === Solo-roster leniency (2026-08-29): llama3.2:3b answered a roster-of-one banter
    // directive with untagged prose, and the strict "Name: line" grammar rejected every line
    // (outcome=failed:MALFORMED in the field log). With exactly one possible speaker there is
    // no ambiguity to protect against, so untagged lines attribute to that speaker.

    @Test
    void soloRosterAcceptsUntaggedLines() {
        SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                .parse("Quiet night, huh? Watch the tree line anyway.", List.of("Jake"), 4);
        assertTrue(parse.accepted(), "one speaker means untagged prose is unambiguous");
        assertEquals(1, parse.lines().size());
        assertEquals(0, parse.lines().get(0).participantIndex());
        assertEquals("Quiet night, huh? Watch the tree line anyway.", parse.lines().get(0).text());
    }

    @Test
    void soloRosterStripsAWrongNameTagInsteadOfRejecting() {
        // The shared profile means the model may tag lines with the PROFILE's name ("Jake")
        // while the roster bot is Bob — attribute to the only speaker, tag stripped.
        SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                .parse("Jake: That cave smells wrong.", List.of("Bob"), 4);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals(0, parse.lines().get(0).participantIndex());
        assertEquals("That cave smells wrong.", parse.lines().get(0).text());
    }

    @Test
    void soloRosterStillCapsLines() {
        SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                .parse("One.\nTwo.\nThree.\nFour.", List.of("Jake"), 4);
        assertTrue(parse.accepted());
        assertEquals(2, parse.lines().size(), "MAX_LINES_PER_BOT still binds a solo speaker");
    }

    @Test
    void multiRosterGrammarIsUnchangedByTheLeniency() {
        SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                .parse("Just some prose with no speaker tag.", List.of("Jake", "Sara"), 6);
        assertFalse(parse.accepted(), "with 2+ speakers an untagged line is still ambiguous");
    }

    @Test
    void soloRosterDropsModelScaffoldingInsteadOfSpeakingIt() {
        // "Here is the scene:" — a tag-shaped prefix with an EMPTY body used to fall through as
        // untagged prose and be spoken verbatim. A line ending in a bare colon is scaffolding.
        assertFalse(new SoulGroupResponseValidator()
                .parse("Here is the scene:", List.of("Jake"), 4).accepted());
        // Meta tags are narration markers, not wrong NAMES — dropped, never repaired.
        SoulGroupResponseValidator.SceneParse note = new SoulGroupResponseValidator()
                .parse("Note: this is narration\nJake: actual dialogue", List.of("Jake"), 4);
        assertTrue(note.accepted());
        assertEquals(1, note.lines().size());
        assertEquals("actual dialogue", note.lines().get(0).text());
        // Punctuation-only lines are noise.
        assertFalse(new SoulGroupResponseValidator()
                .parse(":", List.of("Jake"), 4).accepted());
    }

    @Test
    void soloRosterDropsLinesWrittenForTheOwnerInsteadOfSpeakingThem() {
        // Field log 2026-08-29 13:08: llama3.2:3b answered a solo banter directive with a
        // two-speaker exchange — the bot's question, then the PLAYER's answer. The wrong-tag
        // repair handed the player's line to the bot, so Jake visibly talked to himself.
        // A line tagged with the owner's name (or an abbreviation of it) is a line written for
        // the player, which the scene contract forbids — dropped, never repaired.
        SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                .parse("Jake: Morning, Roti. Any signs of movement?\nRoti: Not yet. Just the usual birdsong.",
                        List.of("Jake"), 4, "RotiWokeman");
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size(), "the owner's answer must not be spoken by the bot");
        assertEquals("Morning, Roti. Any signs of movement?", parse.lines().get(0).text());

        SoulGroupResponseValidator.SceneParse exact = new SoulGroupResponseValidator()
                .parse("RotiWokeman: I'm fine.\nJake: Good.", List.of("Jake"), 4, "RotiWokeman");
        assertEquals(1, exact.lines().size());
        assertEquals("Good.", exact.lines().get(0).text());

        // "Player:" / "Owner:" are scaffolding tags for the same thing.
        SoulGroupResponseValidator.SceneParse player = new SoulGroupResponseValidator()
                .parse("Player: hello?\nJake: Hi.", List.of("Jake"), 4, "RotiWokeman");
        assertEquals(1, player.lines().size());
        assertEquals("Hi.", player.lines().get(0).text());

        // Multi-roster grammar: an owner-tagged line was already dropped (unknown speaker).
        SoulGroupResponseValidator.SceneParse multi = new SoulGroupResponseValidator()
                .parse("Roti: hey\nJake: yo\nSara: sup", List.of("Jake", "Sara"), 6, "RotiWokeman");
        assertEquals(2, multi.lines().size());
    }

    @Test
    void soloMetaTagListCoversTheCommonScaffoldWords() {
        for (String meta : List.of("Note", "Scene", "Narrator", "System", "Output", "Response")) {
            SoulGroupResponseValidator.SceneParse parse = new SoulGroupResponseValidator()
                    .parse(meta + ": should not be spoken", List.of("Bob"), 4);
            assertFalse(parse.accepted(), meta + " must be treated as scaffolding, not a name");
        }
    }
    @Test
    void aPlayerAddressedLineEndsAnAmbientSceneSoNobodyAnswersForThem() {
        // Field 2026-08-29 18:52: Bob greeted Roti, then Jake answered as if he were Roti.
        String raw = "Bob: Morning, Roti. How's the sleep skill going?\nJake: Still a bit rough.\nBob: Hungry.";
        SoulGroupResponseValidator.SceneParse ambient = new SoulGroupResponseValidator()
                .parse(raw, List.of("Jake", "Bob"), 4, "RotiWokeman", true);
        assertEquals(1, ambient.lines().size(), "the scene must stop at the line addressed to Roti");
        assertEquals(1, ambient.lines().get(0).participantIndex());
        // Replies to the player (PLAYER scenes) are all addressed to them — no truncation there.
        SoulGroupResponseValidator.SceneParse reply = new SoulGroupResponseValidator()
                .parse(raw, List.of("Jake", "Bob"), 6, "RotiWokeman", false);
        assertEquals(3, reply.lines().size());
        // Abbreviations need 4+ letters: "Rot" is not the player, "Roti" is.
        assertTrue(SoulGroupResponseValidator.addressesOwner("Nice one, Roti!", "rotiwokeman"));
        assertFalse(SoulGroupResponseValidator.addressesOwner("That rot won't wash out.", "rotiwokeman"));
    }

    @Test
    void consecutiveLinesFromOneSpeakerMergeIntoASingleTurn() {
        // 1.1.196 field bug: the 3B model answered "Bob, Bob, Jake, Jake" — the same voice twice
        // with a playback pause between, and a two-line scene spoken entirely by one bot.
        var parse = validator.parse("Jake: What's with the sleep?\nJake: I switched to bare hands.\n"
                + "Sara: Not with that sword.\nSara: Don't give me a hard time.", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(2, parse.lines().size());
        assertEquals(0, parse.lines().get(0).participantIndex());
        assertEquals("What's with the sleep? I switched to bare hands.", parse.lines().get(0).text());
        assertEquals(1, parse.lines().get(1).participantIndex());
        assertEquals("Not with that sword. Don't give me a hard time.", parse.lines().get(1).text());
    }

    @Test
    void mergedRunCountsOnceAgainstThePerBotCap() {
        var parse = validator.parse("Jake: One.\nJake: Two.\nSara: Three.\nJake: Four.\nSara: Five.\nJake: Six.", ROSTER);
        assertTrue(parse.accepted());
        // Jake: "One. Two." (1 turn), Sara (1), Jake "Four." (2nd turn), Sara (2nd), Jake "Six." over the cap.
        assertEquals(4, parse.lines().size());
        assertEquals("Four.", parse.lines().get(2).text());
    }

    // === ##FRENS side channel (ontology Phase 3c) ===

    @Test
    void sentinelEndsTheSceneAndIsNeverASceneLine() {
        var parse = validator.parse("Jake: Morning.\n##FRENS {\"stance\":{\"Sara\":{\"warmth\":1}}}\n"
                + "Sara: Ignored after the tail.", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("Morning.", parse.lines().get(0).text());
        assertTrue(parse.sideChannelRaw().isPresent());
        assertEquals("{\"stance\":{\"Sara\":{\"warmth\":1}}}", parse.sideChannelRaw().get());
    }

    @Test
    void sentinelIsRecognisedWithLeadingWhitespace() {
        var parse = validator.parse("Jake: Morning.\n   ##FRENS   {\"facts\":[]}  ", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get(), "tail is trimmed");
    }

    @Test
    void sentinelFirstLeavesZeroLinesAndIsRejected() {
        var parse = validator.parse("##FRENS {\"stance\":{\"Jake\":{\"warmth\":1}}}\nJake: too late", ROSTER);
        assertFalse(parse.accepted());
        assertEquals(SoulTypes.FailureCode.MALFORMED, parse.failureCode());
        assertTrue(parse.sideChannelRaw().isEmpty(), "no scene, no side-effects");
    }

    @Test
    void anOrdinaryParseCarriesNoSideChannel() {
        var parse = validator.parse("Jake: I say we mine tonight.\nSara: Too dangerous.", ROSTER);
        assertTrue(parse.accepted());
        assertTrue(parse.sideChannelRaw().isEmpty());
    }

    // --- lenient sentinel match (1.1.214 review): models decorate the token, and an
    // exact-case miss let the JSON body be SPOKEN in a solo roster.

    @Test
    void lowercaseSentinelIsRecognised() {
        var parse = validator.parse("Jake: Morning.\n##frens {\"facts\":[]}\nSara: after", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("Morning.", parse.lines().get(0).text());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get());
    }

    @Test
    void boldWrappedSentinelIsRecognised() {
        var parse = validator.parse("Jake: Morning.\n**##FRENS {\"facts\":[]}**\nSara: after", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get());
    }

    @Test
    void spacedSentinelIsRecognised() {
        var parse = validator.parse("Jake: Morning.\n## FRENS {\"facts\":[]}\nSara: after", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get());
    }

    @Test
    void dashBulletSentinelIsRecognised() {
        var parse = validator.parse("Jake: Morning.\n- ##FRENS {\"facts\":[]}\nSara: after", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("Morning.", parse.lines().get(0).text());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get());
    }

    @Test
    void blockquoteBulletSentinelIsRecognised() {
        var parse = validator.parse("Jake: Morning.\n> ##FRENS {\"facts\":[]}\nSara: after", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("Morning.", parse.lines().get(0).text());
        assertEquals("{\"facts\":[]}", parse.sideChannelRaw().get());
    }

    @Test
    void decoratedSentinelIsNeverSpokenInASoloRoster() {
        String json = "{\"stance\":{\"Jake\":{\"warmth\":1}}}";
        for (String tail : List.of("##frens " + json, "**##FRENS " + json + "**", "## FRENS " + json,
                "- ##FRENS " + json)) {
            var parse = validator.parse("Quiet night.\n" + tail, List.of("Jake"), 4);
            assertTrue(parse.accepted(), tail);
            assertEquals(1, parse.lines().size(), tail);
            assertEquals("Quiet night.", parse.lines().get(0).text(), tail);
            assertFalse(parse.lines().get(0).text().contains("warmth"), tail);
            assertEquals(json, parse.sideChannelRaw().get(), tail);
        }
    }

    @Test
    void ordinaryProseBeginningWithFrensIsNotASentinel() {
        var parse = validator.parse("Jake: Frens are what keep us alive out here.", ROSTER);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertTrue(parse.sideChannelRaw().isEmpty());
    }

    @Test
    void dashBulletProseWithoutHashIsStillDialogue() {
        var parse = validator.parse("- Frens are what keep us alive.", List.of("Jake"), 4);
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals("- Frens are what keep us alive.", parse.lines().get(0).text());
        assertTrue(parse.sideChannelRaw().isEmpty());
    }

    // === 1.1.223 conversation smoothing ===

    @Test
    void aThirdPersonMentionOfTheOwnerNoLongerEndsTheScene() {
        // Field 2026-09-25: Bob asked Jake about Roti and the scene was cut before Jake answered.
        String raw = "Bob: Hey, Jake, what was RotiWokeman looking for the other day?\n"
                + "Jake: Iron, I think. He kept muttering about buckets.\n"
                + "Bob: RotiWokeman's not even paying attention to us, is he?\n"
                + "Jake: Never does.";
        var parse = validator.parse(raw, List.of("Jake", "Bob"), 4, "RotiWokeman", true);
        assertEquals(4, parse.lines().size(), "no line is spoken TO the owner");
        assertEquals(-1, parse.ownerCutIndex());
        assertEquals(0, parse.ownerCutDropped());
    }

    @Test
    void theOwnerAddressCutReportsWhereItCutAndHowMuchItDropped() {
        String raw = "Bob: Jake, the rain's letting up.\nJake: About time. What do you think, Roti?\n"
                + "Bob: He thinks it's grand.\nJake: Aye.";
        var parse = validator.parse(raw, List.of("Jake", "Bob"), 4, "RotiWokeman", true);
        assertEquals(2, parse.lines().size());
        assertEquals(1, parse.ownerCutIndex());
        assertEquals(2, parse.ownerCutDropped());
        // A PLAYER scene is all addressed to the owner — never cut, nothing reported.
        var reply = validator.parse(raw, List.of("Jake", "Bob"), 6, "RotiWokeman", false);
        assertEquals(4, reply.lines().size());
        assertEquals(-1, reply.ownerCutIndex());
    }

    @Test
    void wrappingQuotesAreStrippedFromSceneLines() {
        String raw = "Jake: \"Rain again.\"\nSara: “Figures.”\n\"Jake: Fish bite in the rain, though.\"\n"
                + "Sara: 'I don't mind it.'";
        var parse = validator.parse(raw, ROSTER);
        assertTrue(parse.accepted());
        assertEquals(4, parse.lines().size());
        assertEquals("Rain again.", parse.lines().get(0).text());
        assertEquals("Figures.", parse.lines().get(1).text());
        assertEquals("Fish bite in the rain, though.", parse.lines().get(2).text(), "whole-line quotes");
        assertEquals("I don't mind it.", parse.lines().get(3).text());
    }

    @Test
    void quoteStrippingOnlyRemovesAMatchedWrappingPair() {
        assertEquals("Hi there.", SoulGroupResponseValidator.stripWrappingQuotes("\"Hi there.\""));
        assertEquals("nested", SoulGroupResponseValidator.stripWrappingQuotes("\"'nested'\""));
        assertEquals("'Tis a fine day.", SoulGroupResponseValidator.stripWrappingQuotes("'Tis a fine day."));
        assertEquals("\"Hi,\" he said, \"bye\"",
                SoulGroupResponseValidator.stripWrappingQuotes("\"Hi,\" he said, \"bye\""));
        assertEquals("'twas' and 'is'",
                SoulGroupResponseValidator.stripWrappingQuotes("'twas' and 'is'"));
        assertEquals("\"", SoulGroupResponseValidator.stripWrappingQuotes("\""));
        assertEquals("", SoulGroupResponseValidator.stripWrappingQuotes(null));
    }

    @Test
    void everyDroppedLineIsReportedWithItsReason() {
        String raw = "The two look at each other.\n"       // 0 untagged narration
                + "Villager: hello!\n"                      // 1 unknown speaker
                + "Jake: Rain again.\n"                     // 2 kept
                + "Roti: Yes, I noticed.\n"                 // 3 owner-tagged
                + "Sara: Figures.\n"                        // 4 kept
                + "Jake: Fish bite in the rain.\n"          // 5 kept (Jake's 2nd turn)
                + "Sara: True.\n"                           // 6 kept (Sara's 2nd turn)
                + "Jake: And another thing.";               // 7 Jake's 3rd turn
        var parse = validator.parse(raw, ROSTER, 6, "RotiWokeman");
        assertEquals(4, parse.lines().size());
        List<SoulGroupResponseValidator.DroppedLine> dropped = parse.dropped();
        assertEquals(4, dropped.size(), dropped.toString());
        assertEquals(new SoulGroupResponseValidator.DroppedLine(0,
                SoulGroupResponseValidator.DropReason.UNTAGGED, "The two look at each other."), dropped.get(0));
        assertEquals(SoulGroupResponseValidator.DropReason.UNKNOWN_SPEAKER, dropped.get(1).reason());
        assertEquals(1, dropped.get(1).rawIndex());
        assertEquals(SoulGroupResponseValidator.DropReason.OWNER_TAGGED, dropped.get(2).reason());
        assertEquals(3, dropped.get(2).rawIndex());
        assertEquals(SoulGroupResponseValidator.DropReason.PER_BOT_CAP, dropped.get(3).reason());
        assertEquals(7, dropped.get(3).rawIndex());
    }

    @Test
    void theSceneCapIsReportedAsADrop() {
        var parse = validator.parse("Jake: One.\nSara: Two.\nJake: Three.", ROSTER, 2, "");
        assertEquals(2, parse.lines().size());
        assertEquals(1, parse.dropped().size());
        assertEquals(SoulGroupResponseValidator.DropReason.SCENE_CAP, parse.dropped().get(0).reason());
        assertEquals(2, parse.dropped().get(0).rawIndex());
    }

    @Test
    void aRejectedSceneStillCarriesItsDrops() {
        var parse = validator.parse("Villager: hi\nNarrator: the end", ROSTER);
        assertFalse(parse.accepted());
        assertEquals(2, parse.dropped().size());
    }

    @Test
    void mergeSpeakerRunsJoinsOneSpeakerAfterTheMiddleLineIsDropped() {
        // Jake, Bob, Jake with Bob dropped by novelty: one Jake turn, not two (finding 3)
        List<SoulGroupTypes.SceneLine> afterNovelty = List.of(
                new SoulGroupTypes.SceneLine(0, "Morning."),
                new SoulGroupTypes.SceneLine(0, "Still here."));
        var merged = SoulGroupResponseValidator.mergeSpeakerRuns(afterNovelty, false);
        assertEquals(1, merged.size());
        assertEquals(0, merged.get(0).participantIndex());
        assertEquals("Morning. Still here.", merged.get(0).text());

        List<SoulGroupTypes.SceneLine> mixed = List.of(
                new SoulGroupTypes.SceneLine(0, "A."),
                new SoulGroupTypes.SceneLine(1, "B."),
                new SoulGroupTypes.SceneLine(1, "C."),
                new SoulGroupTypes.SceneLine(0, "D."));
        var mixedMerged = SoulGroupResponseValidator.mergeSpeakerRuns(mixed, false);
        assertEquals(3, mixedMerged.size());
        assertEquals("B. C.", mixedMerged.get(1).text());
    }

    @Test
    void mergeSpeakerRunsCapsTheMergedLineLength() {
        String longLine = "word ".repeat(70).strip() + ".";
        var merged = SoulGroupResponseValidator.mergeSpeakerRuns(List.of(
                new SoulGroupTypes.SceneLine(0, longLine),
                new SoulGroupTypes.SceneLine(0, longLine)), false);
        assertEquals(1, merged.size());
        assertTrue(merged.get(0).text().length() <= SoulGroupTypes.MAX_LINE_CHARS);
    }

    @Test
    void mergeSpeakerRunsLeavesSoloScenesAlone() {
        List<SoulGroupTypes.SceneLine> solo = List.of(
                new SoulGroupTypes.SceneLine(0, "Hm."),
                new SoulGroupTypes.SceneLine(0, "Rain again."));
        assertEquals(solo, SoulGroupResponseValidator.mergeSpeakerRuns(solo, true));
    }

    // === Stage directions (1.1.277) ===

    @Test
    void stageDirectionsAreStrippedFromSceneLines() {
        var parse = validator.parse("Jake: (chuckles) Fair enough.\nSara: Sure. (dryly)",
                List.of("Jake", "Sara"));
        assertTrue(parse.accepted());
        assertEquals("Fair enough.", parse.lines().get(0).text());
        assertEquals("Sure.", parse.lines().get(1).text());
    }

    @Test
    void ordinaryParenthesesSurviveInSceneLines() {
        var parse = validator.parse("Bob: Meet me there (near the river).", List.of("Bob", "Sara"));
        assertTrue(parse.accepted());
        assertEquals("Meet me there (near the river).", parse.lines().getFirst().text());
    }

    @Test
    void soloStageDirectionOnlyLineIsDroppedAsNoise() {
        var parse = validator.parse("Bob: Morning.\n(sighs)\n*sighs* Fine.", List.of("Bob"));
        assertTrue(parse.accepted());
        assertEquals(2, parse.lines().size());
        assertEquals("Morning.", parse.lines().get(0).text());
        assertEquals("Fine.", parse.lines().get(1).text());
        assertEquals(1, parse.dropped().size());
        assertEquals(SoulGroupResponseValidator.DropReason.NOISE, parse.dropped().getFirst().reason());

        var only = validator.parse("(sighs)", List.of("Bob"));
        assertFalse(only.accepted());
        assertEquals(SoulGroupResponseValidator.DropReason.NOISE, only.dropped().getFirst().reason());
    }

    @Test
    void taggedStageDirectionOnlyLineIsDroppedAsNoise() {
        var parse = validator.parse("Jake: (shrugs)\nSara: Fine.", List.of("Jake", "Sara"));
        assertTrue(parse.accepted());
        assertEquals(1, parse.lines().size());
        assertEquals(1, parse.lines().getFirst().participantIndex());
        assertEquals(SoulGroupResponseValidator.DropReason.NOISE, parse.dropped().getFirst().reason());
    }

    @Test
    void emphasisAndSpeechShapedSpansSurviveInSceneLines() {
        var parse = validator.parse(
                "Jake: Speak *softly* and carry a big stick.\nSara: (Beat it!)\nJake: She said it *softly*.",
                List.of("Jake", "Sara"));
        assertTrue(parse.accepted());
        assertEquals(3, parse.lines().size());
        assertEquals("Speak *softly* and carry a big stick.", parse.lines().get(0).text());
        assertEquals("(Beat it!)", parse.lines().get(1).text());
        assertEquals("She said it *softly*.", parse.lines().get(2).text());
    }

    @Test
    void sentenceBoundaryStageDirectionsStillStrippedInSceneLines() {
        var parse = validator.parse("Jake: Well, fine. *sighs heavily* Let's go.\nSara: Sure. *sighs*",
                List.of("Jake", "Sara"));
        assertTrue(parse.accepted());
        assertEquals("Well, fine. Let's go.", parse.lines().get(0).text());
        assertEquals("Sure.", parse.lines().get(1).text());
    }

    // === 1.1.310 (#113, #67): single-voice top-up replies ===

    private static final List<String> SCENE = List.of("Bob", "Jake", "Okie");

    @Test
    void singleVoiceLineStripsTheTargetsOwnTag() {
        assertEquals(java.util.Optional.of("Let's dig in."),
                SoulGroupResponseValidator.singleVoiceLine("Okie: Let's dig in.", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceLineDropsAReplyTaggedWithAnotherRosterBot() {
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Bob: I'd rather fish.", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("**Jake:** Torches first.", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceLineDropsAReplyWrittenForTheOwner() {
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Roti: Sounds good.", SCENE, 2, "RotiWokeman"));
    }

    @Test
    void singleVoiceLineKeepsAnUntaggedReplyAndOnlyItsFirstLine() {
        assertEquals(java.util.Optional.of("Mining sounds fun."),
                SoulGroupResponseValidator.singleVoiceLine("\n  \"Mining sounds fun.\"\nBob: me too", SCENE, 2, "Roti"));
        // A colon after a multi-word or lowercase prefix is ordinary dialogue.
        assertEquals(java.util.Optional.of("Here's the thing: it's dark."),
                SoulGroupResponseValidator.singleVoiceLine("Here's the thing: it's dark.", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.of("well: maybe."),
                SoulGroupResponseValidator.singleVoiceLine("well: maybe.", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceLineIsEmptyForBlankOrStageDirectionOnlyReplies() {
        assertEquals(java.util.Optional.empty(), SoulGroupResponseValidator.singleVoiceLine("", SCENE, 0, "Roti"));
        assertEquals(java.util.Optional.empty(), SoulGroupResponseValidator.singleVoiceLine(" \n\n ", SCENE, 0, "Roti"));
        assertEquals(java.util.Optional.empty(), SoulGroupResponseValidator.singleVoiceLine(null, SCENE, 0, "Roti"));
        assertEquals(java.util.Optional.empty(), SoulGroupResponseValidator.singleVoiceLine("Bob:", SCENE, 0, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("(shrugs)", SCENE, 0, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("##FRENS {}", SCENE, 0, "Roti"));
    }

    @Test
    void singleVoiceLineDropsScaffoldingInsteadOfVoicingIt() {
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Here is what Okie says:\nLet's dig.", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Narrator: Okie nods.", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Response: Sure thing.", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceLineDropsAReplyTaggedWithANameOutsideTheScene() {
        // An absent bot's line is never put in the target's mouth. Accepted cost: a one-word
        // capitalised lead-in such as "Look: a cave." is dropped too (the caller retries once).
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Baddy: Count me in.", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("**Baddy:** hi", SCENE, 2, "Roti"));
        assertEquals(java.util.Optional.empty(),
                SoulGroupResponseValidator.singleVoiceLine("Look: a cave.", SCENE, 2, "Roti"));
        // The target's own tag is still stripped and the line kept.
        assertEquals(java.util.Optional.of("hi"),
                SoulGroupResponseValidator.singleVoiceLine("Okie: hi", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceNamesWhyAReplyWasDropped() {
        assertEquals("empty", dropToken(" \n "));
        assertEquals("empty", dropToken(null));
        assertEquals("preamble", dropToken("Here is what Okie says:\nLet's dig."));
        assertEquals("preamble", dropToken("Narrator: Okie nods."));
        assertEquals("other-tag", dropToken("Bob: I'd rather fish."));
        assertEquals("owner-tag", dropToken("Roti: Sounds good."));
        assertEquals("name-tag", dropToken("Baddy: Count me in."));
        assertEquals("sentinel", dropToken("##FRENS {}"));
        assertEquals("invalid", dropToken("(shrugs)"));
        SoulGroupResponseValidator.SingleVoice kept = SoulGroupResponseValidator.singleVoice("Okie: hi", SCENE, 2, "Roti");
        assertEquals(java.util.Optional.of("hi"), kept.line());
        assertEquals(null, kept.drop());
    }

    private static String dropToken(String raw) {
        SoulGroupResponseValidator.SingleVoice verdict = SoulGroupResponseValidator.singleVoice(raw, SCENE, 2, "Roti");
        assertEquals(java.util.Optional.empty(), verdict.line());
        return verdict.drop().token();
    }

    @Test
    void singleVoiceLineDropsADoubleTagThatEndsOnAnotherBot() {
        // 1.1.310 review: "Okie: Bob: ..." was voiced by Okie with Bob's tag in it.
        assertEquals("other-tag", SoulGroupResponseValidator.singleVoice(
                "Okie: Bob: I'd rather fish.", SCENE, 2, "Roti").drop().token());
        assertEquals(java.util.Optional.of("I'd rather fish."),
                SoulGroupResponseValidator.singleVoiceLine("Okie: Okie: I'd rather fish.", SCENE, 2, "Roti"));
    }

    @Test
    void singleVoiceLineFindsTheTargetsOwnTaggedLineBehindAnotherBots() {
        assertEquals(java.util.Optional.of("Count me in."),
                SoulGroupResponseValidator.singleVoiceLine("Bob: I'd fish.\nOkie: Count me in.", SCENE, 2, "Roti"));
        // An untagged line behind another bot's stays with nobody.
        assertEquals("other-tag", SoulGroupResponseValidator.singleVoice(
                "Bob: I'd fish.\nAnd mine.", SCENE, 2, "Roti").drop().token());
    }
}

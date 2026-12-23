package net.wcfcarolina13.GameAI.souls;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Validates a group-scene orchestration response: plain speaker-tagged lines
 * ({@code Name: dialogue}), one per line, speakers drawn from the scene's roster.
 *
 * <p>Chosen over structured JSON deliberately — small local models (3B/8B) emit tagged dialogue
 * lines far more reliably than valid JSON. The parse is drop-based, never repair-based: a line
 * with an unknown speaker, no speaker tag, or an empty body is discarded; caps
 * ({@link SoulGroupTypes#MAX_LINES_PER_BOT}, {@link SoulGroupTypes#MAX_SCENE_LINES},
 * {@link SoulGroupTypes#MAX_LINE_CHARS}) trim rather than reject. Only a response with zero
 * surviving lines fails, as {@link SoulTypes.FailureCode#MALFORMED}. Like
 * {@link SoulResponseValidator}, output text is inert dialogue only.
 */
public final class SoulGroupResponseValidator {

    /** A speaker tag longer than this many raw chars is treated as narration, not a tag. */
    private static final int MAX_SPEAKER_TAG_CHARS = 40;

    /** Tag words that are model scaffolding, never speaker names — a solo roster's wrong-tag
     *  repair must not turn "Note: …" narration into spoken dialogue (2026-08-29 review #4). */
    private static final java.util.Set<String> META_TAGS = java.util.Set.of(
            "note", "notes", "scene", "narrator", "narration", "system", "user", "assistant",
            "output", "response", "context", "instruction", "instructions", "player", "owner");
    /** Sentence-boundary truncation only applies past this many chars; earlier ends hard-cut. */
    private static final int MIN_TRUNCATION_SENTENCE_CHARS = 80;

    private static final Pattern SECTION_SIGN_CODE = Pattern.compile("§.");
    /** One capitalised word, optionally wrapped in markdown emphasis: how a speaker tag looks. */
    private static final Pattern NAME_SHAPED_TAG = Pattern.compile("^\\*{0,2}[A-Z][A-Za-z0-9_]*\\*{0,2}$");

    /**
     * Sentinel opening the optional structured side channel (ontology Phase 3c). A line whose
     * first non-space characters are this token ENDS the scene — everything after it is dropped
     * and the line itself never becomes a {@link SoulGroupTypes.SceneLine}, so a model that emits
     * it can never have it spoken. Parsing the tail is not this class's job; see
     * {@code SoulSideChannelOps}.
     */
    static final String SIDE_CHANNEL_SENTINEL = "##FRENS";

    /** Why a raw output line never became a scene line (1.1.223 diagnostics). */
    public enum DropReason {
        /** Tagged with a name outside the roster (multi-speaker grammar). */
        UNKNOWN_SPEAKER,
        /** Tagged with the owner's name or an abbreviation of it — a line written for the player. */
        OWNER_TAGGED,
        /** A solo roster's scaffolding tag ("Note:", "Scene:") or a tag with no body. */
        SCAFFOLD,
        /** Untagged narration/prose in a multi-speaker scene — ambiguous, never attributed. */
        UNTAGGED,
        /** The speaker already has {@link SoulGroupTypes#MAX_LINES_PER_BOT} turns in this scene. */
        PER_BOT_CAP,
        /** The scene reached its line cap; this line and everything after it were not read. */
        SCENE_CAP,
        /** Punctuation-only or empty after cleaning. */
        NOISE
    }

    /** One dropped output line: its index in the raw output, why, and the cleaned text. */
    public record DroppedLine(int rawIndex, DropReason reason, String text) {
        public DroppedLine {
            text = text == null ? "" : text;
        }
    }

    /**
     * Outcome of {@link #parse}. {@code lines()} is roster-verified, capped dialogue;
     * {@code sideChannelRaw()} is the trimmed text following a {@code ##FRENS} sentinel, empty
     * when the model emitted none (the expected common case). {@code dropped()} lists every raw
     * line discarded by the grammar or the caps; {@code ownerCutIndex()} is the index (in
     * {@code lines()}) of the line that addressed the owner and ended an ambient scene, or -1,
     * and {@code ownerCutDropped()} how many parsed lines that cut removed.
     */
    public record SceneParse(boolean accepted, List<SoulGroupTypes.SceneLine> lines,
                              SoulTypes.FailureCode failureCode, String reason,
                              java.util.Optional<String> sideChannelRaw,
                              List<DroppedLine> dropped, int ownerCutIndex, int ownerCutDropped) {
        public SceneParse {
            lines = lines == null ? List.of() : List.copyOf(lines);
            reason = reason == null ? "" : reason;
            sideChannelRaw = sideChannelRaw == null ? java.util.Optional.empty() : sideChannelRaw;
            dropped = dropped == null ? List.of() : List.copyOf(dropped);
        }

        /** Pre-1.1.223 five-arg shape: no drop or cut metadata. */
        public SceneParse(boolean accepted, List<SoulGroupTypes.SceneLine> lines,
                          SoulTypes.FailureCode failureCode, String reason,
                          java.util.Optional<String> sideChannelRaw) {
            this(accepted, lines, failureCode, reason, sideChannelRaw, List.of(), -1, 0);
        }

        /** Pre-3c four-arg shape; keeps existing callers and tests source-stable. */
        public SceneParse(boolean accepted, List<SoulGroupTypes.SceneLine> lines,
                          SoulTypes.FailureCode failureCode, String reason) {
            this(accepted, lines, failureCode, reason, java.util.Optional.empty());
        }
    }

    public SoulGroupResponseValidator() {
        // No collaborators — parsing is a pure function of its arguments.
    }

    /**
     * Parses raw provider text into verified scene lines.
     *
     * @param raw the unmodified provider response
     * @param rosterDisplayNames display names index-aligned with the scene turn's roster; a
     *     line's speaker must normalize-match one of these or the line is dropped
     */
    public SceneParse parse(String raw, List<String> rosterDisplayNames) {
        return parse(raw, rosterDisplayNames, SoulGroupTypes.MAX_SCENE_LINES);
    }

    /** @param maxSceneLines total-line cap for this scene kind (player 6, banter 4). */
    public SceneParse parse(String raw, List<String> rosterDisplayNames, int maxSceneLines) {
        return parse(raw, rosterDisplayNames, maxSceneLines, "");
    }

    /**
     * True when a speaker tag names the scene owner: exact, or a ≥3-char abbreviation the model
     * is prone to ("Roti" for "RotiWokeman"). Such a line was written FOR the player.
     */
    static boolean isOwnerTag(String normalizedSpeaker, String normalizedOwner) {
        if (normalizedOwner == null || normalizedOwner.isEmpty()
                || normalizedSpeaker == null || normalizedSpeaker.isEmpty()) {
            return false;
        }
        return normalizedSpeaker.equals(normalizedOwner)
                || (normalizedSpeaker.length() >= 3 && normalizedOwner.startsWith(normalizedSpeaker));
    }

    /**
     * @param ownerDisplayName the scene owner's (player's) display name. A line tagged with it —
     *     or an abbreviation of it — is one the model wrote for the player, which the contract
     *     forbids; it is dropped under every roster size. 2026-08-29 field fix: the solo
     *     wrong-tag repair used to strip that tag and hand the player's answer to the lone bot,
     *     so Jake visibly asked a question and then answered himself.
     */
    public SceneParse parse(String raw, List<String> rosterDisplayNames, int maxSceneLines,
                            String ownerDisplayName) {
        return parse(raw, rosterDisplayNames, maxSceneLines, ownerDisplayName, false);
    }

    /**
     * @param endAtOwnerAddress for ambient scenes (banter/work/local): the first line that
     *     addresses the owner by name ends the scene — everything after it is dropped. Field
     *     2026-08-29: "Bob: Morning, Roti. How's the sleep skill going?" was followed by Jake
     *     answering on Roti's behalf. PLAYER scenes (replies to the owner) pass {@code false}.
     */
    public SceneParse parse(String raw, List<String> rosterDisplayNames, int maxSceneLines,
                            String ownerDisplayName, boolean endAtOwnerAddress) {
        if (raw == null || raw.isBlank() || rosterDisplayNames == null || rosterDisplayNames.isEmpty()) {
            return reject("blank output");
        }
        if (raw.indexOf('\u0000') >= 0) {
            return reject("contains a NUL character");
        }
        String text = SoulResponseValidator.sanitizeBase(raw);

        List<String> normRoster = new ArrayList<>(rosterDisplayNames.size());
        for (String name : rosterDisplayNames) {
            normRoster.add(normalize(name));
        }
        String normOwner = normalize(ownerDisplayName == null ? "" : ownerDisplayName);

        // Solo-roster leniency (2026-08-29 field fix): with exactly ONE possible speaker the
        // "Name: line" grammar protects nothing — the 3B model answered a solo banter directive
        // with untagged prose and every line was dropped (outcome=failed:MALFORMED). For a
        // roster of one, untagged lines attribute to that speaker, and a line tagged with a
        // WRONG name (typically the shared profile's name rather than the bot's display name)
        // has its tag stripped instead of being rejected. Multi-speaker grammar is unchanged:
        // an untagged line is genuinely ambiguous there and still drops.
        boolean soloRoster = rosterDisplayNames.size() == 1;

        int[] perBot = new int[rosterDisplayNames.size()];
        List<SoulGroupTypes.SceneLine> lines = new ArrayList<>();
        List<DroppedLine> dropped = new ArrayList<>();
        java.util.Optional<String> sideChannelRaw = java.util.Optional.empty();
        String[] rawLines = text.split("\n");
        for (int rawIndex = 0; rawIndex < rawLines.length; rawIndex++) {
            String line = cleanLine(rawLines[rawIndex]);
            // Checked BEFORE the line cap so a tail that follows a full-length scene is still
            // captured (and, more importantly, still stripped) rather than left unread.
            java.util.Optional<String> sentinelTail = sideChannelTail(line);
            if (sentinelTail.isPresent()) {
                sideChannelRaw = sentinelTail;
                break; // end of scene: this line and everything after it are dropped
            }
            String unquoted = stripWrappingQuotes(line);
            if (sideChannelTail(line.replaceFirst("^[\"'“”‘’«]+", "")).isPresent()) {
                // Quoted instructions are model scaffolding, never executable or spoken.
                dropped.add(new DroppedLine(rawIndex, DropReason.SCAFFOLD, line));
                continue;
            }
            line = unquoted;
            if (lines.size() >= maxSceneLines) {
                if (!line.isEmpty()) {
                    dropped.add(new DroppedLine(rawIndex, DropReason.SCENE_CAP, line));
                }
                break;
            }
            if (line.isEmpty()) {
                continue;
            }
            int idx;
            String body;
            int colon = line.indexOf(':');
            boolean tagLike = colon > 0 && colon <= MAX_SPEAKER_TAG_CHARS
                    && !normalize(line.substring(0, colon)).isEmpty();
            boolean tagged = tagLike && !line.substring(colon + 1).strip().isEmpty();
            if (tagged) {
                String speaker = normalize(line.substring(0, colon));
                body = stripWrappingQuotes(line.substring(colon + 1).strip());
                idx = normRoster.indexOf(speaker);
                if (idx < 0) {
                    boolean ownerTag = isOwnerTag(speaker, normOwner);
                    if (soloRoster && !META_TAGS.contains(speaker) && !ownerTag) {
                        idx = 0; // wrong NAME tag, one possible speaker — strip it, keep the line
                    } else {
                        // unknown speaker or scaffolding tag — dropped, never repaired
                        dropped.add(new DroppedLine(rawIndex, ownerTag ? DropReason.OWNER_TAGGED
                                : soloRoster ? DropReason.SCAFFOLD : DropReason.UNKNOWN_SPEAKER, line));
                        continue;
                    }
                }
            } else if (soloRoster) {
                if (tagLike || line.endsWith(":")) {
                    // "Here is the scene:" — a tag with no body is scaffolding, not prose
                    dropped.add(new DroppedLine(rawIndex, DropReason.SCAFFOLD, line));
                    continue;
                }
                if (line.replaceAll("[\\p{Punct}\\s]", "").isEmpty()) {
                    dropped.add(new DroppedLine(rawIndex, DropReason.NOISE, line));
                    continue; // punctuation-only noise
                }
                idx = 0;
                body = line;
            } else {
                // narration or untagged prose is ambiguous with 2+ speakers
                dropped.add(new DroppedLine(rawIndex, DropReason.UNTAGGED, line));
                continue;
            }
            // 1.1.277: "(chuckles) Fair enough." was spoken, voiced and replayed into party
            // history. A line that was only a stage direction is dropped as NOISE below.
            body = stripWrappingQuotes(SoulResponseValidator.stripStageDirections(body));
            if (body.isEmpty()) {
                dropped.add(new DroppedLine(rawIndex, DropReason.NOISE, line));
                continue;
            }
            // Multi-speaker scenes: a run of lines from one speaker is one turn. The 3B model
            // likes "A, A, B, B", which played as the same voice twice with a pause between
            // (1.1.196 field bug). Merging keeps every word and counts once against the per-bot
            // cap. Solo scenes keep their lines — there the breaks are deliberate pacing.
            int last = lines.size() - 1;
            if (!soloRoster && last >= 0 && lines.get(last).participantIndex() == idx) {
                lines.set(last, new SoulGroupTypes.SceneLine(idx,
                        truncateLine(lines.get(last).text() + " " + body)));
                continue;
            }
            if (perBot[idx] >= SoulGroupTypes.MAX_LINES_PER_BOT) {
                dropped.add(new DroppedLine(rawIndex, DropReason.PER_BOT_CAP, line));
                continue;
            }
            perBot[idx]++;
            lines.add(new SoulGroupTypes.SceneLine(idx, truncateLine(body)));
        }

        int ownerCutIndex = -1;
        int ownerCutDropped = 0;
        if (endAtOwnerAddress && !normOwner.isEmpty()) {
            // 1.1.223: only a line spoken TO the owner ends the scene. A third-person mention
            // ("what was RotiWokeman looking for?") used to cut here too, so the other bot never
            // got to answer.
            for (int i = 0; i < lines.size() - 1; i++) {
                if (OwnerAddressPolicy.isVocative(lines.get(i).text(), normOwner)) {
                    ownerCutIndex = i;
                    ownerCutDropped = lines.size() - (i + 1);
                    lines = new ArrayList<>(lines.subList(0, i + 1));
                    break;
                }
            }
        }
        if (lines.isEmpty()) {
            // Sentinel-first (or an otherwise empty scene): rejected exactly as before, and the
            // side channel is deliberately NOT carried out — no scene, no side-effects.
            return new SceneParse(false, List.of(), SoulTypes.FailureCode.MALFORMED,
                    "no roster-tagged dialogue lines", java.util.Optional.empty(), dropped, -1, 0);
        }
        return new SceneParse(true, lines, null, "", sideChannelRaw, dropped, ownerCutIndex, ownerCutDropped);
    }

    /**
     * 1.1.310 (#113, #67): the one line a single-voice top-up reply may add for
     * {@code sceneRoster.get(targetIndex)}, or empty. Takes the first non-blank line, or,
     * when that one is tagged with another bot, the first later line tagged with the target's own name. A
     * leading speaker tag is checked against the FULL scene roster before anything else: the
     * target's own tag is stripped; another roster member's tag, the owner's, a scaffolding tag
     * ("Narrator:"), any other one-word capitalised name tag ("Baddy:", absent from the scene) or a
     * line ending in a colon (a preamble) drops the reply
     * (drop, never repair: the solo-roster leniency of {@link #parse} would otherwise hand that
     * line to the target). Anything else is kept whole and goes through {@link #parse} as
     * "Target: text" with a roster of one and a one-line cap, so every existing cleaning rule
     * (stage directions, quotes, length cap, side-channel sentinel) still applies.
     */
    static java.util.Optional<String> singleVoiceLine(String raw, List<String> sceneRoster, int targetIndex,
                                                      String ownerDisplayName) {
        return singleVoice(raw, sceneRoster, targetIndex, ownerDisplayName).line();
    }

    /** Why {@link #singleVoice} dropped a top-up reply; logged as {@link #token()}, never with the text. */
    enum SingleVoiceDrop {
        EMPTY("empty"), OTHER_TAG("other-tag"), OWNER_TAG("owner-tag"), NAME_TAG("name-tag"),
        PREAMBLE("preamble"), SENTINEL("sentinel"), INVALID("invalid");

        private final String token;

        SingleVoiceDrop(String token) {
            this.token = token;
        }

        String token() {
            return token;
        }
    }

    /** A top-up reply's verdict: the kept line, or the reason it was dropped (exactly one is set). */
    record SingleVoice(java.util.Optional<String> line, SingleVoiceDrop drop) {
        static SingleVoice kept(String line) {
            return new SingleVoice(java.util.Optional.of(line), null);
        }

        static SingleVoice dropped(SingleVoiceDrop drop) {
            return new SingleVoice(java.util.Optional.empty(), drop);
        }
    }

    /** As {@link #singleVoiceLine}, with the drop reason (1.1.310 sandbox: the log had none). */
    static SingleVoice singleVoice(String raw, List<String> sceneRoster, int targetIndex, String ownerDisplayName) {
        if (raw == null || sceneRoster == null || targetIndex < 0 || targetIndex >= sceneRoster.size()) {
            return SingleVoice.dropped(raw == null ? SingleVoiceDrop.EMPTY : SingleVoiceDrop.INVALID);
        }
        SingleVoice verdict = SingleVoice.dropped(SingleVoiceDrop.EMPTY);
        boolean firstLine = true;
        for (String candidate : raw.replace("\r", "").split("\n")) {
            if (candidate.isBlank()) {
                continue;
            }
            String line = candidate.strip();
            if (firstLine) {
                verdict = singleVoiceOf(line, sceneRoster, targetIndex, ownerDisplayName);
                firstLine = false;
                if (verdict.drop() != SingleVoiceDrop.OTHER_TAG) {
                    return verdict;
                }
            } else if (speakerIndex(line, sceneRoster) == targetIndex) {
                // The model wrote the scene on: a line it tagged with the target's own name is the target's.
                SingleVoice own = singleVoiceOf(line, sceneRoster, targetIndex, ownerDisplayName);
                if (own.line().isPresent()) {
                    return own;
                }
            }
        }
        return verdict;
    }

    /** The roster index a line's leading tag names, or -1 (no tag, or a name outside the roster). */
    private static int speakerIndex(String line, List<String> sceneRoster) {
        int colon = line.indexOf(':');
        String tag = colon > 0 && colon <= MAX_SPEAKER_TAG_CHARS ? normalize(line.substring(0, colon)) : "";
        if (!tag.isEmpty()) {
            for (int i = 0; i < sceneRoster.size(); i++) {
                if (normalize(sceneRoster.get(i)).equals(tag)) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** {@link #singleVoice} for one non-blank line. */
    private static SingleVoice singleVoiceOf(String first, List<String> sceneRoster, int targetIndex,
                                             String ownerDisplayName) {
        // "Here is what Okie says:" is a preamble; behind the "Target: " prefix parse would voice it.
        if (first.endsWith(":")) {
            return SingleVoice.dropped(SingleVoiceDrop.PREAMBLE);
        }
        String body = first;
        int colon = first.indexOf(':');
        String tag = colon > 0 && colon <= MAX_SPEAKER_TAG_CHARS ? normalize(first.substring(0, colon)) : "";
        if (!tag.isEmpty()) {
            int idx = speakerIndex(first, sceneRoster);
            if (idx == targetIndex) {
                body = first.substring(colon + 1).strip();
                // "Okie: Bob: ..." is Bob's line with Okie's name in front: judge what is behind the tag too.
                int inner = speakerIndex(body, sceneRoster);
                if (inner >= 0) {
                    return singleVoiceOf(body, sceneRoster, targetIndex, ownerDisplayName);
                }
            } else if (idx >= 0) {
                return SingleVoice.dropped(SingleVoiceDrop.OTHER_TAG);
            } else if (META_TAGS.contains(tag)) {
                return SingleVoice.dropped(SingleVoiceDrop.PREAMBLE);
            } else if (isOwnerTag(tag, normalize(ownerDisplayName))) {
                return SingleVoice.dropped(SingleVoiceDrop.OWNER_TAG);
            } else if (NAME_SHAPED_TAG.matcher(first.substring(0, colon).strip()).matches()) {
                // A one-word capitalised tag ("Baddy:", "**Baddy:**") is another speaker's line, even
                // one absent from the scene; never voice it as the target's. Costs "Look: a cave."
                return SingleVoice.dropped(SingleVoiceDrop.NAME_TAG);
            }
        }
        if (body.isEmpty()) {
            return SingleVoice.dropped(SingleVoiceDrop.EMPTY);
        }
        // Behind the "Target: " prefix parse would no longer see a side-channel sentinel.
        if (sideChannelTail(cleanLine(body).replaceFirst("^[\"'“”‘’«]+", "")).isPresent()) {
            return SingleVoice.dropped(SingleVoiceDrop.SENTINEL);
        }
        String target = sceneRoster.get(targetIndex);
        SceneParse parse = new SoulGroupResponseValidator().parse(target + ": " + body, List.of(target), 1,
                ownerDisplayName, false);
        return parse.accepted() && !parse.lines().isEmpty()
                ? SingleVoice.kept(parse.lines().get(0).text())
                : SingleVoice.dropped(SingleVoiceDrop.INVALID);
    }

    /**
     * Strips one or more MATCHED wrapping quote pairs — {@code "…"}, {@code “…”}, {@code '…'},
     * {@code ‘…’}, {@code «…»} — from a line (1.1.223: the model quoted its dialogue, the quotes
     * were spoken, and replayed in party history so the next scene quoted too). Never strips a
     * lone leading apostrophe ({@code 'Tis}) or quotes that open and close different spans
     * ({@code "Hi," he said, "bye"}).
     */
    static String stripWrappingQuotes(String line) {
        if (line == null) {
            return "";
        }
        String s = line.strip();
        while (s.length() >= 2) {
            char open = s.charAt(0);
            char close = s.charAt(s.length() - 1);
            boolean doubles = (open == '"' || open == '“' || open == '”')
                    && (close == '"' || close == '”' || close == '“');
            boolean singles = (open == '\'' || open == '‘' || open == '’')
                    && (close == '\'' || close == '’' || close == '‘');
            boolean guillemets = open == '«' && close == '»';
            if (!doubles && !singles && !guillemets) {
                break;
            }
            String inner = s.substring(1, s.length() - 1);
            if (doubles && (inner.indexOf('"') >= 0 || inner.indexOf('“') >= 0 || inner.indexOf('”') >= 0)) {
                break;
            }
            if (singles && hasNonApostropheSingleQuote(inner)) {
                break;
            }
            if (guillemets && (inner.indexOf('«') >= 0 || inner.indexOf('»') >= 0)) {
                break;
            }
            s = inner.strip();
        }
        return s;
    }

    /** A single quote inside {@code inner} that is not a letter-flanked apostrophe ("don't"). */
    private static boolean hasNonApostropheSingleQuote(String inner) {
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c != '\'' && c != '‘' && c != '’') {
                continue;
            }
            boolean letterBefore = i > 0 && Character.isLetter(inner.charAt(i - 1));
            boolean letterAfter = i + 1 < inner.length() && Character.isLetter(inner.charAt(i + 1));
            if (!(letterBefore && letterAfter)) {
                return true;
            }
        }
        return false;
    }

    /** True when a word of the line is the owner's name or a ≥4-char abbreviation of it. */
    static boolean addressesOwner(String text, String normalizedOwner) {
        if (text == null || normalizedOwner == null || normalizedOwner.isEmpty()) {
            return false;
        }
        for (String word : text.split("[^A-Za-z0-9]+")) {
            String w = normalize(word);
            if (w.isEmpty()) {
                continue;
            }
            if (w.equals(normalizedOwner) || (w.length() >= 4 && normalizedOwner.startsWith(w))) {
                return true;
            }
        }
        return false;
    }

    /** Strips Minecraft formatting codes and control characters from one candidate line. */
    /**
     * Lenient side-channel sentinel detection (1.1.214 review). Small models decorate the token:
     * {@code ##frens}, {@code **##FRENS {…}**}, {@code ## FRENS {…}}, {@code `##FRENS …`}. An
     * exact-case {@code startsWith("##FRENS")} missed all of those, and in a SOLO roster the line
     * then fell through the untagged-prose repair path and the raw JSON body was SPOKEN (and sent
     * to TTS). Same failure for a leading list bullet ({@code - ##FRENS …}, {@code • ##FRENS …},
     * {@code > ##FRENS …}). So: strip leading {@code * # _ ` - • >} and whitespace, match
     * {@code FRENS} case-insensitively, and require the next char to be whitespace,
     * <code>{</code>, or the end of the line — {@code Frenship: …} is dialogue, not a sentinel,
     * and {@code - Frens are great} stays dialogue too (no {@code #} was ever seen).
     *
     * @return the trimmed tail after the token (trailing {@code *} / backticks stripped) when the
     *     line is a sentinel, else empty.
     */
    private static java.util.Optional<String> sideChannelTail(String line) {
        int i = 0;
        boolean sawHash = false;
        while (i < line.length()) {
            char c = line.charAt(i);
            if (c == '*' || c == '#' || c == '_' || c == '`' || c == '-' || c == '•' || c == '>'
                    || Character.isWhitespace(c)) {
                sawHash |= c == '#';
                i++;
            } else {
                break;
            }
        }
        if (!sawHash) {
            return java.util.Optional.empty(); // "Frens are great" is dialogue, not a sentinel
        }
        String token = SIDE_CHANNEL_SENTINEL.substring(2); // "FRENS"
        if (!line.regionMatches(true, i, token, 0, token.length())) {
            return java.util.Optional.empty();
        }
        int after = i + token.length();
        if (after < line.length()) {
            char c = line.charAt(after);
            if (!Character.isWhitespace(c) && c != '{') {
                return java.util.Optional.empty();
            }
        }
        String tail = line.substring(after).strip();
        int end = tail.length();
        while (end > 0) {
            char c = tail.charAt(end - 1);
            if (c == '*' || c == '`' || c == '_' || Character.isWhitespace(c)) {
                end--;
            } else {
                break;
            }
        }
        return java.util.Optional.of(tail.substring(0, end).strip());
    }

    private static String cleanLine(String line) {
        String cleaned = SECTION_SIGN_CODE.matcher(line).replaceAll("");
        StringBuilder out = new StringBuilder(cleaned.length());
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\t' || !Character.isISOControl(c)) {
                out.append(c);
            }
        }
        return out.toString().strip();
    }

    /** Same normalization contract as {@code ChatAddressing.normalizeToken}, local to keep this
     *  package free of top-level mod classes: strip non-alphanumerics, lowercase. */
    static String normalize(String token) {
        if (token == null) {
            return "";
        }
        return token.replaceAll("[^a-zA-Z0-9]", "").toLowerCase(Locale.ROOT);
    }

    /**
     * Caps one line at {@link SoulGroupTypes#MAX_LINE_CHARS}, preferring to cut at the last
     * sentence end past {@value #MIN_TRUNCATION_SENTENCE_CHARS} chars so the spoken line still
     * ends naturally; hard cut when no such boundary exists.
     */
    private static String truncateLine(String body) {
        if (body.length() <= SoulGroupTypes.MAX_LINE_CHARS) {
            return body;
        }
        String window = body.substring(0, SoulGroupTypes.MAX_LINE_CHARS);
        int cut = -1;
        for (int i = window.length() - 1; i >= MIN_TRUNCATION_SENTENCE_CHARS; i--) {
            char c = window.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '…') {
                cut = i + 1;
                break;
            }
        }
        return (cut > 0 ? window.substring(0, cut) : window).strip();
    }

    /**
     * Merges adjacent lines from one speaker into a single turn, the same way {@link #parse}
     * does for multi-speaker scenes. Needed again after the novelty filter: dropping the middle
     * line of "Jake, Bob, Jake" leaves two Jake lines side by side (finding 3, 1.1.274). Solo
     * scenes are returned unchanged, since there the line breaks are deliberate pacing
     * (1.1.197 ruling).
     */
    static List<SoulGroupTypes.SceneLine> mergeSpeakerRuns(List<SoulGroupTypes.SceneLine> lines,
                                                           boolean soloRoster) {
        if (soloRoster || lines == null || lines.size() < 2) {
            return lines;
        }
        List<SoulGroupTypes.SceneLine> merged = new ArrayList<>(lines.size());
        for (SoulGroupTypes.SceneLine line : lines) {
            int last = merged.size() - 1;
            if (last >= 0 && merged.get(last).participantIndex() == line.participantIndex()) {
                merged.set(last, new SoulGroupTypes.SceneLine(line.participantIndex(),
                        truncateLine(merged.get(last).text() + " " + line.text())));
            } else {
                merged.add(line);
            }
        }
        return merged;
    }

    private static SceneParse reject(String reason) {
        return new SceneParse(false, List.of(), SoulTypes.FailureCode.MALFORMED, reason);
    }
}

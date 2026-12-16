package net.wcfcarolina13;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Ordering checks for tests that read source files. A bare {@code indexOf(a) < indexOf(b)} passes
 * when {@code a} is missing, because -1 is less than everything. These fail and name the text.
 */
public final class SourceText {
    private SourceText() {
    }

    /** Index of {@code text} in {@code source}. Fails when it is not there. */
    public static int at(String source, String text) {
        return at(source, text, 0);
    }

    /** Index of {@code text} at or after {@code from}. Fails when it is not there. */
    public static int at(String source, String text, int from) {
        int found = source.indexOf(text, from);
        return found >= 0 ? found : fail("source text not found: " + text);
    }

    /** Both texts are there and the first {@code first} comes before the first {@code second}. */
    public static void assertBefore(String source, String first, String second) {
        assertTrue(at(source, first) < at(source, second), "expected '" + first + "' before '" + second + "'");
    }
}

package net.wcfcarolina13;

import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceTextTest {
    @Test
    void missingTextFailsOnEitherSideAndIsNamed() {
        SourceText.assertBefore("hop then write", "hop", "write");
        AssertionFailedError first = assertThrows(AssertionFailedError.class,
                () -> SourceText.assertBefore("write", "hop", "write"));
        assertTrue(first.getMessage().contains("hop"), first.getMessage());
        assertThrows(AssertionFailedError.class, () -> SourceText.assertBefore("hop", "hop", "write"));
        assertThrows(AssertionFailedError.class, () -> SourceText.assertBefore("write hop", "hop", "write"));
        assertEquals(4, SourceText.at("hop hop", "hop", 1));
        assertThrows(AssertionFailedError.class, () -> SourceText.at("hop", "hop", 1));
    }
}

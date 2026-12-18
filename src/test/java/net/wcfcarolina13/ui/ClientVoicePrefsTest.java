package net.wcfcarolina13.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A LAN guest's "mute Soul Chat voices" choice lives in its own client file because
 * settings.json5 saves are skipped while connected to someone else's server.
 */
class ClientVoicePrefsTest {

    @TempDir
    Path dir;

    @AfterEach
    void reset() {
        ClientVoicePrefs.useFileForTests(null);
    }

    @Test
    void missingFileMeansVoicesPlay() {
        ClientVoicePrefs.useFileForTests(dir.resolve("frens").resolve(ClientVoicePrefs.FILE_NAME));
        assertFalse(ClientVoicePrefs.isSoulVoiceMuted());
    }

    @Test
    void muteIsSavedAndReadBackAfterARestart() throws Exception {
        Path file = dir.resolve("frens").resolve(ClientVoicePrefs.FILE_NAME);
        ClientVoicePrefs.useFileForTests(file);
        assertTrue(ClientVoicePrefs.setSoulVoiceMuted(true));
        assertTrue(Files.isRegularFile(file), "parent folder is created");

        ClientVoicePrefs.useFileForTests(file); // forget the cached value, as a new launch would
        assertTrue(ClientVoicePrefs.isSoulVoiceMuted());

        ClientVoicePrefs.setSoulVoiceMuted(false);
        ClientVoicePrefs.useFileForTests(file);
        assertFalse(ClientVoicePrefs.isSoulVoiceMuted());
    }

    @Test
    void damagedOrOddFilesFallBackToVoicesOn() {
        assertFalse(ClientVoicePrefs.parseMuteSoulVoices("{not json"));
        assertFalse(ClientVoicePrefs.parseMuteSoulVoices("[]"));
        assertFalse(ClientVoicePrefs.parseMuteSoulVoices("{\"muteSoulVoices\":\"yes\"}"));
        assertFalse(ClientVoicePrefs.parseMuteSoulVoices(""));
        assertTrue(ClientVoicePrefs.parseMuteSoulVoices(ClientVoicePrefs.serialize(true)));
    }
}

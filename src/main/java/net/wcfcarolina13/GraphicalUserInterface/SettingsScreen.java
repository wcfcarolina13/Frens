package net.wcfcarolina13.GraphicalUserInterface;

/** A screen that shows shared settings and has to follow what the server says they are. */
public interface SettingsScreen {
    /** The server's settings came in and are in {@code Frens.CONFIG}. No save of this player is still unanswered. */
    void onSettingsSynced();
}

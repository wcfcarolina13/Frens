package net.wcfcarolina13.GameAI.services;

/**
 * Decides which of the two server-side UseEntityCallback calls of one right-click Frens acts on.
 * <p>
 * A vanilla client sends two packets for one right-click on an entity whose client-side
 * {@code interactAt} is not accepted (a player-shaped bot never accepts it): INTERACT_AT, then
 * INTERACT. Fabric fires {@code UseEntityCallback} on the server for both, with a hit result for
 * INTERACT_AT and {@code null} for INTERACT, both with the same hand. Acting on both fed a bot
 * twice and showed two precious-food prompts (#120). Frens acts on the INTERACT call only; it
 * always arrives, since the client sends it whenever the INTERACT_AT copy was not accepted
 * client-side, and Frens returns PASS on the client.
 */
public final class UseEntityPacketPolicy {

    private UseEntityPacketPolicy() {
    }

    /** True when this callback is the INTERACT_AT copy of a click (it carries a hit result) and should PASS. */
    public static boolean isInteractAtCopy(boolean hasHitResult) {
        return hasHitResult;
    }
}

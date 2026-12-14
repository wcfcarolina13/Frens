package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/**
 * Server -> Client: reports the server-authoritative listening-key target so the HUD marker
 * shows exactly which fren will hear the next unaddressed chat line.
 */
public record ListeningTargetPayload(boolean active, String botName, String reason) implements CustomPayload {

    public static final CustomPayload.Id<ListeningTargetPayload> ID =
            new CustomPayload.Id<>(Identifier.of("frens", "listening_target"));

    private static final PacketCodec<PacketByteBuf, String> NAME_CODEC = new StringCodec(64);
    private static final PacketCodec<PacketByteBuf, String> REASON_CODEC = new StringCodec(24);

    public ListeningTargetPayload {
        botName = botName == null ? "" : botName;
        reason = reason == null ? "" : reason;
    }

    public static final PacketCodec<PacketByteBuf, ListeningTargetPayload> CODEC = new PacketCodec<>() {
        @Override
        public void encode(PacketByteBuf buf, ListeningTargetPayload value) {
            boolean active = value != null && value.active();
            buf.writeBoolean(active);
            NAME_CODEC.encode(buf, value == null ? "" : value.botName());
            REASON_CODEC.encode(buf, value == null ? "" : value.reason());
        }

        @Override
        public ListeningTargetPayload decode(PacketByteBuf buf) {
            boolean active = buf.readBoolean();
            String botName = NAME_CODEC.decode(buf);
            String reason = REASON_CODEC.decode(buf);
            return new ListeningTargetPayload(active, botName, reason);
        }
    };

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}

package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/** Client -> Server: reports whether the player's listening key is currently active. */
public record ListeningStatePayload(boolean active) implements CustomPayload {

    public static final CustomPayload.Id<ListeningStatePayload> ID =
            new CustomPayload.Id<>(Identifier.of("frens", "listening_state"));

    public static final PacketCodec<PacketByteBuf, ListeningStatePayload> CODEC = PacketCodec.of(
            (value, buf) -> buf.writeBoolean(value != null && value.active()),
            buf -> new ListeningStatePayload(buf.readBoolean())
    );

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}

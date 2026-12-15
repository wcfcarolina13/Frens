package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/** Client -> Server: request the per-mob attack filter state and catalog for one named bot. */
public record RequestMobAttackFilterPayload(String botName) implements CustomPayload {
    public static final Identifier ID_IDENTIFIER = Identifier.of("frens", "request_mob_attack_filter");
    public static final CustomPayload.Id<RequestMobAttackFilterPayload> ID = new CustomPayload.Id<>(ID_IDENTIFIER);

    public static final PacketCodec<PacketByteBuf, RequestMobAttackFilterPayload> CODEC =
            PacketCodec.tuple(new StringCodec(256), RequestMobAttackFilterPayload::botName, RequestMobAttackFilterPayload::new);

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}

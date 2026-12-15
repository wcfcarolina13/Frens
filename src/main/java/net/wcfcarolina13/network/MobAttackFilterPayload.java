package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/** Server -> Client: current per-mob attack filter state and catalog for one bot (JSON). */
public record MobAttackFilterPayload(String json) implements CustomPayload {
    public static final Identifier ID_IDENTIFIER = Identifier.of("frens", "mob_attack_filter");
    public static final CustomPayload.Id<MobAttackFilterPayload> ID = new CustomPayload.Id<>(ID_IDENTIFIER);

    public static final PacketCodec<PacketByteBuf, MobAttackFilterPayload> CODEC =
            PacketCodec.tuple(new StringCodec(32767), MobAttackFilterPayload::json, MobAttackFilterPayload::new);

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}

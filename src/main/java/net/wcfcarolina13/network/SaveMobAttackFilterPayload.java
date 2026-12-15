package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/** Client -> Server: save the per-mob attack filter list for one bot (JSON). */
public record SaveMobAttackFilterPayload(String configJson) implements CustomPayload {
    public static final Identifier ID_IDENTIFIER = Identifier.of("frens", "save_mob_attack_filter");
    public static final CustomPayload.Id<SaveMobAttackFilterPayload> ID = new CustomPayload.Id<>(ID_IDENTIFIER);

    public static final PacketCodec<PacketByteBuf, SaveMobAttackFilterPayload> CODEC =
            PacketCodec.tuple(new StringCodec(32767), SaveMobAttackFilterPayload::configJson, SaveMobAttackFilterPayload::new);

    @Override
    public Id<? extends CustomPayload> getId() {
        return ID;
    }
}

package net.wcfcarolina13.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

/**
 * Client -> Server: query or set the per-world "Guest bots (LAN / non-op)" admin toggle.
 *
 * <p>A negative {@code value} is a query. {@code 0} sets it off, {@code 1} sets it on; only
 * operators or the host may set it (same gate as {@link AdminSpawnWoodcutPayload}). The server
 * always answers with an {@link AdminLanGuestBotsStatePayload}.
 */
public record AdminLanGuestBotsPayload(int value) implements CustomPayload {
    public static final Identifier ID_IDENTIFIER = Identifier.of("frens", "admin_lan_guest_bots");
    public static final CustomPayload.Id<AdminLanGuestBotsPayload> ID = new CustomPayload.Id<>(ID_IDENTIFIER);

    public static final PacketCodec<PacketByteBuf, Integer> INT_CODEC = new PacketCodec<>() {
        @Override public void encode(PacketByteBuf buf, Integer value) { buf.writeInt(value != null ? value : -1); }
        @Override public Integer decode(PacketByteBuf buf) { return buf.readInt(); }
    };

    public static final PacketCodec<PacketByteBuf, AdminLanGuestBotsPayload> CODEC =
            PacketCodec.tuple(INT_CODEC, AdminLanGuestBotsPayload::valueBoxed,
                    v -> new AdminLanGuestBotsPayload(v != null ? v : -1));

    private Integer valueBoxed() { return value; }

    @Override public Id<? extends CustomPayload> getId() { return ID; }
}

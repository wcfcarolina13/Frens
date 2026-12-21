package net.wcfcarolina13.Commands;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.command.CommandSource;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.wcfcarolina13.Frens;
import net.wcfcarolina13.GameAI.services.idmove.FrenIdMoveService;

/** {@code /bot admin ...}: operators, the host and the console only. */
final class BotAdminCommands {

    private BotAdminCommands() {}

    static ArgumentBuilder<ServerCommandSource, ?> build() {
        return CommandManager.literal("admin")
                .requires(Frens::isServerAdmin)
                .then(CommandManager.literal("move_id")
                        .then(fren().executes(c -> FrenIdMoveService.move(c.getSource(), name(c), false))
                                .then(CommandManager.literal("confirm")
                                        .executes(c -> FrenIdMoveService.move(c.getSource(), name(c), true)))))
                .then(CommandManager.literal("move_id_undo")
                        .then(fren().executes(c -> FrenIdMoveService.undo(c.getSource(), name(c), false))
                                .then(CommandManager.literal("confirm")
                                        .executes(c -> FrenIdMoveService.undo(c.getSource(), name(c), true)))))
                .then(CommandManager.literal("move_id_cancel")
                        .then(fren().executes(c -> FrenIdMoveService.cancel(c.getSource(), name(c)))));
    }

    private static RequiredArgumentBuilder<ServerCommandSource, String> fren() {
        return CommandManager.argument("fren", StringArgumentType.string())
                .suggests((c, builder) -> CommandSource.suggestMatching(Frens.CONFIG.getBotGameProfile().keySet(), builder));
    }

    private static String name(CommandContext<ServerCommandSource> context) {
        return StringArgumentType.getString(context, "fren").trim();
    }
}

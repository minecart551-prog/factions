package io.icker.factions.command;

import java.util.Optional;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.icker.factions.api.persistents.User;
import io.icker.factions.util.Command;
import io.icker.factions.util.Message;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;

public class LastSeenCommand implements Command {
    private void show(CommandContext<ServerCommandSource> context, User target, String name)
            throws CommandSyntaxException {
        ServerCommandSource source = context.getSource();
        ServerPlayerEntity player = source.getPlayerOrThrow();

        long now = System.currentTimeMillis();
        long daysAgo = (now - target.lastSeen) / (1000L * 60 * 60 * 24);
        double multiplier = target.getActivityMultiplier();

        new Message("%s was last seen %d days ago (activity multiplier: %.0f%%)",
                name, daysAgo, multiplier * 100).send(player, false);
    }

    private int any(CommandContext<ServerCommandSource> context) throws CommandSyntaxException {
        ServerCommandSource source = context.getSource();
        ServerPlayerEntity player = source.getPlayerOrThrow();

        String name = StringArgumentType.getString(context, "player");

        User target;
        Optional<GameProfile> profile;
        if ((profile = source.getServer().getUserCache().findByName(name)).isPresent()) {
            target = User.get(profile.get().getId());
        } else {
            target = User.get(java.util.UUID.fromString(name));
        }

        show(context, target, name);
        return 1;
    }

    public LiteralCommandNode<ServerCommandSource> getNode() {
        return CommandManager.literal("lastSeen")
                .then(CommandManager.argument("player", StringArgumentType.string())
                        .suggests(Command.Suggests.allPlayers()).executes(this::any))
                .build();
    }
}

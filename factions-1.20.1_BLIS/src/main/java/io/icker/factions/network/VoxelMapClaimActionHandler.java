package io.icker.factions.network;

import io.icker.factions.api.persistents.Claim;
import io.icker.factions.api.persistents.Faction;
import io.icker.factions.api.persistents.User;
import io.icker.factions.util.Command;
import io.icker.factions.util.Message;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.packet.c2s.play.CustomPayloadC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Receives claim operations from the VoxelMap full screen map (channel
 * {@code voxelmap:faction_claim_action}). Requests carry the chunks to affect
 * and the action to perform, and are applied with the same rules as the
 * {@code /factions claim ...} commands: rank and permissions checks, power and
 * cooldown checks, faction ownership. The whole request is validated before it
 * is applied, so either every chunk changes or none does.
 *
 * <p>The result is reflected through the normal claim sync channel
 * ({@code voxelmap:faction_claims}), which is broadcast whenever claims change,
 * plus a confirmation line is shown to the faction like the commands do.
 */
public final class VoxelMapClaimActionHandler {

    public static final Identifier ACTION_CHANNEL = new Identifier("voxelmap", "faction_action");
    public static final Identifier RESULT_CHANNEL = new Identifier("voxelmap", "faction_action_result");

    private VoxelMapClaimActionHandler() {}

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(ACTION_CHANNEL, (server, player, handler, buf, responseSender) -> {
            String action = buf.readString(32);
            int count = buf.readVarInt();
            List<int[]> chunks = new ArrayList<>(Math.min(count, 4096));
            for (int i = 0; i < Math.min(count, 4096); i++) {
                chunks.add(new int[]{buf.readInt(), buf.readInt()});
            }
            String level = action.equals("access") ? buf.readString(32) : "";

            server.execute(() -> handle(player, action, chunks, level));
        });
    }

    private static void handle(ServerPlayerEntity player, String action, List<int[]> chunks, String level) {
        if (chunks.isEmpty()) {
            fail(player, "No chunks selected");
            return;
        }
        if (chunks.size() > 4096) {
            fail(player, "Too many chunks selected");
            return;
        }

        User user = Command.getUser(player);
        if (!user.isInFaction()) {
            fail(player, "You are not in a faction");
            return;
        }

        Faction faction = user.getFaction();
        if (faction == null) {
            fail(player, "You are not in a faction");
            return;
        }

        String dimension = ((ServerWorld) player.getWorld()).getRegistryKey().getValue().toString();

        switch (action) {
            case "claim" -> claim(player, user, faction, dimension, chunks);
            case "unclaim" -> unclaim(player, user, faction, dimension, chunks);
            case "access" -> access(player, user, faction, dimension, chunks, level);
            default -> fail(player, "Unknown action");
        }
    }

    private static void claim(ServerPlayerEntity player, User user, Faction faction, String dimension,
            List<int[]> chunks) {
        if (!Command.Requires.isCommander().test(player.getCommandSource())) {
            fail(player, "Claiming is not available to you");
            return;
        }
        if (!Command.Requires.hasPerms("factions.claim.add", 0).test(player.getCommandSource())) {
            fail(player, "You do not have permission to claim chunks");
            return;
        }

        // sort the selection: claim wilderness and silently skip our own claims;
        // foreign claims veto the whole action
        java.util.List<int[]> claimable = new ArrayList<>();
        int ownClaimed = 0;
        int foreignClaimed = 0;
        for (int[] chunk : chunks) {
            Claim existing = Claim.get(chunk[0], chunk[1], dimension);
            if (existing != null) {
                if (existing.getFaction().getID() == faction.getID()) {
                    ownClaimed++;
                } else {
                    foreignClaimed++;
                }
                continue;
            }
            claimable.add(chunk);
        }
        if (foreignClaimed > 0) {
            fail(player, "Another faction already owns chunk in the selection");
            return;
        }
        if (claimable.isEmpty()) {
            fail(player, "Your faction already owns these chunks");
            return;
        }

        long remaining = getRemainingUnclaimCooldown(faction);
        if (remaining > 0) {
            fail(player, "Your faction cannot claim chunks for another %ds", remaining / 1000 + 1);
            return;
        }

        int requiredPower = (faction.getClaims().size() + claimable.size())
                * io.icker.factions.FactionsMod.CONFIG.POWER.CLAIM_WEIGHT;
        int currentPower = faction.getPower();
        if (currentPower < requiredPower) {
            fail(player, "Not enough faction power to claim chunks");
            return;
        }

        for (int[] chunk : claimable) {
            faction.addClaim(chunk[0], chunk[1], dimension);
        }

        if (claimable.size() == 1) {
            int[] c = claimable.get(0);
            new Message("Chunk (%d, %d) claimed by %s", c[0], c[1], player.getName().getString()).send(faction);
            succeed(player, "Claimed chunk (%d, %d)", c[0], c[1]);
        } else {
            new Message("%d chunks claimed by %s", claimable.size(), player.getName().getString()).send(faction);
            succeed(player, "Claimed %d chunks", claimable.size());
        }
    }

    private static void unclaim(ServerPlayerEntity player, User user, Faction faction, String dimension,
            List<int[]> chunks) {
        if (!Command.Requires.isLeader().test(player.getCommandSource())) {
            fail(player, "Unclaiming is not available to you");
            return;
        }
        if (!Command.Requires.hasPerms("factions.claim.remove", 0).test(player.getCommandSource())) {
            fail(player, "You do not have permission to unclaim chunks");
            return;
        }

        List<Claim> toRemove = new ArrayList<>();
        for (int[] chunk : chunks) {
            Claim existing = Claim.get(chunk[0], chunk[1], dimension);
            if (existing != null && (user.bypass || existing.getFaction().getID() == faction.getID())) {
                toRemove.add(existing);
            }
        }
        if (toRemove.isEmpty()) {
            fail(player, "No claim owned by your faction in the selection");
            return;
        }

        faction.lastUnclaimTime = System.currentTimeMillis();
        for (Claim claim : toRemove) {
            claim.remove();
        }

        if (toRemove.size() == 1) {
            Claim c = toRemove.get(0);
            new Message("Claim (%d, %d) removed by %s", c.x, c.z, player.getName().getString()).send(faction);
            succeed(player, "Removed claim (%d, %d)", c.x, c.z);
        } else {
            new Message("%d chunks unclaimed by %s", toRemove.size(), player.getName().getString()).send(faction);
            succeed(player, "Removed %d claims", toRemove.size());
        }
    }

    private static void access(ServerPlayerEntity player, User user, Faction faction, String dimension,
            List<int[]> chunks, String level) {
        if (!Command.Requires.hasPerms("factions.claim.access", 0).test(player.getCommandSource())) {
            fail(player, "You do not have permission to change claim access");
            return;
        }

        User.Rank target;
        try {
            target = User.Rank.valueOf(level.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            fail(player, "Unknown access level");
            return;
        }
        if (target == User.Rank.GUEST) {
            fail(player, "Guest is not a supported access level");
            return;
        }
        if (target.ordinal() < user.rank.ordinal()) {
            fail(player, "Cannot increase access level to higher then your rank");
            return;
        }

        List<Claim> toChange = new ArrayList<>();
        for (int[] chunk : chunks) {
            Claim existing = Claim.get(chunk[0], chunk[1], dimension);
            if (existing != null && (user.bypass || existing.getFaction().getID() == faction.getID())) {
                toChange.add(existing);
            }
        }
        if (toChange.isEmpty()) {
            fail(player, "No claim owned by your faction in the selection");
            return;
        }

        for (Claim claim : toChange) {
            claim.accessLevel = target;
        }

        if (toChange.size() == 1) {
            Claim c = toChange.get(0);
            new Message("Claim (%d, %d) changed to level %s by %s", c.x, c.z, target.toString(),
                    player.getName().getString()).send(faction);
            succeed(player, "Claim access level set to %s", target.toString());
        } else {
            new Message("%d chunks changed to level %s by %s", toChange.size(), target.toString(),
                    player.getName().getString()).send(faction);
            succeed(player, "Access level set to %s for %d claims", target.toString(), toChange.size());
        }
    }

    private static long getRemainingUnclaimCooldown(Faction faction) {
        int cooldownSeconds = io.icker.factions.FactionsMod.CONFIG.POWER.UNCLAIM_COOLDOWN_SECONDS;
        if (cooldownSeconds <= 0 || faction.lastUnclaimTime == 0) return 0;
        long remaining = (cooldownSeconds * 1000L) - (System.currentTimeMillis() - faction.lastUnclaimTime);
        return Math.max(0, remaining);
    }

    private static void succeed(ServerPlayerEntity player, String format, Object... args) {
        // rebuild the snapshot now so the claimant's map refreshes without waiting for the next tick
        ClaimNetworkHandler.sendClaims(player);
        PacketByteBuf buf = new PacketByteBuf(io.netty.buffer.Unpooled.buffer());
        buf.writeBoolean(true);
        buf.writeString(String.format(format, args));
        ServerPlayNetworking.send(player, RESULT_CHANNEL, buf);
    }

    private static void fail(ServerPlayerEntity player, String format, Object... args) {
        PacketByteBuf buf = new PacketByteBuf(io.netty.buffer.Unpooled.buffer());
        buf.writeBoolean(false);
        buf.writeString(String.format(format, args));
        ServerPlayNetworking.send(player, RESULT_CHANNEL, buf);
    }
}

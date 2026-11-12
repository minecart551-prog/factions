package io.icker.factions.network;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.icker.factions.api.persistents.Claim;
import io.icker.factions.api.persistents.Faction;
import io.icker.factions.api.persistents.User;
import io.icker.factions.api.persistents.Home;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.util.Formatting;

/**
 * Snapshot of every faction's claims and homes, sent to clients so map mods
 * (e.g. VoxelMap) can draw faction areas on their full screen map.
 *
 * <p>Layout of the root NBT:
 * <pre>
 * {
 *   "localFaction": String,           // the viewing player's faction name, "" when factionless
 *   "factions": [
 *     {
 *       "name": String,
 *       "description": String,
 *       "power": int, "members": int,
 *       "color": int (0xRRGGBB, -1 when the faction has no color),
 *       "homeLevel": String, "homeX": double, "homeZ": double   // absent when no home
 *       "claims": [
 *         { "level": String, "chunkX": int[], "chunkZ": int[], "accessLevel": int[] }  // one entry per dimension, same length/order
 *       ]
 *     }
 *   ]
 * }
 * </pre>
 */
public class ClaimSyncPacket {
    /** Snapshot for a specific viewer, including which faction they belong to. */
    public static NbtCompound build(net.minecraft.server.network.ServerPlayerEntity player) {
        io.icker.factions.api.persistents.User user = io.icker.factions.util.Command.getUser(player);
        Faction localFaction = user == null ? null : user.getFaction();
        return build(localFaction == null ? "" : localFaction.getID().toString());
    }

    public static NbtCompound build() {
        return build("");
    }

    public static NbtCompound build(String localFactionId) {
        NbtList factionList = new NbtList();
        for (Faction faction : Faction.all()) {
            Home home = faction.getHome();

            Map<String, List<Claim>> claimsByLevel = new HashMap<>();
            for (Claim claim : faction.getClaims()) {
                if (claim == null || claim.level == null) continue;
                claimsByLevel.computeIfAbsent(claim.level, level -> new ArrayList<>()).add(claim);
            }

            if (home == null && claimsByLevel.isEmpty()) continue;

            NbtCompound factionTag = new NbtCompound();

            factionTag.putString("id", faction.getID().toString());

            String name = faction.getName();
            factionTag.putString("name", name != null ? name : "???");

            String description = faction.getDescription();
            factionTag.putString("description", description != null ? description : "");

            factionTag.putInt("power", faction.getPower());
            factionTag.putInt("members", faction.getUsers().size());

            Formatting color = faction.getColor();
            Integer rgb = color != null ? color.getColorValue() : null;
            factionTag.putInt("color", rgb != null ? rgb : -1);

            if (home != null && home.level != null) {
                factionTag.putString("homeLevel", home.level);
                factionTag.putDouble("homeX", home.x);
                factionTag.putDouble("homeZ", home.z);
            }

            NbtList levelList = new NbtList();
            for (Map.Entry<String, List<Claim>> entry : claimsByLevel.entrySet()) {
                List<Claim> claims = entry.getValue();
                int[] xs = new int[claims.size()];
                int[] zs = new int[claims.size()];
                int[] accessLevels = new int[claims.size()];
                for (int i = 0; i < claims.size(); i++) {
                    xs[i] = claims.get(i).x;
                    zs[i] = claims.get(i).z;
                    accessLevels[i] = claims.get(i).accessLevel == null ? User.Rank.MEMBER.ordinal() : claims.get(i).accessLevel.ordinal();
                }

                NbtCompound levelTag = new NbtCompound();
                levelTag.putString("level", entry.getKey());
                levelTag.putIntArray("chunkX", xs);
                levelTag.putIntArray("chunkZ", zs);
                levelTag.putIntArray("accessLevel", accessLevels);
                levelList.add(levelTag);
            }
            factionTag.put("claims", levelList);

            factionList.add(factionTag);
        }

        NbtCompound root = new NbtCompound();
        root.putString("localFaction", localFactionId != null ? localFactionId : "");
        root.put("factions", factionList);
        return root;
    }
}

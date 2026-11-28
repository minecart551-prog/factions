package io.icker.factions.core;

import io.icker.factions.FactionsMod;
import io.icker.factions.api.events.PlayerEvents;
import io.icker.factions.api.events.ClaimEvents;
import io.icker.factions.api.events.FactionEvents;
import io.icker.factions.api.persistents.Claim;
import io.icker.factions.api.persistents.Faction;
import io.icker.factions.api.persistents.Relationship;
import io.icker.factions.api.persistents.Relationship.Permissions;
import io.icker.factions.api.persistents.User;
import io.icker.factions.api.persistents.BlacklistedDimension;
import io.icker.factions.config.BreakPenaltyConfig;
import io.icker.factions.core.InteractionsUtil.InteractionsUtilActions;
import io.icker.factions.mixin.BucketItemAccessor;
import io.icker.factions.mixin.ItemInvoker;
import io.icker.factions.util.Message;

import java.util.HashMap;
import java.util.UUID;

import net.minecraft.registry.Registries;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.fluid.Fluid;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.BlockItem;
import net.minecraft.item.BucketItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
//import net.minecraft.world.BlockView;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.RaycastContext.FluidHandling;
//import net.minecraft.world.explosion.Explosion;
import net.minecraft.world.World;

public class InteractionManager {
    public static boolean DEBUG_PERMISSIONS = false;

    private static final long ATTACK_NOTIFY_COOLDOWN_MS = 30_000L;
    private static final HashMap<UUID, Long> attackNotifyCooldown = new HashMap<>();

    public static void register() {
        PlayerBlockBreakEvents.BEFORE.register(InteractionManager::onBreakBlock);
        // PlayerEvents.EXPLODE_BLOCK.register(InteractionManager::onExplodeBlock);
        // PlayerEvents.EXPLODE_DAMAGE.register(InteractionManager::onExplodeDamage);
        UseBlockCallback.EVENT.register(InteractionManager::onUseBlock);
        UseItemCallback.EVENT.register(InteractionManager::onUseBucket);
        AttackEntityCallback.EVENT.register(InteractionManager::onAttackEntity);
        PlayerEvents.IS_INVULNERABLE.register(InteractionManager::isInvulnerableTo);
        PlayerEvents.USE_ENTITY.register(InteractionManager::onUseEntity);
        PlayerEvents.USE_INVENTORY.register(InteractionManager::onUseInventory);
        PlayerEvents.PLACE_BLOCK.register(InteractionManager::onPlaceBlock);
        
        // Register dimension cleanup listeners
        ClaimEvents.REMOVE.register(InteractionManager::onClaimRemove);
        FactionEvents.DISBAND.register(InteractionManager::onFactionDisband);
    }
    
    /**
     * When a claim is removed, subtract it from any overlapping blacklisted dimensions
     * instead of deleting the entire region. This preserves the rest of the shape.
     * Uses the same box subtraction logic as the client-side delete tool.
     */
    private static void onClaimRemove(int chunkX, int chunkZ, String level, Faction faction) {
        if (faction == null) return;
        
        // Process both blacklist and whitelist
        boolean changed = subtractClaimFromList(faction, faction.dimensionBlacklist, level, chunkX, chunkZ, false);
        boolean whitelistChanged = subtractClaimFromList(faction, faction.dimensionWhitelist, level, chunkX, chunkZ, true);
        
        if (changed || whitelistChanged) {
            Faction.save();
            io.icker.factions.network.DimensionNetworkHandler.broadcastDimensionsToFaction(faction);
        }
    }
    
    /**
     * Subtract a claim chunk from a dimension list (blacklist or whitelist)
     */
    private static boolean subtractClaimFromList(Faction faction, java.util.List<BlacklistedDimension> list, 
                                                  String level, int chunkX, int chunkZ, boolean isWhitelist) {
        // Load from JSON
        if (!isWhitelist) faction.loadDimensionBlacklistFromJson();
        else faction.loadDimensionWhitelistFromJson();
        
        if (list.isEmpty()) return false;
        
        int claimMinX = chunkX * 16;
        int claimMaxX = (chunkX + 1) * 16 - 1;
        int claimMinZ = chunkZ * 16;
        int claimMaxZ = (chunkZ + 1) * 16 - 1;
        
        java.util.List<BlacklistedDimension> updatedList = new java.util.ArrayList<>();
        boolean changed = false;
        
        for (BlacklistedDimension dim : list) {
            if (!dim.world.equals(level)) {
                updatedList.add(dim);
                continue;
            }
            if (dim.minX <= claimMaxX && dim.maxX >= claimMinX && dim.minZ <= claimMaxZ && dim.maxZ >= claimMinZ) {
                updatedList.addAll(subtractBlacklistedClaim(dim, claimMinX, claimMaxX, claimMinZ, claimMaxZ));
                changed = true;
            } else {
                updatedList.add(dim);
            }
        }
        
        if (changed) {
            list.clear();
            list.addAll(updatedList);
            // Use forceClear=true when list is empty to override the save guard
            // that prevents saving empty lists. Without this, carved-away regions
            // would persist in JSON and be reloaded by ensureDimensionDataLoaded().
            if (isWhitelist) faction.saveDimensionWhitelistToJson(list.isEmpty());
            else faction.saveDimensionBlacklistToJson(list.isEmpty());
        }
        return changed;
    }
    
    /**
     * Subtract a claim chunk from a blacklisted dimension, splitting it into
     * up to 4 sub-regions (left, right, front, back).
     * Y-axis is unaffected since claims cover full height.
     */
    private static java.util.List<BlacklistedDimension> subtractBlacklistedClaim(
            BlacklistedDimension dim, int claimMinX, int claimMaxX, int claimMinZ, int claimMaxZ) {
        java.util.List<BlacklistedDimension> result = new java.util.ArrayList<>();
        
        // Left box (x: dim.minX to claimMinX-1)
        if (dim.minX < claimMinX) {
            result.add(new BlacklistedDimension(
                dim.world,
                dim.minX, dim.minY, dim.minZ,
                claimMinX - 1, dim.maxY, dim.maxZ,
                dim.name
            ));
        }
        
        // Right box (x: claimMaxX+1 to dim.maxX)
        if (dim.maxX > claimMaxX) {
            result.add(new BlacklistedDimension(
                dim.world,
                claimMaxX + 1, dim.minY, dim.minZ,
                dim.maxX, dim.maxY, dim.maxZ,
                dim.name
            ));
        }
        
        // Front box (z: dim.minZ to claimMinZ-1, x: clamped to claim chunk x-range)
        if (dim.minZ < claimMinZ) {
            result.add(new BlacklistedDimension(
                dim.world,
                Math.max(dim.minX, claimMinX), dim.minY, dim.minZ,
                Math.min(dim.maxX, claimMaxX), dim.maxY, claimMinZ - 1,
                dim.name
            ));
        }
        
        // Back box (z: claimMaxZ+1 to dim.maxZ, x: clamped to claim chunk x-range)
        if (dim.maxZ > claimMaxZ) {
            result.add(new BlacklistedDimension(
                dim.world,
                Math.max(dim.minX, claimMinX), dim.minY, claimMaxZ + 1,
                Math.min(dim.maxX, claimMaxX), dim.maxY, dim.maxZ,
                dim.name
            ));
        }
        
        return result;
    }
    
    /**
     * When a faction is disbanded, clear all its blacklisted and whitelisted dimensions
     */
    private static void onFactionDisband(Faction faction) {
        if (faction == null) return;
        
        faction.loadDimensionBlacklistFromJson();
        faction.loadDimensionWhitelistFromJson();
        
        if (!faction.dimensionBlacklist.isEmpty()) faction.dimensionBlacklist.clear();
        if (!faction.dimensionWhitelist.isEmpty()) faction.dimensionWhitelist.clear();
        
        Faction.save();
        io.icker.factions.network.DimensionNetworkHandler.broadcastDimensionsToFaction(faction);
    }

    private static boolean onBreakBlock(World world, PlayerEntity player, BlockPos pos,
            BlockState state, BlockEntity blockEntity) {
        if (world.isClient()) return true;
        String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
        if (isBlockExempt(blockId)) return true;
        
        // Check if block is in a blacklisted dimension
        if (isDimensionBlacklisted(player, pos, world)) {
            InteractionsUtil.warn(player, InteractionsUtilActions.BREAK_BLOCKS);
            applyBreakPenalty(player, pos, world, false);
            return false;
        }

        // Check if block is blacklisted by the claiming faction
        if (isBlockBlacklisted(player, pos, world, blockId)) {
            InteractionsUtil.warn(player, InteractionsUtilActions.BREAK_BLOCKS);
            applyBreakPenalty(player, pos, world, false);
            return false;
        }

        boolean result =
                checkPermissions(player, pos, world, Permissions.BREAK_BLOCKS) == ActionResult.FAIL;
        if (result) {
            InteractionsUtil.warn(player, InteractionsUtilActions.BREAK_BLOCKS);
            applyBreakPenalty(player, pos, world, true);
        }
        return !result;
    }

    /**
     * True only when the block is inside another faction's claim and the player
     * fails the BREAK_BLOCKS permission check. Own-faction, wilderness, and bypass
     * are not penalized. Blacklist denials pass requirePermissionFail=false.
     */
    public static boolean shouldApplyBreakPenalty(PlayerEntity player, BlockPos pos, World world) {
        return shouldApplyBreakPenalty(player, pos, world, true);
    }

    private static boolean shouldApplyBreakPenalty(PlayerEntity player, BlockPos pos, World world,
            boolean requirePermissionFail) {
        if (world.isClient() || !FactionsMod.CONFIG.CLAIM_PROTECTION) return false;
        if (FactionsMod.CONFIG.BREAK_PENALTY == null || !FactionsMod.CONFIG.BREAK_PENALTY.ENABLED)
            return false;
        if (player.isCreative()) return false;

        User user = User.get(player.getUuid());
        if (user.bypass) return false;

        String dimension = world.getRegistryKey().getValue().toString();
        Claim claim = Claim.get(world.getChunk(pos).getPos().x, world.getChunk(pos).getPos().z, dimension);
        if (claim == null) return false;

        Faction claimFaction = claim.getFaction();
        if (claimFaction == null) return false;

        // Only another faction (or factionless) is penalized
        if (user.isInFaction()) {
            Faction userFaction = user.getFaction();
            if (userFaction != null && userFaction.getID().equals(claimFaction.getID())) {
                return false;
            }
        }

        if (!requirePermissionFail) return true;

        return checkPermissions(player, pos, world, Permissions.BREAK_BLOCKS) == ActionResult.FAIL;
    }

    private static void applyBreakPenalty(PlayerEntity player, BlockPos pos, World world,
            boolean requirePermissionFail) {
        if (!shouldApplyBreakPenalty(player, pos, world, requirePermissionFail)) return;

        var penalty = FactionsMod.CONFIG.BREAK_PENALTY;

        // Wealth transfer: claim owner loses up to cost; breaker's faction gains if any
        String dimension = world.getRegistryKey().getValue().toString();
        ChunkPos chunkPosition = world.getChunk(pos).getPos();
        Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
        Faction claimFaction = claim != null ? claim.getFaction() : null;
        User breaker = User.get(player.getUuid());
        Faction attackerFaction = breaker != null && breaker.isInFaction() ? breaker.getFaction() : null;
        if (claimFaction != null && attackerFaction != null && !attackerFaction.getID().equals(claimFaction.getID())) {
            claimFaction.recordRaider(attackerFaction.getID());
            claimFaction.recordRaid(claim.getKey());
        }
        double charged = 0;
        double earned = 0;
        if (penalty.BANK_COST_PER_BLOCK > 0 && claimFaction != null) {
            double available = claimFaction.getWealthPower();
            charged = Math.min(penalty.BANK_COST_PER_BLOCK, Math.max(0, available));
            if (charged > 0) {
                claimFaction.spendWealthPower(charged);
                if (attackerFaction != null && !attackerFaction.getID().equals(claimFaction.getID())) {
                    attackerFaction.addWealthPower(charged);
                    earned = charged;
                }
            }
        }

        // Damage to the offending player
        double damage = penalty.DAMAGE_MODE == BreakPenaltyConfig.DamageMode.ARMOR_BYPASS
                ? penalty.ARMOR_BYPASS_DAMAGE
                : penalty.NORMAL_DAMAGE;
        boolean damaged = false;
        if (damage > 0 && player instanceof net.minecraft.server.network.ServerPlayerEntity serverPlayer) {
            var source = penalty.DAMAGE_MODE == BreakPenaltyConfig.DamageMode.ARMOR_BYPASS
                    ? world.getDamageSources().magic()
                    : world.getDamageSources().generic();
            damaged = serverPlayer.damage(source, (float) damage);
        }

        User user = User.get(player.getUuid());
        if ((charged > 0 || damaged) && !user.radar) {
            Message msg = new Message("Raid: ");
            boolean needSep = false;
            if (charged > 0) {
                if (earned > 0) {
                    msg.raw().append(net.minecraft.text.Text.literal(
                                    String.format("+$%s to your faction wealth",
                                            io.icker.factions.util.Money.format(earned)))
                            .formatted(net.minecraft.util.Formatting.GREEN));
                } else {
                    msg.raw().append(net.minecraft.text.Text.literal(
                                    "You're not in a faction to earn raid money")
                            .formatted(net.minecraft.util.Formatting.RED));
                }
                needSep = true;
            }
            if (damaged) {
                if (needSep) msg.add(" · ");
                msg.raw().append(net.minecraft.text.Text.literal(
                                String.format("%.1f HP", damage))
                        .formatted(net.minecraft.util.Formatting.RED));
            }
            msg.send(player, true);
        }

        notifyFactionUnderAttack(claimFaction, pos);
    }

    private static void notifyFactionUnderAttack(Faction faction, BlockPos pos) {
        if (faction == null) return;

        UUID id = faction.getID();
        long now = System.currentTimeMillis();
        Long last = attackNotifyCooldown.get(id);
        if (last != null && now - last < ATTACK_NOTIFY_COOLDOWN_MS) return;

        attackNotifyCooldown.put(id, now);
        new Message("Faction block at %d %d %d is being attacked", pos.getX(), pos.getY(), pos.getZ())
                .fail()
                .send(faction);
    }

    // private static ActionResult onExplodeBlock(Explosion explosion, BlockView world, BlockPos pos, BlockState state) {
    //     Entity causingEntity = explosion.getCausingEntity();
    //     World actualWorld = causingEntity != null ? causingEntity.getWorld() : null;

    //     if (explosion.getCausingEntity() != null && explosion.getCausingEntity() instanceof PlayerEntity) {
    //         ActionResult result =
    //                 checkPermissions((PlayerEntity) explosion.getCausingEntity(), pos, actualWorld, Permissions.BREAK_BLOCKS);
    //         if (result == ActionResult.FAIL) {
    //             InteractionsUtil.warn((PlayerEntity) explosion.getCausingEntity(), InteractionsUtilActions.BREAK_BLOCKS);
    //         }
    //         return result;
    //     } else {
    //         if (!FactionsMod.CONFIG.BLOCK_TNT) return ActionResult.PASS;

    //         String dimension = actualWorld.getRegistryKey().getValue().toString();
    //         ChunkPos chunkPosition = actualWorld.getChunk(pos).getPos();

    //         Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
    //         if (claim == null) return ActionResult.PASS;

    //         Faction claimFaction = claim.getFaction();

    //         if (claimFaction.getClaims().size() * FactionsMod.CONFIG.POWER.CLAIM_WEIGHT
    //                 > claimFaction.getPower()) {
    //             return ActionResult.PASS;
    //         }

    //         if (claimFaction.guest_permissions.contains(Permissions.BREAK_BLOCKS)) {
    //             return ActionResult.PASS;
    //         }

    //         return ActionResult.FAIL;
    //     }
    // }

    // private static ActionResult onExplodeDamage(Explosion explosion, Entity entity) {
    //     Entity causingEntity = explosion.getCausingEntity();
    //     World actualWorld = causingEntity != null ? causingEntity.getWorld() : null;

    //     if (explosion.getCausingEntity() != null && explosion.getCausingEntity() instanceof PlayerEntity) {
    //         ActionResult result =
    //                 checkPermissions((PlayerEntity) explosion.getCausingEntity(), entity.getBlockPos(), actualWorld, Permissions.ATTACK_ENTITIES);
    //         if (result == ActionResult.FAIL) {
    //             InteractionsUtil.warn((PlayerEntity) explosion.getCausingEntity(), InteractionsUtilActions.BREAK_BLOCKS);
    //         }
    //         return result;
    //     } else {
    //         if (!FactionsMod.CONFIG.BLOCK_TNT) return ActionResult.PASS;

    //         String dimension = actualWorld.getRegistryKey().getValue().toString();
    //         ChunkPos chunkPosition = actualWorld.getChunk(entity.getBlockPos()).getPos();

    //         Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
    //         if (claim == null) return ActionResult.PASS;

    //         Faction claimFaction = claim.getFaction();

    //         if (claimFaction.getClaims().size() * FactionsMod.CONFIG.POWER.CLAIM_WEIGHT
    //                 > claimFaction.getPower()) {
    //             return ActionResult.PASS;
    //         }

    //         if (claimFaction.guest_permissions.contains(Permissions.ATTACK_ENTITIES)) {
    //             return ActionResult.PASS;
    //         }

    //         return ActionResult.FAIL;
    //     }
    // }

    private static ActionResult onUseBlock(PlayerEntity player, World world, Hand hand,
            BlockHitResult hitResult) {
        if (world.isClient()) return ActionResult.PASS;
        ItemStack stack = player.getStackInHand(hand);

        BlockPos hitPos = hitResult.getBlockPos();

        // Block the Yuushya modelling tools (Gourd of Entitilization / GUI tool), which place or
        // modify show blocks, wherever break or place is denied. Admin bypass is handled inside checkPermissions.
        if (hand == Hand.MAIN_HAND && isModellingTool(stack)) {
            boolean breakDenied = checkPermissions(player, hitPos, world, Permissions.BREAK_BLOCKS) == ActionResult.FAIL;
            boolean placeDenied = checkPermissions(player, hitPos, world, Permissions.PLACE_BLOCKS) == ActionResult.FAIL;
            if (breakDenied || placeDenied) {
                InteractionsUtil.warn(player, breakDenied ? InteractionsUtilActions.BREAK_BLOCKS : InteractionsUtilActions.PLACE_BLOCKS);
                InteractionsUtil.sync(player, stack, hand);
                return ActionResult.FAIL;
            }
        }

        String blockId = Registries.BLOCK.getId(world.getBlockState(hitPos).getBlock()).toString();
        if (isGraveBlock(blockId)) return ActionResult.PASS;
        if (isBlockExempt(blockId)) return ActionResult.PASS;

        if (listContains(FactionsMod.CONFIG.INVENTORY_BLOCKS, blockId)) {
            if (checkPermissions(player, hitPos, world, Permissions.USE_INVENTORIES) == ActionResult.FAIL) {
                InteractionsUtil.warn(player, InteractionsUtilActions.USE_INVENTORY);
                InteractionsUtil.sync(player, stack, hand);
                return ActionResult.FAIL;
            }
            return ActionResult.PASS;
        }

        if (checkPermissions(player, hitPos, world, Permissions.USE_BLOCKS) == ActionResult.FAIL) {
            InteractionsUtil.warn(player, InteractionsUtilActions.USE_BLOCKS);
            InteractionsUtil.sync(player, stack, hand);
            return ActionResult.FAIL;
        }

        BlockPos placePos = hitPos.add(hitResult.getSide().getVector());
        if (checkPermissions(player, placePos, world,
                Permissions.USE_BLOCKS) == ActionResult.FAIL) {
            InteractionsUtil.warn(player, InteractionsUtilActions.USE_BLOCKS);
            InteractionsUtil.sync(player, stack, hand);
            return ActionResult.FAIL;
        }

        return ActionResult.PASS;
    }

    private static ActionResult onPlaceBlock(ItemUsageContext context) {
        if (context.getWorld().isClient()) return ActionResult.PASS;
        if (!(context.getStack().getItem() instanceof BlockItem blockItem)) return ActionResult.PASS;
        String blockId = Registries.BLOCK.getId(blockItem.getBlock()).toString();
        if (isBlockExempt(blockId)) return ActionResult.PASS;
        
        // Calculate the actual position where the block will be placed
        // context.getBlockPos() returns the clicked block position, not the placement position
        BlockPos placePos = context.getBlockPos().offset(context.getSide());
        
        // Check if position is in a blacklisted dimension
        if (isDimensionBlacklisted(context.getPlayer(), placePos, context.getWorld())) {
            InteractionsUtil.warn(context.getPlayer(), InteractionsUtilActions.PLACE_BLOCKS);
            InteractionsUtil.sync(context.getPlayer(), context.getStack(), context.getHand());
            return ActionResult.FAIL;
        }
        
        // Check if block is blacklisted by the claiming faction
        if (isBlockBlacklisted(context.getPlayer(), placePos, context.getWorld(), blockId)) {
            InteractionsUtil.warn(context.getPlayer(), InteractionsUtilActions.PLACE_BLOCKS);
            InteractionsUtil.sync(context.getPlayer(), context.getStack(), context.getHand());
            return ActionResult.FAIL;
        }
        
        if (checkPermissions(context.getPlayer(), placePos, context.getWorld(),
                Permissions.PLACE_BLOCKS) == ActionResult.FAIL) {
            InteractionsUtil.warn(context.getPlayer(), InteractionsUtilActions.PLACE_BLOCKS);
            InteractionsUtil.sync(context.getPlayer(), context.getStack(), context.getHand());
            return ActionResult.FAIL;
        }

        return ActionResult.PASS;
    }

    private static TypedActionResult<ItemStack> onUseBucket(PlayerEntity player, World world,
            Hand hand) {
        if (world.isClient()) return TypedActionResult.pass(player.getStackInHand(hand));
        Item item = player.getStackInHand(hand).getItem();

        if (item instanceof BucketItem) {
            Fluid fluid = ((BucketItemAccessor) item).getFluid();
            FluidHandling handling =
                    fluid == Fluids.EMPTY ? RaycastContext.FluidHandling.SOURCE_ONLY
                            : RaycastContext.FluidHandling.NONE;

            BlockHitResult raycastResult = ItemInvoker.raycast(world, player, handling);

            if (raycastResult.getType() != BlockHitResult.Type.MISS) {
                BlockPos raycastPos = raycastResult.getBlockPos();
                String blockId = Registries.BLOCK.getId(world.getBlockState(raycastPos).getBlock()).toString();
                if (!isBlockExempt(blockId) && checkPermissions(player, raycastPos, world,
                        Permissions.PLACE_BLOCKS) == ActionResult.FAIL) {
                    InteractionsUtil.warn(player, InteractionsUtilActions.PLACE_OR_PICKUP_LIQUIDS);
                    InteractionsUtil.sync(player, player.getStackInHand(hand), hand);
                    return TypedActionResult.fail(player.getStackInHand(hand));
                }
            }
        }

        return TypedActionResult.pass(player.getStackInHand(hand));
    }

    private static ActionResult onAttackEntity(PlayerEntity player, World world, Hand hand,
            Entity entity, EntityHitResult hitResult) {
        if (world.isClient()) return ActionResult.PASS;
        if (entity != null) {
            String entityId = Registries.ENTITY_TYPE.getId(entity.getType()).toString();
            if (!isMobExempt(entityId)) {
                Permissions permission = (entity instanceof Monster)
                        ? Permissions.ATTACK_MOBS
                        : Permissions.ATTACK_ENTITIES;
                InteractionsUtilActions action = (entity instanceof Monster)
                        ? InteractionsUtilActions.ATTACK_MOBS
                        : InteractionsUtilActions.ATTACK_ENTITIES;
                if (checkPermissions(player, player.getBlockPos(), world, permission) == ActionResult.FAIL) {
                    InteractionsUtil.warn(player, action);
                    return ActionResult.FAIL;
                }
            }
        }

        return ActionResult.PASS;
    }

    private static ActionResult onUseEntity(PlayerEntity player, Entity entity, World world) {
        if (world.isClient()) return ActionResult.PASS;
        // BLIS: USE_ENTITIES permission is bypassed - always allow entity interaction
        return ActionResult.PASS;
    }

    private static ActionResult onUseInventory(PlayerEntity player, BlockPos pos, World world) {
        if (world.isClient()) return ActionResult.PASS;
        String blockId = Registries.BLOCK.getId(world.getBlockState(pos).getBlock()).toString();
        if (isGraveBlock(blockId)) return ActionResult.PASS;
        if (isBlockExempt(blockId)) return ActionResult.PASS;
        if (checkPermissions(player, pos, world,
                Permissions.USE_INVENTORIES) == ActionResult.FAIL) {
            InteractionsUtil.warn(player, InteractionsUtilActions.USE_INVENTORY);
            return ActionResult.FAIL;
        }

        return ActionResult.PASS;
    }

    private static ActionResult isInvulnerableTo(Entity source, Entity target) {
        if (source.getWorld().isClient()) return ActionResult.PASS;
        if (!source.isPlayer() || FactionsMod.CONFIG.FRIENDLY_FIRE)
            return ActionResult.PASS;

        User sourceUser = User.get(source.getUuid());
        User targetUser = User.get(target.getUuid());

        if (!sourceUser.isInFaction() || !targetUser.isInFaction()) {
            return ActionResult.PASS;
        }

        Faction sourceFaction = sourceUser.getFaction();
        Faction targetFaction = targetUser.getFaction();

        if (sourceFaction.getID() == targetFaction.getID()) {
            return ActionResult.SUCCESS;
        }

        if (sourceFaction.isMutualAllies(targetFaction.getID())) {
            return ActionResult.SUCCESS;
        }

        return ActionResult.PASS;
    }

    private static ActionResult checkPermissions(PlayerEntity player, BlockPos position,
            World world, Permissions permission) {
        boolean dbg = DEBUG_PERMISSIONS;
        String prefix = dbg ? String.format("[PermDebug] %s %s pos=(%d,%d,%d) dim=%s | ",
                player.getName().getString(), permission,
                position.getX(), position.getY(), position.getZ(),
                world.getRegistryKey().getValue()) : null;

        if (!FactionsMod.CONFIG.CLAIM_PROTECTION) {
            if (dbg) FactionsMod.LOGGER.info("{}claim_protection=false -> PASS", prefix);
            return ActionResult.PASS;
        }

        User user = User.get(player.getUuid());
        if (user.bypass) {
            if (dbg) FactionsMod.LOGGER.info("{}bypass=true -> PASS", prefix);
            return ActionResult.PASS;
        }

        String dimension = world.getRegistryKey().getValue().toString();
        ChunkPos chunkPosition = world.getChunk(position).getPos();

        Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
        if (claim == null) {
            if (FactionsMod.CONFIG.RESTRICTED_WILDERNESS
                    && FactionsMod.CONFIG.WILDERNESS_RESTRICTED_DIMENSIONS.contains(dimension)) {
                boolean allowed = FactionsMod.CONFIG.WILDERNESS_PERMISSIONS.contains(permission);
                if (dbg) FactionsMod.LOGGER.info("{}wilderness(restricted) perm_allowed={} -> {}",
                        prefix, allowed, allowed ? "PASS" : "FAIL");
                return allowed ? ActionResult.PASS : ActionResult.FAIL;
            }
            if (dbg) FactionsMod.LOGGER.info("{}no claim (wilderness) -> PASS", prefix);
            return ActionResult.PASS;
        }

        Faction claimFaction = claim.getFaction();

        // Whitelist bypass: if position is in a whitelisted dimension of the claiming faction,
        // allow all interactions (overrides guest permissions, member restrictions, etc.)
        for (BlacklistedDimension whitelistedDim : claimFaction.dimensionWhitelist) {
            if (whitelistedDim.contains(dimension, position.getX(), position.getY(), position.getZ())) {
                if (dbg) FactionsMod.LOGGER.info("{}position in whitelisted region -> SUCCESS", prefix);
                return ActionResult.SUCCESS;
            }
        }

        if (!claimFaction.isAdminProtected() && claimFaction.getClaims().size() * FactionsMod.CONFIG.POWER.CLAIM_WEIGHT > claimFaction
                .getPower()) {
            if (dbg) FactionsMod.LOGGER.info("{}claim faction \"{}\" underpowered -> PASS",
                    prefix, claimFaction.getName());
            return ActionResult.PASS;
        }

        // Check for player-specific permission override.
        // Overrides are granted within the player's own faction and must only apply
        // to that faction's claims, never to other factions' territory.
        if (user.isInFaction() && user.getFaction() != null
                && claimFaction.getID().equals(user.getFaction().getID())
                && user.permissionOverrides.contains(permission)) {
            if (dbg) FactionsMod.LOGGER.info("{}player has permission override for {} -> SUCCESS", prefix, permission);
            return ActionResult.SUCCESS;
        }

        if (!user.isInFaction()) {
            boolean allowed = claimFaction.guest_permissions.contains(permission);
            if (dbg) FactionsMod.LOGGER.info("{}player has no faction, claim=\"{}\", guest_perm={} -> {}",
                    prefix, claimFaction.getName(), allowed, allowed ? "SUCCESS" : "FAIL");
            return allowed ? ActionResult.SUCCESS : ActionResult.FAIL;
        }

        Faction userFaction = user.getFaction();
        if (userFaction == null) {
            boolean allowed = claimFaction.guest_permissions.contains(permission);
            if (dbg) FactionsMod.LOGGER.info("{}userFaction null, claim=\"{}\", guest_perm={} -> {}",
                    prefix, claimFaction.getName(), allowed, allowed ? "SUCCESS" : "FAIL");
            return allowed ? ActionResult.SUCCESS : ActionResult.FAIL;
        }

        // Raised claim access must not block block interaction: for USE_BLOCKS the
        // access gate behaves as if accessLevel were MEMBER, so only the permission
        // lists (member/guest/relationship/player override) decide. All other
        // permissions (BREAK/PLACE/USE_INVENTORIES/ATTACK_*) keep the real accessLevel.
        User.Rank effectiveAccess =
                permission == Permissions.USE_BLOCKS ? User.Rank.MEMBER : claim.accessLevel;

        if (claimFaction.getID().equals(userFaction.getID())) {
            // Leadership ranks always bypass member_permissions
            if (user.rank == User.Rank.OWNER || user.rank == User.Rank.LEADER || user.rank == User.Rank.COMMANDER) {
                boolean rankOk = getRankLevel(effectiveAccess) <= getRankLevel(user.rank);
                if (dbg) FactionsMod.LOGGER.info("{}own faction leadership, rank={} accessLevel={} rankOk={} -> {}",
                        prefix, user.rank, effectiveAccess, rankOk, rankOk ? "SUCCESS" : "FAIL");
                return rankOk ? ActionResult.SUCCESS : ActionResult.FAIL;
            }

            // For MEMBER rank, check member_permissions
            if (user.rank == User.Rank.MEMBER) {
                boolean allowed = getRankLevel(effectiveAccess) <= getRankLevel(user.rank)
                        && claimFaction.member_permissions.contains(permission);
                if (dbg) FactionsMod.LOGGER.info("{}own faction member, perm={} member_perms_allow={} -> {}",
                        prefix, permission, allowed, allowed ? "SUCCESS" : "FAIL");
                return allowed ? ActionResult.SUCCESS : ActionResult.FAIL;
            }

            // Guest in own faction - check guest_permissions (for member-access claims)
            boolean guestOk = claimFaction.guest_permissions.contains(permission)
                    && effectiveAccess == User.Rank.MEMBER;
            if (dbg) FactionsMod.LOGGER.info("{}own faction guest, guestOk={} -> {}",
                    prefix, guestOk, guestOk ? "SUCCESS" : "FAIL");
            return guestOk ? ActionResult.SUCCESS : ActionResult.FAIL;
        }

        if (FactionsMod.CONFIG.RELATIONSHIPS.ALLY_OVERRIDES_PERMISSIONS
                && claimFaction.isMutualAllies(userFaction.getID())
                && effectiveAccess == User.Rank.MEMBER) {
            if (dbg) FactionsMod.LOGGER.info("{}ally_overrides_permissions + mutual ally -> SUCCESS", prefix);
            return ActionResult.SUCCESS;
        }

        Relationship rel = claimFaction.getRelationship(userFaction.getID());
        boolean hasExplicit = claimFaction.hasExplicitRelationship(userFaction.getID());

        if (!hasExplicit) {
            boolean useGuest =
                (rel.status == Relationship.Status.NEUTRAL && FactionsMod.CONFIG.RELATIONSHIPS.NEUTRAL_AS_GUEST)
                || (rel.status == Relationship.Status.FRIENDLY && FactionsMod.CONFIG.RELATIONSHIPS.FRIENDLY_AS_GUEST)
                || (rel.status == Relationship.Status.ALLY && !FactionsMod.CONFIG.RELATIONSHIPS.ALLY_OVERRIDES_PERMISSIONS && FactionsMod.CONFIG.RELATIONSHIPS.ALLY_AS_GUEST);
            if (useGuest) {
                boolean allowed = claimFaction.guest_permissions.contains(permission);
                if (dbg) FactionsMod.LOGGER.info("{}rel={} treated as guest, guest_perm={} -> {}",
                        prefix, rel.status, allowed, allowed ? "SUCCESS" : "FAIL");
                return allowed ? ActionResult.SUCCESS : ActionResult.FAIL;
            }
        }

        if (rel.permissions.contains(permission) && effectiveAccess == User.Rank.MEMBER) {
            if (dbg) FactionsMod.LOGGER.info("{}rel={} explicit={} has perm -> SUCCESS",
                    prefix, rel.status, hasExplicit);
            return ActionResult.SUCCESS;
        }

        if (dbg) FactionsMod.LOGGER.info("{}rel={} explicit={} no perm -> FAIL",
                prefix, rel.status, hasExplicit);
        return ActionResult.FAIL;
    }

    /**
     * Public entry point for compat mixins (e.g. CarryOn) to check PLACE_BLOCKS permission
     * at a given position, including block-list filtering.
     */
    public static ActionResult checkCarryOnPlacement(PlayerEntity player, BlockPos pos, World world) {
        String blockId = Registries.BLOCK.getId(world.getBlockState(pos).getBlock()).toString();
        if (isBlockExempt(blockId)) return ActionResult.PASS;
        return checkPermissions(player, pos, world, Permissions.PLACE_BLOCKS);
    }

    /**
     * Returns true if the given registry id matches the pattern.
     * Supported patterns:
     *   "@modid"          – any id whose namespace equals modid
     *   "namespace:pre*"  – any id that starts with the prefix before the trailing '*'
     *   "namespace:exact" – exact match
     */
    private static boolean idMatchesPattern(String id, String pattern) {
        if (pattern.startsWith("@")) {
            String namespace = pattern.substring(1);
            return id.startsWith(namespace + ":");
        }
        if (pattern.endsWith("*")) {
            String prefix = pattern.substring(0, pattern.length() - 1);
            return id.startsWith(prefix);
        }
        return id.equals(pattern);
    }

    private static boolean listContains(java.util.List<String> list, String id) {
        for (String pattern : list) {
            if (idMatchesPattern(id, pattern)) return true;
        }
        return false;
    }

    // Yuushya modelling tools that place/modify show blocks. Identified by registry id so factions
    // needs no hard dependency on the modelling mod (an absent mod simply never matches).
    private static boolean isModellingTool(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        String id = Registries.ITEM.getId(stack.getItem()).toString();
        return id.equals("yuushya:get_showblock_item") || id.equals("yuushya:gui_item");
    }

    private static boolean isBlockExempt(String blockId) {
        var list = FactionsMod.CONFIG.BLOCK_LIST;
        if (list.WHITELIST_ENABLED && listContains(list.WHITELIST, blockId)) return true;
        if (list.BLACKLIST_ENABLED && !listContains(list.BLACKLIST, blockId)) return true;
        return false;
    }

    private static boolean isGraveBlock(String blockId) {
        // Graves (Universal Graves) must be openable in any faction context, regardless of
        // claim permissions, so players can always retrieve their items.
        return blockId.equals("universal_graves:grave")
                || blockId.equals("universal_graves:visual_grave")
                || blockId.equals("universal_graves:container_grave")
                || blockId.startsWith("universal_graves:");
    }

    /**
     * Check if a position is within a blacklisted dimension of the claiming faction.
     * Admins with /f admin bypass enabled can always bypass.
     * Only OWNER, COMMANDER, and LEADER can bypass the dimension blacklist.
     * Members, guests, and players from other factions are blocked.
     * 
     * @return true if the position is within a blacklisted dimension and the player cannot interact with it
     */
    private static boolean isDimensionBlacklisted(PlayerEntity player, BlockPos position, World world) {
        if (!FactionsMod.CONFIG.CLAIM_PROTECTION) {
            return false;
        }

        String dimension = world.getRegistryKey().getValue().toString();
        ChunkPos chunkPosition = world.getChunk(position).getPos();

        Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
        if (claim == null) {
            // No claim = wilderness, no faction dimension blacklist applies
            return false;
        }

        Faction claimFaction = claim.getFaction();
        
        // Check if the position is in any of the claiming faction's blacklisted dimensions
        for (BlacklistedDimension blacklistedDim : claimFaction.dimensionBlacklist) {
            if (blacklistedDim.contains(dimension, position.getX(), position.getY(), position.getZ())) {
                // Position IS in a blacklisted dimension. Check if player can bypass.
                User user = User.get(player.getUuid());
                
                // Admin bypass - if enabled, can place/break anything
                if (user.bypass) {
                    return false;
                }

                // Player must be in the claiming faction AND have sufficient rank
                if (!user.isInFaction()) {
                    // Player has no faction - they're a guest, BLOCK
                    return true;
                }

                Faction userFaction = user.getFaction();
                if (userFaction == null || !userFaction.getID().equals(claimFaction.getID())) {
                    // Player is in a different faction - BLOCK
                    return true;
                }

                // Player is in the claiming faction. Check rank.
                // Only OWNER, COMMANDER, LEADER can bypass dimension blacklist
                return user.rank != User.Rank.OWNER 
                    && user.rank != User.Rank.COMMANDER 
                    && user.rank != User.Rank.LEADER;
            }
        }

        // Position is not in any blacklisted dimension
        return false;
    }

    /**
     * Check if a block is blacklisted by the claiming faction.
     * Admins with /f admin bypass enabled can always bypass.
     * Only OWNER, COMMANDER, and LEADER can bypass the blacklist.
     * Members, guests, and players from other factions are blocked.
     * 
     * @return true if the block is blacklisted and the player cannot interact with it
     */
    private static boolean isBlockBlacklisted(PlayerEntity player, BlockPos position, World world, String blockId) {
        if (!FactionsMod.CONFIG.CLAIM_PROTECTION) {
            return false;
        }

        String dimension = world.getRegistryKey().getValue().toString();
        ChunkPos chunkPosition = world.getChunk(position).getPos();

        Claim claim = Claim.get(chunkPosition.x, chunkPosition.z, dimension);
        if (claim == null) {
            // No claim = wilderness, no faction blacklist applies
            return false;
        }

        Faction claimFaction = claim.getFaction();
        
        // Check if the block is in the claiming faction's blacklist
        if (!claimFaction.blockBlacklist.contains(blockId)) {
            // Block is not blacklisted
            return false;
        }

        // Block IS blacklisted. Check if player can bypass.
        User user = User.get(player.getUuid());
        // Admin bypass - if enabled, can place/break anything
        if (user.bypass) {
            return false;
        }

        // Player must be in the claiming faction AND have sufficient rank
        if (!user.isInFaction()) {
            // Player has no faction - they're a guest, BLOCK
            return true;
        }

        Faction userFaction = user.getFaction();
        if (userFaction == null || !userFaction.getID().equals(claimFaction.getID())) {
            // Player is in a different faction - BLOCK
            return true;
        }

        // Player is in the claiming faction. Check rank.
        // Only OWNER, COMMANDER, LEADER can bypass blacklist
        return user.rank != User.Rank.OWNER 
            && user.rank != User.Rank.COMMANDER 
            && user.rank != User.Rank.LEADER;
    }

    private static boolean isMobExempt(String entityId) {
        var list = FactionsMod.CONFIG.MOB_LIST;
        if (list.WHITELIST_ENABLED && listContains(list.WHITELIST, entityId)) return true;
        if (list.BLACKLIST_ENABLED && !listContains(list.BLACKLIST, entityId)) return true;
        return false;
    }

    private static int getRankLevel(User.Rank rank) {
        switch (rank) {
            case OWNER -> {
                return 3;
            }
            case LEADER -> {
                return 2;
            }
            case COMMANDER -> {
                return 1;
            }
            case MEMBER -> {
                return 0;
            }
            case GUEST -> {
                return -1;
            }
            default -> {
                return -2;
            }
        }
    }
}

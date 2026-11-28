package io.icker.factions.api.persistents;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import io.icker.factions.FactionsMod;
import io.icker.factions.api.events.FactionEvents;
import io.icker.factions.database.Database;
import io.icker.factions.database.Field;
import io.icker.factions.database.Name;
import io.icker.factions.util.WorldUtils;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Formatting;
import net.minecraft.util.collection.DefaultedList;

@Name("Faction")
public class Faction {
    private static final HashMap<UUID, Faction> STORE =
            Database.load(Faction.class, Faction::getID);
    
    // Post-load migration: DimensionBlacklist → JSON; bank balance → wealth power
    static {
        for (Faction faction : STORE.values()) {
            if (!faction.dimensionBlacklistOld.isEmpty()) {
                faction.dimensionBlacklist = new ArrayList<>(faction.dimensionBlacklistOld);
                faction.saveDimensionBlacklistToJson();
                faction.dimensionBlacklistOld.clear();
            } else if (!faction.dimensionBlacklistJson.isEmpty()) {
                faction.loadDimensionBlacklistFromJson();
            }

            // One-time: add any bank balance into existing wealth power, then zero the bank
            if (!faction.wealthMergeDone) {
                if (!faction.bankMigrationDone) {
                    // Pre-bank save: no bank money to move; skip old excess→bank split
                    faction.bankMigrationDone = true;
                }
                if (faction.bankBalance > 0) {
                    faction.wealthPower = roundMoney(faction.wealthPower + faction.bankBalance);
                    faction.bankBalance = 0;
                }
                faction.wealthMergeDone = true;
            }
        }
    }

    @Field("ID")
    private UUID id;

    @Field("Name")
    private String name;

    @Field("Description")
    private String description;

    @Field("MOTD")
    private String motd;

    @Field("Color")
    private String color;

    @Field("Open")
    private boolean open;

    @Field("Power")
    private int power;

    @Field("AdminPower")
    private int adminPower;

    @Field("WealthPower")
    private double wealthPower;

    @Field("LastSacrifice")
    private long lastSacrifice;

    @Field("LastDecaySettlement")
    private long lastDecaySettlement;

    @Field("BankBalance")
    private double bankBalance;

    @Field("BankMigrationDone")
    private boolean bankMigrationDone;

    @Field("WealthMergeDone")
    private boolean wealthMergeDone;

    @Field("WealthWithdrawMode")
    private String wealthWithdrawMode = "OWNER";

    @Field("WarPower")
    private int warPower;

    @Field("LastWarKill")
    private long lastWarKill;

    @Field("FamePower")
    private int famePower;

    @Field("LastFameGain")
    private long lastFameGain;

    @Field("AdminProtected")
    private boolean adminProtected;

    @Field("LastUnclaimTime")
    public long lastUnclaimTime = 0;

    @Field("Home")
    private Home home;

    @Field("Safe")
    private SimpleInventory safe = new SimpleInventory(54);

    @Field("Invites")
    public ArrayList<UUID> invites = new ArrayList<>();

    @Field("Relationships")
    private ArrayList<Relationship> relationships = new ArrayList<>();

    @Field("GuestPermissions")
    public ArrayList<Relationship.Permissions> guest_permissions =
            new ArrayList<>(FactionsMod.CONFIG.RELATIONSHIPS.DEFAULT_GUEST_PERMISSIONS);

    @Field("MemberPermissions")
    public ArrayList<Relationship.Permissions> member_permissions =
            new ArrayList<>(Arrays.asList(Relationship.Permissions.values()));

    @Field("PlayerPermissionOverrides")
    public ArrayList<PlayerPermissionOverride> playerPermissionOverrides = new ArrayList<>();

    @Field("BlockBlacklist")
    public ArrayList<String> blockBlacklist = new ArrayList<>();

    @Field("DimensionBlacklist")
    private ArrayList<BlacklistedDimension> dimensionBlacklistOld = new ArrayList<>();
    
    @Field("DimensionBlacklistJson")
    private String dimensionBlacklistJson = "[]";
    
    @Field("DimensionWhitelistJson")
    private String dimensionWhitelistJson = "[]";
    
    public ArrayList<BlacklistedDimension> dimensionBlacklist = new ArrayList<>();
    public ArrayList<BlacklistedDimension> dimensionWhitelist = new ArrayList<>();

    @Field("OverlordId")
    private UUID overlordId;

    @Field("VassalRequests")
    public ArrayList<UUID> vassalRequests = new ArrayList<>();

    @Field("LastPrayer")
    private long lastPrayer;

    @Field("ActiveBlessingsJson")
    private String activeBlessingsJson = "[]";

    @Field("RecentRaiders")
    private ArrayList<RaidRecord> recentRaiders = new ArrayList<>();

    /** Key of the claim raided most recently, "" when no raid has been recorded. */
    @Field("LastRaidedClaim")
    private String lastRaidedClaim = "";

    private static final Gson GSON = new Gson();

    private static double roundMoney(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public Faction(String name, String description, String motd, Formatting color, boolean open,
            int power) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.motd = motd;
        this.description = description;
        this.color = color.getName();
        this.open = open;
        this.power = power;
    }

    public Faction() {}

    public String getKey() {
        return id.toString();
    }

    @Nullable
    public static Faction get(UUID id) {
        if (id == null) return null;
        Faction faction = STORE.get(id);
        if (faction != null) {
            faction.ensureDimensionDataLoaded();
        }
        return faction;
    }
    
    public void ensureDimensionDataLoaded() {
        if (dimensionBlacklist.isEmpty() && dimensionBlacklistJson != null 
                && !dimensionBlacklistJson.isEmpty() 
                && !dimensionBlacklistJson.equals("[]")) {
            loadDimensionBlacklistFromJson();
        }
        if (dimensionWhitelist.isEmpty() && dimensionWhitelistJson != null 
                && !dimensionWhitelistJson.isEmpty() 
                && !dimensionWhitelistJson.equals("[]")) {
            loadDimensionWhitelistFromJson();
        }
    }

    @Nullable
    public static Faction getByName(String name) {
        return STORE.values().stream().filter(f -> f.name.equals(name)).findFirst().orElse(null);
    }

    public static void add(Faction faction) {
        STORE.put(faction.id, faction);
    }

    public static Collection<Faction> all() {
        return STORE.values();
    }

    public static List<Faction> allBut(UUID id) {
        return STORE.values().stream().filter(f -> f.id != id).toList();
    }

    public UUID getID() { return id; }
    public int getDimensionBlacklistJsonLength() { return dimensionBlacklistJson != null ? dimensionBlacklistJson.length() : -1; }
    public int getDimensionWhitelistJsonLength() { return dimensionWhitelistJson != null ? dimensionWhitelistJson.length() : -1; }
    public String getName() { return name; }
    public Formatting getColor() { return Formatting.byName(color); }
    public String getDescription() { return description; }
    public String getMOTD() { return motd; }
    public boolean isOpen() { return open; }
    public SimpleInventory getSafe() { return safe; }

    public DefaultedList<ItemStack> clearSafe() {
        DefaultedList<ItemStack> stacks = this.safe.stacks;
        this.safe = new SimpleInventory(54);
        return stacks;
    }

    public int getPower() {
        int basePowerMax = getBasePowerMax();
        int basePower = Math.min(power, basePowerMax);
        return basePower + adminPower + (int) Math.floor(getWealthPower())
                + getWarPower() + getFamePower() + getVassalPowerBonus();
    }

    public int getBasePowerMax() {
        return FactionsMod.CONFIG.POWER.BASE
                + getMemberPower()
                + (getMutualAllies().size() * FactionsMod.CONFIG.POWER.POWER_PER_ALLY);
    }

    public void setName(String name) { this.name = name; FactionEvents.MODIFY.invoker().onModify(this); }
    public void setDescription(String description) { this.description = description; FactionEvents.MODIFY.invoker().onModify(this); }
    public void setMOTD(String motd) { this.motd = motd; FactionEvents.MODIFY.invoker().onModify(this); }
    public void setColor(Formatting color) { this.color = color.getName(); FactionEvents.MODIFY.invoker().onModify(this); }
    public void setOpen(boolean open) { this.open = open; FactionEvents.MODIFY.invoker().onModify(this); }

    public int adjustPower(int adjustment) {
        int maxPower = calculateMaxPower();
        int newPower = Math.min(Math.max(0, power + adjustment), maxPower);
        int oldPower = this.power;
        if (newPower == oldPower) return 0;
        power = newPower;
        FactionEvents.POWER_CHANGE.invoker().onPowerChange(this, oldPower);
        return Math.abs(newPower - oldPower);
    }

    public int getAdminPower() { return adminPower; }
    public void addAdminPower(int amount) { adminPower += amount; }
    public boolean isAdminProtected() { return adminProtected; }
    public void setAdminProtected(boolean adminProtected) { this.adminProtected = adminProtected; }

    public double getWealthPower() {
        return Math.max(0, wealthPower);
    }

    public double addWealthPower(double amount) {
        if (amount <= 0) return 0;
        wealthPower = roundMoney(Math.max(0, wealthPower) + amount);
        return amount;
    }

    public long getDaysSinceLastSacrifice() {
        if (lastSacrifice == 0) return -1;
        long now = System.currentTimeMillis();
        return (now - lastSacrifice) / (1000L * 60 * 60 * 24);
    }

    public List<RaidRecord> getRecentRaiders() {
        if (recentRaiders == null) recentRaiders = new ArrayList<>();
        return List.copyOf(recentRaiders);
    }

    /** Marks the given claim as the most recently raided one. */
    public void recordRaid(String claimKey) {
        if (claimKey == null) return;
        this.lastRaidedClaim = claimKey;
    }

    public void recordRaider(UUID attackerId) {
        if (attackerId == null || attackerId.equals(id)) return;
        if (recentRaiders == null) recentRaiders = new ArrayList<>();

        if (!recentRaiders.isEmpty() && recentRaiders.get(0).factionId.equals(attackerId)) {
            recentRaiders.get(0).time = System.currentTimeMillis();
            return;
        }

        recentRaiders.removeIf(r -> attackerId.equals(r.factionId));
        recentRaiders.add(0, new RaidRecord(attackerId, System.currentTimeMillis()));
        while (recentRaiders.size() > 5) recentRaiders.remove(recentRaiders.size() - 1);
        save();
    }

    public int getWarPower() {
        if (warPower == 0) return 0;
        long now = System.currentTimeMillis();
        long daysSinceLastKill = (now - lastWarKill) / (1000L * 60 * 60 * 24);
        int decay = (int) (daysSinceLastKill * FactionsMod.CONFIG.POWER.WAR.DECAY_PER_DAY);
        return Math.max(0, warPower - decay);
    }

    public int addWarPower(int amount) {
        int maxValue = FactionsMod.CONFIG.POWER.WAR.MAX_VALUE;
        int currentPower = getWarPower();
        int newPower = Math.min(currentPower + amount, maxValue);
        warPower = newPower;
        lastWarKill = System.currentTimeMillis();
        return newPower - currentPower;
    }

    public long getDaysSinceLastWarKill() {
        if (lastWarKill == 0) return -1;
        long now = System.currentTimeMillis();
        return (now - lastWarKill) / (1000L * 60 * 60 * 24);
    }

    public int getFamePower() {
        if (famePower == 0) return 0;
        long now = System.currentTimeMillis();
        long daysSinceLastGain = (now - lastFameGain) / (1000L * 60 * 60 * 24);
        int decay = (int) (daysSinceLastGain * FactionsMod.CONFIG.POWER.FAME.DECAY_PER_DAY);
        return Math.max(0, famePower - decay);
    }

    public int addFamePower(int amount) {
        int maxValue = FactionsMod.CONFIG.POWER.FAME.MAX_VALUE;
        int currentPower = getFamePower();
        int newPower = Math.min(currentPower + amount, maxValue);
        famePower = newPower;
        lastFameGain = System.currentTimeMillis();
        return newPower - currentPower;
    }

    public long getDaysSinceLastFameGain() {
        if (lastFameGain == 0) return -1;
        long now = System.currentTimeMillis();
        return (now - lastFameGain) / (1000L * 60 * 60 * 24);
    }

    public int getMemberPower() {
        int memberPower = 0;
        for (User user : getUsers()) {
            double multiplier = user.getActivityMultiplier();
            memberPower += (int) (user.getPower() * multiplier);
        }
        return memberPower;
    }

    public List<User> getUsers() { return User.getByFaction(id); }
    public List<Claim> getClaims() { return Claim.getByFaction(id); }

    public int[] getHomeChunkCenter() {
        if (home != null) {
            return new int[] { (int) Math.floor(home.x / 16), (int) Math.floor(home.z / 16) };
        }
        List<Claim> claims = getClaims();
        if (claims.isEmpty()) return null;
        int sumX = 0, sumZ = 0;
        for (Claim claim : claims) { sumX += claim.x; sumZ += claim.z; }
        return new int[] { sumX / claims.size(), sumZ / claims.size() };
    }

    public List<Claim> getClaimsByDecayPriority() {
        List<Claim> claims = getClaims();
        int[] center = getHomeChunkCenter();
        if (center == null || claims.isEmpty()) return claims;
        String homeLevel = home != null ? home.level : claims.get(0).level;
        int centerX = center[0], centerZ = center[1];
        String raidedKey = lastRaidedClaim;
        return claims.stream().sorted((a, b) -> {
            boolean aDifferentDim = !a.level.equals(homeLevel);
            boolean bDifferentDim = !b.level.equals(homeLevel);
            if (aDifferentDim != bDifferentDim) return aDifferentDim ? -1 : 1;
            // the most recently raided claim decays first, ties fall back to distance
            boolean aRaided = !raidedKey.isEmpty() && a.getKey().equals(raidedKey);
            boolean bRaided = !raidedKey.isEmpty() && b.getKey().equals(raidedKey);
            if (aRaided != bRaided) return aRaided ? -1 : 1;
            double distA = Math.sqrt(Math.pow(a.x - centerX, 2) + Math.pow(a.z - centerZ, 2));
            double distB = Math.sqrt(Math.pow(b.x - centerX, 2) + Math.pow(b.z - centerZ, 2));
            return Double.compare(distB, distA);
        }).toList();
    }

    public void removeAllClaims() {
        Claim.getByFaction(id).stream().forEach(Claim::remove);
        FactionEvents.REMOVE_ALL_CLAIMS.invoker().onRemoveAllClaims(this);
    }

    public void addClaim(int x, int z, String level) {
        Claim.add(new Claim(x, z, level, id));
    }

    public List<Claim> checkAndDecayClaims() {
        if (!FactionsMod.CONFIG.POWER.CLAIM_DECAY_ENABLED) return List.of();
        if (adminProtected) return List.of();
        List<Claim> claims = getClaims();
        if (claims.isEmpty()) return List.of();
        int currentPower = getPower();
        int claimWeight = FactionsMod.CONFIG.POWER.CLAIM_WEIGHT;
        int requiredPower = claims.size() * claimWeight;
        if (currentPower >= requiredPower) return List.of();
        List<Claim> sortedClaims = getClaimsByDecayPriority();
        List<Claim> removedClaims = new ArrayList<>();
        for (Claim claim : sortedClaims) {
            if (currentPower >= requiredPower) break;
            claim.remove();
            removedClaims.add(claim);
            requiredPower -= claimWeight;
        }
        return removedClaims;
    }

    public boolean isInvited(UUID playerID) { return invites.stream().anyMatch(invite -> invite.equals(playerID)); }
    public Home getHome() { return home; }

    public void setHome(Home home) { this.home = home; FactionEvents.SET_HOME.invoker().onSetHome(this, home); }

    public Relationship getRelationship(UUID target) {
        return relationships.stream().filter(rel -> rel.target.equals(target)).findFirst()
                .orElse(new Relationship(target, Relationship.Status.NEUTRAL));
    }

    public boolean hasExplicitRelationship(UUID target) { return relationships.stream().anyMatch(rel -> rel.target.equals(target)); }

    public Relationship getReverse(Relationship rel) { return Faction.get(rel.target).getRelationship(id); }

    public boolean isMutualAllies(UUID target) {
        Relationship rel = getRelationship(target);
        return rel.status == Relationship.Status.ALLY && getReverse(rel).status == Relationship.Status.ALLY;
    }

    public List<Relationship> getMutualAllies() { return relationships.stream().filter(rel -> isMutualAllies(rel.target)).toList(); }
    
    public boolean isMutualFriendly(UUID target) {
        Relationship rel = getRelationship(target);
        return rel.status == Relationship.Status.FRIENDLY && getReverse(rel).status == Relationship.Status.FRIENDLY;
    }

    public List<Relationship> getMutualFriendly() { return relationships.stream().filter(rel -> isMutualFriendly(rel.target)).toList(); }
    public List<Relationship> getFriendlyWith() { return relationships.stream().filter(rel -> rel.status == Relationship.Status.FRIENDLY).toList(); }
    public List<Relationship> getFriendlyOf() { return relationships.stream().filter(rel -> getReverse(rel).status == Relationship.Status.FRIENDLY).toList(); }
    public List<Relationship> getEnemiesWith() { return relationships.stream().filter(rel -> rel.status == Relationship.Status.ENEMY).toList(); }
    public List<Relationship> getEnemiesOf() { return relationships.stream().filter(rel -> getReverse(rel).status == Relationship.Status.ENEMY).toList(); }

    public void removeRelationship(UUID target) {
        relationships = new ArrayList<>(relationships.stream().filter(rel -> !rel.target.equals(target)).toList());
    }

    public void setRelationship(Relationship relationship) {
        if (getRelationship(relationship.target) != null) removeRelationship(relationship.target);
        if (relationship.status != Relationship.Status.NEUTRAL || !relationship.permissions.isEmpty())
            relationships.add(relationship);
    }

    @Nullable
    public UUID getOverlordId() { return overlordId; }

    @Nullable
    public Faction getOverlord() { return overlordId != null ? Faction.get(overlordId) : null; }

    public boolean isVassal() { return overlordId != null; }
    public boolean isOverlord() { return !getVassals().isEmpty(); }

    public List<Faction> getVassals() {
        return STORE.values().stream().filter(f -> id.equals(f.overlordId)).toList();
    }

    public boolean canBecomeVassal(Faction overlord) {
        if (isVassal()) return false;
        if (id.equals(overlord.id)) return false;
        if (overlord.isVassal()) return false;
        if (FactionsMod.CONFIG.VASSAL.REQUIRE_ALLY && !isMutualAllies(overlord.id)) return false;
        return true;
    }

    public boolean becomeVassal(Faction overlord) {
        if (!canBecomeVassal(overlord)) return false;
        this.overlordId = overlord.id;
        return true;
    }

    public void releaseFromOverlord() { this.overlordId = null; }

    public void releaseAllVassals() { for (Faction vassal : getVassals()) vassal.releaseFromOverlord(); }

    public int getVassalPowerBonus() {
        if (!FactionsMod.CONFIG.VASSAL.ENABLED) return 0;
        int bonus = 0;
        int percent = FactionsMod.CONFIG.VASSAL.POWER_PERCENT;
        for (Faction vassal : getVassals()) {
            int vassalPower = vassal.getBasePowerMax() + (int) Math.floor(vassal.getWealthPower()) + vassal.getWarPower();
            bonus += (vassalPower * percent) / 100;
        }
        return bonus;
    }

    public boolean hasVassalRequest(UUID factionId) { return vassalRequests.contains(factionId); }
    public void addVassalRequest(UUID factionId) { if (!vassalRequests.contains(factionId)) vassalRequests.add(factionId); }
    public void removeVassalRequest(UUID factionId) { vassalRequests.remove(factionId); }

    public void remove() {
        releaseAllVassals();
        releaseFromOverlord();
        for (User user : getUsers()) user.leaveFaction();
        for (Faction other : STORE.values()) other.relationships.removeIf(rel -> rel.target.equals(id));
        removeAllClaims();
        STORE.remove(id);
        FactionEvents.DISBAND.invoker().onDisband(this);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Faction faction = (Faction) o;
        return id.equals(faction.id);
    }

    public static void audit() {
        STORE.values().removeIf((faction) -> {
            if (faction.home != null && !WorldUtils.isValid(faction.home.level)) faction.setHome(null);
            faction.relationships.removeIf((rel) -> Faction.get(rel.target) == null);
            java.util.LinkedHashSet<UUID> seen = new java.util.LinkedHashSet<>(faction.invites);
            if (seen.size() < faction.invites.size()) faction.invites = new ArrayList<>(seen);
            return faction.getUsers().stream().noneMatch((user) -> user.rank == User.Rank.OWNER);
        });
        save();
    }

    public static void save() {
        for (Faction faction : STORE.values()) {
            faction.saveDimensionBlacklistToJson();
            faction.saveDimensionWhitelistToJson();
        }
        Database.save(Faction.class, STORE.values().stream().toList());
    }

    public void fillBasePower() { power = getBasePowerMax(); }

    public int calculateMaxPower() {
        return getBasePowerMax() + adminPower + FactionsMod.CONFIG.POWER.WAR.MAX_VALUE + FactionsMod.CONFIG.POWER.FAME.MAX_VALUE + getVassalPowerBonus();
    }

    public Collection<User> getRelationships() { throw new UnsupportedOperationException("Unimplemented method 'getRelationships'"); }

    public long getLastPrayer() { return lastPrayer; }
    public void setLastPrayer(long timestamp) { this.lastPrayer = timestamp; }
    public void setLastSacrifice(long timestamp) { this.lastSacrifice = timestamp; }

    public List<ActiveBlessing> getActiveBlessings() {
        List<ActiveBlessing> blessings;
        try {
            blessings = GSON.fromJson(activeBlessingsJson, new TypeToken<ArrayList<ActiveBlessing>>(){}.getType());
            if (blessings == null) blessings = new ArrayList<>();
        } catch (Exception e) { blessings = new ArrayList<>(); }
        boolean changed = blessings.removeIf(ActiveBlessing::isExpired);
        if (changed) activeBlessingsJson = GSON.toJson(blessings);
        return new ArrayList<>(blessings);
    }

    public void addActiveBlessing(String godName, String effect, int amplifier, long expiresAt) {
        List<ActiveBlessing> blessings;
        try {
            blessings = GSON.fromJson(activeBlessingsJson, new TypeToken<ArrayList<ActiveBlessing>>(){}.getType());
            if (blessings == null) blessings = new ArrayList<>();
        } catch (Exception e) { blessings = new ArrayList<>(); }
        blessings.removeIf(b -> b.godName.equals(godName));
        blessings.add(new ActiveBlessing(godName, effect, amplifier, expiresAt));
        activeBlessingsJson = GSON.toJson(blessings);
    }

    public boolean spendWealthPower(double amount) {
        if (amount <= 0) return false;
        double currentPower = getWealthPower();
        if (currentPower < amount) return false;
        wealthPower = roundMoney(currentPower - amount);
        if (wealthPower < 0) wealthPower = 0;
        return true;
    }

    public double getTargetWealthPower() {
        List<Claim> claims = getClaims();
        int requiredPower = claims.size() * FactionsMod.CONFIG.POWER.CLAIM_WEIGHT;
        int otherPowers = getPower() - (int) Math.floor(getWealthPower());
        return Math.max(0, requiredPower - otherPowers);
    }

    /** OWNER (default) = owner only; LEADER = leaders+owner; COMMANDER = commanders+leaders+owner. */
    public String getWealthWithdrawMode() {
        if (wealthWithdrawMode == null || wealthWithdrawMode.isEmpty()) return "OWNER";
        String mode = wealthWithdrawMode.toUpperCase();
        return mode.equals("LEADER") || mode.equals("COMMANDER") ? mode : "OWNER";
    }

    public void setWealthWithdrawMode(String mode) {
        String m = mode == null ? "" : mode.toUpperCase();
        if (m.equals("LEADER") || m.equals("COMMANDER")) {
            this.wealthWithdrawMode = m;
        } else {
            this.wealthWithdrawMode = "OWNER";
        }
    }

    public boolean canWithdrawWealth(User user) {
        if (user == null) return false;
        return switch (getWealthWithdrawMode()) {
            case "COMMANDER" -> user.rank == User.Rank.COMMANDER || user.rank == User.Rank.LEADER || user.rank == User.Rank.OWNER;
            case "LEADER" -> user.rank == User.Rank.LEADER || user.rank == User.Rank.OWNER;
            default -> user.rank == User.Rank.OWNER;
        };
    }


    
    public void loadDimensionBlacklistFromJson() {
        try {
            List<BlacklistedDimension> loaded = GSON.fromJson(dimensionBlacklistJson, new TypeToken<ArrayList<BlacklistedDimension>>(){}.getType());
            dimensionBlacklist = loaded != null ? new ArrayList<>(loaded) : new ArrayList<>();
        } catch (Exception e) { e.printStackTrace(); dimensionBlacklist = new ArrayList<>(); }
    }
    
    public void saveDimensionBlacklistToJson() { saveDimensionBlacklistToJson(false); }
    
    public void saveDimensionBlacklistToJson(boolean forceClear) {
        try {
            if (!forceClear && dimensionBlacklist.isEmpty() && dimensionBlacklistJson != null && !dimensionBlacklistJson.isEmpty() && !dimensionBlacklistJson.equals("[]")) return;
            dimensionBlacklistJson = GSON.toJson(dimensionBlacklist);
        } catch (Exception e) { e.printStackTrace(); }
    }
    
    public void loadDimensionWhitelistFromJson() {
        try {
            List<BlacklistedDimension> loaded = GSON.fromJson(dimensionWhitelistJson, new TypeToken<ArrayList<BlacklistedDimension>>(){}.getType());
            dimensionWhitelist = loaded != null ? new ArrayList<>(loaded) : new ArrayList<>();
        } catch (Exception e) { e.printStackTrace(); dimensionWhitelist = new ArrayList<>(); }
    }
    
    public void saveDimensionWhitelistToJson() { saveDimensionWhitelistToJson(false); }
    
    public void saveDimensionWhitelistToJson(boolean forceClear) {
        try {
            if (!forceClear && dimensionWhitelist.isEmpty() && dimensionWhitelistJson != null && !dimensionWhitelistJson.isEmpty() && !dimensionWhitelistJson.equals("[]")) return;
            dimensionWhitelistJson = GSON.toJson(dimensionWhitelist);
        } catch (Exception e) { e.printStackTrace(); }
    }

    public static class ActiveBlessing {
        public String godName;
        public String effect;
        public int amplifier;
        public long expiresAt;
        public ActiveBlessing() {}
        public ActiveBlessing(String godName, String effect, int amplifier, long expiresAt) {
            this.godName = godName; this.effect = effect; this.amplifier = amplifier; this.expiresAt = expiresAt;
        }
        public boolean isExpired() { return System.currentTimeMillis() > expiresAt; }
        public int getRemainingDurationTicks() {
            long remainingMs = expiresAt - System.currentTimeMillis();
            return (int) Math.max(0, remainingMs / 50);
        }
    }

    public List<Relationship.Permissions> getPlayerPermissionOverrides(UUID player) {
        for (PlayerPermissionOverride entry : playerPermissionOverrides) {
            if (entry.player != null && entry.player.equals(player)) {
                List<Relationship.Permissions> result = new ArrayList<>();
                for (String name : entry.permissions) {
                    try {
                        result.add(Relationship.Permissions.valueOf(name));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                return result;
            }
        }
        return new ArrayList<>();
    }

    public boolean hasPlayerPermissionOverride(UUID player, Relationship.Permissions permission) {
        return getPlayerPermissionOverrides(player).contains(permission);
    }

    public List<UUID> getPlayersWithPermissionOverrides() {
        List<UUID> result = new ArrayList<>();
        for (PlayerPermissionOverride entry : playerPermissionOverrides) {
            if (entry.player != null) result.add(entry.player);
        }
        return result;
    }

    public void addPlayerPermissionOverride(UUID player, Relationship.Permissions permission) {
        PlayerPermissionOverride entry = null;
        for (PlayerPermissionOverride e : playerPermissionOverrides) {
            if (e.player != null && e.player.equals(player)) {
                entry = e;
                break;
            }
        }
        if (entry == null) {
            entry = new PlayerPermissionOverride(player);
            playerPermissionOverrides.add(entry);
        }
        if (!entry.permissions.contains(permission.toString())) {
            entry.permissions.add(permission.toString());
        }
    }

    public void removePlayerPermissionOverride(UUID player, Relationship.Permissions permission) {
        for (PlayerPermissionOverride entry : new ArrayList<>(playerPermissionOverrides)) {
            if (entry.player != null && entry.player.equals(player)) {
                entry.permissions.remove(permission.toString());
                if (entry.permissions.isEmpty()) {
                    playerPermissionOverrides.remove(entry);
                }
                return;
            }
        }
    }

    public static class PlayerPermissionOverride {
        @Field("Player")
        public UUID player;

        @Field("Permissions")
        public ArrayList<String> permissions = new ArrayList<>();

        public PlayerPermissionOverride() {
        }

        public PlayerPermissionOverride(UUID player) {
            this.player = player;
        }
    }
}
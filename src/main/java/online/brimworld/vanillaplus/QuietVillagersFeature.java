package online.brimworld.vanillaplus;

import io.papermc.paper.event.player.PlayerTradeEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Quiet Trading-Hall Villagers ("Shift+RMB with empty hand") for CanvasMC / Folia 26.4.1.
 *
 * <p>Key design invariants:
 * <ul>
 *   <li>Uses {@link Mob#setAware(boolean)} ({@code false}) instead of {@code setAI(false)},
 *       so {@code Brain.tick()}, POI scans, and pathfinding are completely skipped (~0% AI CPU)
 *       while gravity, water floating ({@code FloatGoal}), and trading GUI still work natively.</li>
 *   <li>Restocks are evaluated lazily on trade open (max 2 per Minecraft day, >=2400 ticks apart,
 *       requiring a matching workstation block within 2 blocks) — zero background timers.</li>
 *   <li>After a trade closes, the villager briefly wakes up ({@code 55} ticks) with a transient
 *       {@code MOVEMENT_SPEED = -1.0} modifier so vanilla runs {@code updateMerchantTimer}
 *       (level-up, new recipe unlocks, and trade reputation) without wandering away.</li>
 *   <li>Supports instant profession assignment and trade rerolling (e.g., Librarian enchanted books)
 *       for unlocked ({@code villagerExperience == 0}) quiet villagers by placing/breaking the
 *       workstation block adjacent to them at any time of day, with 1:1 station binding so
 *       adjacent 1x1 stalls never steal each other's blocks.</li>
 * </ul>
 */
public final class QuietVillagersFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final long TICKS_PER_DAY = 24_000L;
    private static final long MIN_RESTOCK_INTERVAL_TICKS = 2_400L;
    private static final int MAX_RESTOCKS_PER_DAY = 2;
    private static final long POST_TRADE_WAKE_TICKS = 55L;
    private static final int WORKSTATION_RADIUS = 2;

    private static final Map<Material, Villager.Profession> WORKSTATION_TO_PROFESSION = new EnumMap<>(Material.class);

    static {
        WORKSTATION_TO_PROFESSION.put(Material.BLAST_FURNACE, Villager.Profession.ARMORER);
        WORKSTATION_TO_PROFESSION.put(Material.SMOKER, Villager.Profession.BUTCHER);
        WORKSTATION_TO_PROFESSION.put(Material.CARTOGRAPHY_TABLE, Villager.Profession.CARTOGRAPHER);
        WORKSTATION_TO_PROFESSION.put(Material.BREWING_STAND, Villager.Profession.CLERIC);
        WORKSTATION_TO_PROFESSION.put(Material.COMPOSTER, Villager.Profession.FARMER);
        WORKSTATION_TO_PROFESSION.put(Material.BARREL, Villager.Profession.FISHERMAN);
        WORKSTATION_TO_PROFESSION.put(Material.FLETCHING_TABLE, Villager.Profession.FLETCHER);
        WORKSTATION_TO_PROFESSION.put(Material.CAULDRON, Villager.Profession.LEATHERWORKER);
        WORKSTATION_TO_PROFESSION.put(Material.WATER_CAULDRON, Villager.Profession.LEATHERWORKER);
        WORKSTATION_TO_PROFESSION.put(Material.LAVA_CAULDRON, Villager.Profession.LEATHERWORKER);
        WORKSTATION_TO_PROFESSION.put(Material.POWDER_SNOW_CAULDRON, Villager.Profession.LEATHERWORKER);
        WORKSTATION_TO_PROFESSION.put(Material.LECTERN, Villager.Profession.LIBRARIAN);
        WORKSTATION_TO_PROFESSION.put(Material.STONECUTTER, Villager.Profession.MASON);
        WORKSTATION_TO_PROFESSION.put(Material.LOOM, Villager.Profession.SHEPHERD);
        WORKSTATION_TO_PROFESSION.put(Material.SMITHING_TABLE, Villager.Profession.TOOLSMITH);
        WORKSTATION_TO_PROFESSION.put(Material.GRINDSTONE, Villager.Profession.WEAPONSMITH);
    }

    private final BrimVanillaPlusPlugin plugin;
    private final PastPortalFeature pastPortal;

    private final NamespacedKey keyQuiet;
    private final NamespacedKey keyWorkstation;
    private final NamespacedKey keyLastRestockDay;
    private final NamespacedKey keyRestocksToday;
    private final NamespacedKey keyLastRestockTick;
    private final NamespacedKey keyFreezeSpeedMod;

    private final boolean enabled;
    private final Set<String> blacklistedWorlds;

    /** Tracks quiet villagers that actually completed a trade before closing the trade GUI. */
    private final Set<UUID> tradedVillagers = ConcurrentHashMap.newKeySet();
    /** Monotonic generation per villager so overlapping wake timers never re-sleep early. */
    private final Map<UUID, AtomicLong> wakeGenerations = new ConcurrentHashMap<>();

    public QuietVillagersFeature(BrimVanillaPlusPlugin plugin, PastPortalFeature pastPortal) {
        this.plugin = plugin;
        this.pastPortal = pastPortal;

        this.keyQuiet = new NamespacedKey(plugin, "quiet_villager");
        this.keyWorkstation = new NamespacedKey(plugin, "quiet_workstation");
        this.keyLastRestockDay = new NamespacedKey(plugin, "quiet_restock_day");
        this.keyRestocksToday = new NamespacedKey(plugin, "quiet_restocks_today");
        this.keyLastRestockTick = new NamespacedKey(plugin, "quiet_restock_tick");
        this.keyFreezeSpeedMod = new NamespacedKey(plugin, "quiet_wake_hold");

        this.enabled = plugin.getConfig().getBoolean("quiet-villagers.enabled", true);
        Set<String> bl = new HashSet<>();
        for (String worldName : plugin.getConfig().getStringList("quiet-villagers.blacklisted-worlds")) {
            if (worldName != null && !worldName.isBlank()) {
                bl.add(worldName.trim().toLowerCase(Locale.ROOT));
            }
        }
        this.blacklistedWorlds = Set.copyOf(bl);
    }

    public void stop() {
        tradedVillagers.clear();
        wakeGenerations.clear();
    }

    // -------------------------------------------------------------------------
    // Toggle quiet mode (Shift+RMB empty hand) & lazy restock on normal RMB
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVillagerInteract(PlayerInteractEntityEvent event) {
        if (!enabled || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        if (!(event.getRightClicked() instanceof Villager villager)) {
            return;
        }
        if (isExcludedWorld(villager.getWorld())) {
            return;
        }
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }

        // Shift+RMB with empty main hand toggles Quiet Trader mode
        if (player.isSneaking() && player.getInventory().getItemInMainHand().getType().isAir()) {
            event.setCancelled(true);
            toggleQuietMode(player, villager);
            return;
        }

        // Normal interaction with a quiet villager: ensure aware=false (unless waking), turn toward player, lazy restock
        if (isQuiet(villager)) {
            facePlayer(villager, player);
            tryLazyRestock(villager);
        }
    }

    private void toggleQuietMode(Player player, Villager villager) {
        if (!villager.isAdult()) {
            player.sendActionBar(MM.deserialize("<yellow>Детёныша нельзя перевести в тихий режим — дождись, пока вырастет.</yellow>"));
            return;
        }
        if (villager.getProfession() == Villager.Profession.NITWIT) {
            player.sendActionBar(MM.deserialize("<yellow>Нищий (зелёный) житель не умеет торговать.</yellow>"));
            return;
        }
        if (villager.isTrading()) {
            player.sendActionBar(MM.deserialize("<yellow>С этим жителем сейчас кто-то торгует.</yellow>"));
            return;
        }

        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        if (isQuiet(villager)) {
            // Wake up permanently (return full vanilla AI)
            wakeGenerations.remove(villager.getUniqueId());
            tradedVillagers.remove(villager.getUniqueId());
            pdc.remove(keyQuiet);
            pdc.remove(keyWorkstation);
            pdc.remove(keyLastRestockDay);
            pdc.remove(keyRestocksToday);
            pdc.remove(keyLastRestockTick);
            removeHoldModifier(villager);
            villager.setAware(true);

            Location loc = villager.getLocation().add(0.0, 1.3, 0.0);
            villager.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, loc, 6, 0.3, 0.3, 0.3, 0.02);
            villager.getWorld().playSound(loc, Sound.ENTITY_VILLAGER_YES, 0.7f, 1.05f);
            player.sendActionBar(MM.deserialize("<green>✦ Житель снова активен</green> <gray>(обычный ИИ включён)</gray>"));
            return;
        }

        // Enable Quiet Trader mode
        pdc.set(keyQuiet, PersistentDataType.BYTE, (byte) 1);
        removeHoldModifier(villager);
        villager.setAware(false);
        facePlayer(villager, player);

        // Bind closest unclaimed matching workstation if already employed
        Villager.Profession prof = villager.getProfession();
        if (prof != Villager.Profession.NONE) {
            Block station = findUnclaimedWorkstationNearby(villager, prof);
            if (station != null) {
                setBoundWorkstation(pdc, station);
            }
        }

        Location loc = villager.getLocation().add(0.0, 1.3, 0.0);
        villager.getWorld().spawnParticle(Particle.END_ROD, loc, 7, 0.25, 0.35, 0.25, 0.02);
        villager.getWorld().playSound(loc, Sound.ENTITY_VILLAGER_AMBIENT, 0.65f, 0.85f);
        player.sendActionBar(MM.deserialize(
            "<gold>✦ Тихий торговец включён</gold> <gray>(ИИ отключён; торги и реролл блоком работают. Не для ферм железа!)</gray>"
        ));
    }

    // -------------------------------------------------------------------------
    // Trade level-up & reputation brief wake-up
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTrade(PlayerTradeEvent event) {
        if (!enabled) {
            return;
        }
        if (event.getVillager() instanceof Villager villager && isQuiet(villager)) {
            tradedVillagers.add(villager.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMerchantClose(InventoryCloseEvent event) {
        if (!enabled) {
            return;
        }
        if (!(event.getInventory() instanceof MerchantInventory merchantInventory)) {
            return;
        }
        if (!(merchantInventory.getMerchant() instanceof Villager villager)) {
            return;
        }
        UUID id = villager.getUniqueId();
        if (!isQuiet(villager)) {
            tradedVillagers.remove(id);
            return;
        }
        boolean didTrade = tradedVillagers.remove(id);
        if (!didTrade && !villager.isAware()) {
            return;
        }

        // Briefly wake the villager so vanilla processes updateMerchantTimer (level-up + reputation)
        // while keeping them stationary via a transient speed modifier. If reopened without trading
        // mid-wake, ensure the villager still goes back to sleep cleanly.
        long delayTicks = didTrade ? POST_TRADE_WAKE_TICKS : 5L;
        long gen = wakeGenerations.computeIfAbsent(id, k -> new AtomicLong()).incrementAndGet();
        Runnable wakeTask = () -> {
            if (!villager.isValid() || !isQuiet(villager)) {
                return;
            }
            if (didTrade) {
                applyHoldModifier(villager);
                villager.setAware(true);
            }
            scheduleReSleep(villager, id, gen, delayTicks);
        };

        if (Bukkit.isOwnedByCurrentRegion(villager)) {
            wakeTask.run();
        } else {
            villager.getScheduler().execute(plugin, wakeTask, null, 0L);
        }
    }

    private void scheduleReSleep(Villager villager, UUID id, long gen, long delayTicks) {
        villager.getScheduler().runDelayed(plugin, task -> {
            AtomicLong currentGen = wakeGenerations.get(id);
            if (currentGen == null || currentGen.get() != gen) {
                return;
            }
            if (!villager.isValid() || !isQuiet(villager)) {
                removeHoldModifier(villager);
                return;
            }
            if (villager.isTrading()) {
                // Still trading; re-check once trade finishes
                scheduleReSleep(villager, id, gen, 20L);
                return;
            }
            removeHoldModifier(villager);
            villager.setAware(false);
        }, null, delayTicks);
    }

    // -------------------------------------------------------------------------
    // Workstation place / break -> instant profession assign & book rerolling
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorkstationPlace(BlockPlaceEvent event) {
        if (!enabled) {
            return;
        }
        Block placed = event.getBlockPlaced();
        if (isExcludedWorld(placed.getWorld())) {
            return;
        }
        Villager.Profession profession = WORKSTATION_TO_PROFESSION.get(placed.getType());
        if (profession == null) {
            return;
        }

        Location blockCenter = placed.getLocation().add(0.5, 0.5, 0.5);
        String coordKey = encodeCoords(placed);

        // Find the closest unemployed unlocked quiet villager within reach, ensuring station isn't already bound
        Collection<Entity> nearby = placed.getWorld().getNearbyEntities(
            blockCenter, WORKSTATION_RADIUS + 0.6, WORKSTATION_RADIUS + 0.6, WORKSTATION_RADIUS + 0.6,
            e -> e instanceof Villager
        );

        Villager bestCandidate = null;
        double bestDistSq = Double.MAX_VALUE;
        for (Entity entity : nearby) {
            Villager v = (Villager) entity;
            if (!isQuiet(v) || !v.isAdult()) {
                continue;
            }
            String bound = v.getPersistentDataContainer().get(keyWorkstation, PersistentDataType.STRING);
            if (coordKey.equals(bound)) {
                // Already bound to this exact coordinate (e.g., replaced station for a locked villager)
                return;
            }
            if (v.getProfession() != Villager.Profession.NONE || v.getVillagerExperience() > 0 || v.isTrading()) {
                continue;
            }
            double distSq = v.getLocation().distanceSquared(blockCenter);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestCandidate = v;
            }
        }

        if (bestCandidate == null) {
            return;
        }

        Villager target = bestCandidate;
        Player actor = event.getPlayer();
        Runnable assignTask = () -> {
            if (!target.isValid() || !isQuiet(target) || !target.isAdult()) {
                return;
            }
            if (target.getProfession() != Villager.Profession.NONE || target.getVillagerExperience() > 0 || target.isTrading()) {
                return;
            }
            target.setProfession(profession);
            target.setVillagerLevel(1);
            target.resetOffers();
            setBoundWorkstation(target.getPersistentDataContainer(), placed);
            facePlayer(target, actor);

            Location vLoc = target.getLocation().add(0.0, 1.3, 0.0);
            target.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, vLoc, 6, 0.3, 0.3, 0.3, 0.02);
            target.getWorld().playSound(vLoc, Sound.ENTITY_VILLAGER_YES, 0.65f, 1.1f);
        };

        if (Bukkit.isOwnedByCurrentRegion(target)) {
            assignTask.run();
        } else {
            target.getScheduler().execute(plugin, assignTask, null, 0L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorkstationBreak(BlockBreakEvent event) {
        if (!enabled) {
            return;
        }
        Block broken = event.getBlock();
        if (isExcludedWorld(broken.getWorld())) {
            return;
        }
        Villager.Profession profession = WORKSTATION_TO_PROFESSION.get(broken.getType());
        if (profession == null) {
            return;
        }

        Location blockCenter = broken.getLocation().add(0.5, 0.5, 0.5);
        String coordKey = encodeCoords(broken);

        Collection<Entity> nearby = broken.getWorld().getNearbyEntities(
            blockCenter, WORKSTATION_RADIUS + 1.0, WORKSTATION_RADIUS + 1.0, WORKSTATION_RADIUS + 1.0,
            e -> e instanceof Villager
        );

        // First look for a quiet villager explicitly bound to this exact workstation block
        Villager boundOwner = null;
        Villager fallbackUnbound = null;
        double bestFallbackDistSq = Double.MAX_VALUE;

        for (Entity entity : nearby) {
            Villager v = (Villager) entity;
            if (!isQuiet(v) || !v.isAdult()) {
                continue;
            }
            String bound = v.getPersistentDataContainer().get(keyWorkstation, PersistentDataType.STRING);
            if (coordKey.equals(bound)) {
                boundOwner = v;
                break;
            }
            if (bound == null && v.getProfession() == profession && v.getVillagerExperience() == 0) {
                double distSq = v.getLocation().distanceSquared(blockCenter);
                if (distSq < bestFallbackDistSq) {
                    bestFallbackDistSq = distSq;
                    fallbackUnbound = v;
                }
            }
        }

        Villager target = boundOwner != null ? boundOwner : fallbackUnbound;
        if (target == null) {
            return;
        }

        boolean wasExplicitlyBound = (boundOwner != null);
        Runnable clearTask = () -> {
            if (!target.isValid() || !isQuiet(target)) {
                return;
            }
            PersistentDataContainer pdc = target.getPersistentDataContainer();
            pdc.remove(keyWorkstation);

            // Locked villagers (traded at least once) never lose their profession or offers
            if (target.getVillagerExperience() > 0) {
                return;
            }
            if (target.getProfession() != profession) {
                return;
            }
            // If unbound fallback, only reset if no other matching workstation still remains right next to them
            if (!wasExplicitlyBound && hasOtherMatchingWorkstation(target, profession, broken)) {
                return;
            }

            if (target.isTrading() && target.getTrader() != null) {
                target.getTrader().closeInventory();
            }
            target.setProfession(Villager.Profession.NONE);
            target.setVillagerLevel(1);
            target.resetOffers();

            Location vLoc = target.getLocation().add(0.0, 1.3, 0.0);
            target.getWorld().spawnParticle(Particle.SMOKE, vLoc, 5, 0.25, 0.25, 0.25, 0.01);
        };

        if (Bukkit.isOwnedByCurrentRegion(target)) {
            clearTask.run();
        } else {
            target.getScheduler().execute(plugin, clearTask, null, 0L);
        }
    }

    // -------------------------------------------------------------------------
    // Chunk load / transformation / death hygiene
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (!enabled || isExcludedWorld(event.getWorld())) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Villager villager && isQuiet(villager)) {
                // Recover cleanly if server shut down mid-post-trade wake window
                removeHoldModifier(villager);
                if (villager.isAware()) {
                    villager.setAware(false);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTransform(EntityTransformEvent event) {
        if (!(event.getEntity() instanceof Villager villager)) {
            return;
        }
        UUID id = villager.getUniqueId();
        tradedVillagers.remove(id);
        wakeGenerations.remove(id);
        if (!isQuiet(villager)) {
            return;
        }
        // Ensure ZombieVillager / Witch produced by infection or lightning has normal AI restored
        for (Entity transformed : event.getTransformedEntities()) {
            if (transformed instanceof Mob mob) {
                mob.getPersistentDataContainer().remove(keyQuiet);
                mob.getPersistentDataContainer().remove(keyWorkstation);
                removeHoldModifier(mob);
                mob.setAware(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        if (event.getEntity() instanceof Villager villager) {
            UUID id = villager.getUniqueId();
            tradedVillagers.remove(id);
            wakeGenerations.remove(id);
        }
    }

    // -------------------------------------------------------------------------
    // Lazy vanilla-fair restock & workstation helpers
    // -------------------------------------------------------------------------

    private void tryLazyRestock(Villager villager) {
        Villager.Profession profession = villager.getProfession();
        if (profession == Villager.Profession.NONE || profession == Villager.Profession.NITWIT) {
            return;
        }
        if (!anyRecipeNeedsRestock(villager)) {
            return;
        }

        World world = villager.getWorld();
        long fullTime = world.getFullTime();
        long currentDay = fullTime / TICKS_PER_DAY;

        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        long lastDay = pdc.getOrDefault(keyLastRestockDay, PersistentDataType.LONG, -1L);
        int savedRestocks = pdc.getOrDefault(keyRestocksToday, PersistentDataType.INTEGER, 0);
        long lastTick = pdc.getOrDefault(keyLastRestockTick, PersistentDataType.LONG, -MIN_RESTOCK_INTERVAL_TICKS);

        boolean newDay = (currentDay != lastDay);
        if (newDay) {
            savedRestocks = 0;
            villager.setRestocksToday(0);
        }

        int effectiveRestocks = Math.max(savedRestocks, villager.getRestocksToday());
        if (effectiveRestocks >= MAX_RESTOCKS_PER_DAY) {
            return;
        }
        if (!newDay && (fullTime - lastTick) < MIN_RESTOCK_INTERVAL_TICKS) {
            return;
        }

        if (!ensureHasMatchingWorkstation(villager, profession)) {
            return;
        }

        villager.restock();
        pdc.set(keyLastRestockDay, PersistentDataType.LONG, currentDay);
        pdc.set(keyRestocksToday, PersistentDataType.INTEGER, effectiveRestocks + 1);
        pdc.set(keyLastRestockTick, PersistentDataType.LONG, fullTime);

        Location vLoc = villager.getLocation().add(0.0, 1.3, 0.0);
        world.spawnParticle(Particle.HAPPY_VILLAGER, vLoc, 5, 0.25, 0.25, 0.25, 0.02);
    }

    private boolean ensureHasMatchingWorkstation(Villager villager, Villager.Profession profession) {
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        World world = villager.getWorld();

        // 1) Fast path: check already-bound workstation block
        String bound = pdc.get(keyWorkstation, PersistentDataType.STRING);
        if (bound != null) {
            int[] coords = decodeCoords(bound);
            if (coords != null) {
                Location vLoc = villager.getLocation();
                if (Math.abs(coords[0] - vLoc.getBlockX()) <= WORKSTATION_RADIUS + 1
                    && Math.abs(coords[1] - vLoc.getBlockY()) <= WORKSTATION_RADIUS + 1
                    && Math.abs(coords[2] - vLoc.getBlockZ()) <= WORKSTATION_RADIUS + 1
                    && Bukkit.isOwnedByCurrentRegion(world, coords[0] >> 4, coords[2] >> 4)
                    && world.isChunkLoaded(coords[0] >> 4, coords[2] >> 4)) {
                    Block b = world.getBlockAt(coords[0], coords[1], coords[2]);
                    if (WORKSTATION_TO_PROFESSION.get(b.getType()) == profession) {
                        return true;
                    }
                }
            }
            pdc.remove(keyWorkstation);
        }

        // 2) Search radius 2 for an unclaimed matching workstation and bind it
        Block found = findUnclaimedWorkstationNearby(villager, profession);
        if (found != null) {
            setBoundWorkstation(pdc, found);
            return true;
        }
        return false;
    }

    private @Nullable Block findUnclaimedWorkstationNearby(Villager villager, Villager.Profession profession) {
        World world = villager.getWorld();
        Location vLoc = villager.getLocation();
        int vx = vLoc.getBlockX();
        int vy = vLoc.getBlockY();
        int vz = vLoc.getBlockZ();

        Set<String> claimedByOthers = new HashSet<>();
        for (Entity entity : world.getNearbyEntities(vLoc, WORKSTATION_RADIUS + 2.5, WORKSTATION_RADIUS + 2.0, WORKSTATION_RADIUS + 2.5,
            e -> e instanceof Villager && !e.getUniqueId().equals(villager.getUniqueId()))) {
            Villager other = (Villager) entity;
            if (isQuiet(other)) {
                String otherBound = other.getPersistentDataContainer().get(keyWorkstation, PersistentDataType.STRING);
                if (otherBound != null) {
                    claimedByOthers.add(otherBound);
                }
            }
        }

        Block best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -WORKSTATION_RADIUS; dx <= WORKSTATION_RADIUS; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -WORKSTATION_RADIUS; dz <= WORKSTATION_RADIUS; dz++) {
                    int bx = vx + dx;
                    int by = vy + dy;
                    int bz = vz + dz;
                    if (!Bukkit.isOwnedByCurrentRegion(world, bx >> 4, bz >> 4)
                        || !world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        continue;
                    }
                    Block block = world.getBlockAt(bx, by, bz);
                    if (WORKSTATION_TO_PROFESSION.get(block.getType()) != profession) {
                        continue;
                    }
                    String key = encodeCoords(block);
                    if (claimedByOthers.contains(key)) {
                        continue;
                    }
                    double distSq = block.getLocation().add(0.5, 0.5, 0.5).distanceSquared(vLoc);
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        best = block;
                    }
                }
            }
        }
        return best;
    }

    private boolean hasOtherMatchingWorkstation(Villager villager, Villager.Profession profession, Block excluding) {
        World world = villager.getWorld();
        Location vLoc = villager.getLocation();
        int vx = vLoc.getBlockX();
        int vy = vLoc.getBlockY();
        int vz = vLoc.getBlockZ();
        for (int dx = -WORKSTATION_RADIUS; dx <= WORKSTATION_RADIUS; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -WORKSTATION_RADIUS; dz <= WORKSTATION_RADIUS; dz++) {
                    int bx = vx + dx;
                    int by = vy + dy;
                    int bz = vz + dz;
                    if (bx == excluding.getX() && by == excluding.getY() && bz == excluding.getZ()) {
                        continue;
                    }
                    if (!Bukkit.isOwnedByCurrentRegion(world, bx >> 4, bz >> 4)
                        || !world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        continue;
                    }
                    if (WORKSTATION_TO_PROFESSION.get(world.getBlockAt(bx, by, bz).getType()) == profession) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean anyRecipeNeedsRestock(Villager villager) {
        for (MerchantRecipe recipe : villager.getRecipes()) {
            if (recipe.getUses() > 0) {
                return true;
            }
        }
        return false;
    }

    private boolean isQuiet(Villager villager) {
        Byte flag = villager.getPersistentDataContainer().get(keyQuiet, PersistentDataType.BYTE);
        return flag != null && flag == (byte) 1;
    }

    private void applyHoldModifier(Mob mob) {
        AttributeInstance attr = mob.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attr == null) {
            return;
        }
        attr.removeModifier(keyFreezeSpeedMod);
        attr.addTransientModifier(new AttributeModifier(
            keyFreezeSpeedMod,
            -1.0,
            AttributeModifier.Operation.MULTIPLY_SCALAR_1,
            EquipmentSlotGroup.ANY
        ));
    }

    private void removeHoldModifier(Mob mob) {
        AttributeInstance attr = mob.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attr != null) {
            attr.removeModifier(keyFreezeSpeedMod);
        }
    }

    private static void facePlayer(Villager villager, Player player) {
        Location vLoc = villager.getLocation();
        Location pLoc = player.getLocation();
        double dx = pLoc.getX() - vLoc.getX();
        double dz = pLoc.getZ() - vLoc.getZ();
        if (dx * dx + dz * dz < 1.0e-4) {
            return;
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        villager.setRotation(yaw, 0.0f);
    }

    private void setBoundWorkstation(PersistentDataContainer pdc, Block block) {
        pdc.set(keyWorkstation, PersistentDataType.STRING, encodeCoords(block));
    }

    private static String encodeCoords(Block block) {
        return block.getX() + "," + block.getY() + "," + block.getZ();
    }

    private static int @Nullable [] decodeCoords(String encoded) {
        String[] parts = encoded.split(",");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new int[]{
                Integer.parseInt(parts[0]),
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2])
            };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private boolean isExcludedWorld(@Nullable World world) {
        if (world == null) {
            return true;
        }
        if (pastPortal != null && pastPortal.isPastWorld(world)) {
            return true;
        }
        return blacklistedWorlds.contains(world.getName().toLowerCase(Locale.ROOT));
    }
}

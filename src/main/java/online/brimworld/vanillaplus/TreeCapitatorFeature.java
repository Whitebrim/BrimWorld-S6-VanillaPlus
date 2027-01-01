package online.brimworld.vanillaplus;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Orientable;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.RayTraceResult;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class TreeCapitatorFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private static final int MAX_LOGS = 1024;
    private static final int MAX_HORIZONTAL_RADIUS = 48;
    private static final int MAX_VERTICAL_SPAN = 64;
    private static final int MIN_NATURAL_LEAVES_TOTAL = 6;
    private static final int MIN_NATURAL_LEAVES_PER_SPECIES = 2;
    private static final int MAX_SOFT_MANMADE_TOUCHES = 2;
    private static final int MAX_TRACKED_PLACED_LOGS_PER_CHUNK = 4096;

    private static final BlockFace[] CARDINAL_6 = {
        BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN
    };

    private static final Set<Material> NATURAL_LOGS = EnumSet.of(
        Material.OAK_LOG,
        Material.SPRUCE_LOG,
        Material.BIRCH_LOG,
        Material.JUNGLE_LOG,
        Material.ACACIA_LOG,
        Material.DARK_OAK_LOG,
        Material.MANGROVE_LOG,
        Material.CHERRY_LOG,
        Material.PALE_OAK_LOG,
        Material.POPLAR_LOG,
        Material.CRIMSON_STEM,
        Material.WARPED_STEM
    );

    private static final Set<Material> AXES = EnumSet.of(
        Material.WOODEN_AXE,
        Material.STONE_AXE,
        Material.COPPER_AXE,
        Material.IRON_AXE,
        Material.GOLDEN_AXE,
        Material.DIAMOND_AXE,
        Material.NETHERITE_AXE
    );

    private static final Set<Material> OVERWORLD_SOILS = EnumSet.of(
        Material.DIRT,
        Material.GRASS_BLOCK,
        Material.PODZOL,
        Material.COARSE_DIRT,
        Material.ROOTED_DIRT,
        Material.MYCELIUM,
        Material.MOSS_BLOCK,
        Material.PALE_MOSS_BLOCK,
        Material.MUD,
        Material.MUDDY_MANGROVE_ROOTS
    );

    private static final Set<Material> NETHER_FUNGUS_SOILS = EnumSet.of(
        Material.CRIMSON_NYLIUM,
        Material.WARPED_NYLIUM,
        Material.MYCELIUM,
        Material.PODZOL,
        Material.DIRT,
        Material.GRASS_BLOCK,
        Material.COARSE_DIRT,
        Material.ROOTED_DIRT,
        Material.MOSS_BLOCK,
        Material.MUD,
        Material.SOUL_SOIL
    );

    private static final Map<Material, Material> LOG_TO_SAPLING = new EnumMap<>(Material.class);
    private static final Map<Material, Set<Material>> LOG_TO_LEAVES = new EnumMap<>(Material.class);

    static {
        LOG_TO_SAPLING.put(Material.OAK_LOG, Material.OAK_SAPLING);
        LOG_TO_SAPLING.put(Material.SPRUCE_LOG, Material.SPRUCE_SAPLING);
        LOG_TO_SAPLING.put(Material.BIRCH_LOG, Material.BIRCH_SAPLING);
        LOG_TO_SAPLING.put(Material.JUNGLE_LOG, Material.JUNGLE_SAPLING);
        LOG_TO_SAPLING.put(Material.ACACIA_LOG, Material.ACACIA_SAPLING);
        LOG_TO_SAPLING.put(Material.DARK_OAK_LOG, Material.DARK_OAK_SAPLING);
        LOG_TO_SAPLING.put(Material.MANGROVE_LOG, Material.MANGROVE_PROPAGULE);
        LOG_TO_SAPLING.put(Material.CHERRY_LOG, Material.CHERRY_SAPLING);
        LOG_TO_SAPLING.put(Material.PALE_OAK_LOG, Material.PALE_OAK_SAPLING);
        LOG_TO_SAPLING.put(Material.POPLAR_LOG, Material.POPLAR_SAPLING);
        LOG_TO_SAPLING.put(Material.CRIMSON_STEM, Material.CRIMSON_FUNGUS);
        LOG_TO_SAPLING.put(Material.WARPED_STEM, Material.WARPED_FUNGUS);

        LOG_TO_LEAVES.put(Material.OAK_LOG, EnumSet.of(Material.OAK_LEAVES, Material.AZALEA_LEAVES, Material.FLOWERING_AZALEA_LEAVES));
        LOG_TO_LEAVES.put(Material.SPRUCE_LOG, EnumSet.of(Material.SPRUCE_LEAVES));
        LOG_TO_LEAVES.put(Material.BIRCH_LOG, EnumSet.of(Material.BIRCH_LEAVES));
        LOG_TO_LEAVES.put(Material.JUNGLE_LOG, EnumSet.of(Material.JUNGLE_LEAVES));
        LOG_TO_LEAVES.put(Material.ACACIA_LOG, EnumSet.of(Material.ACACIA_LEAVES));
        LOG_TO_LEAVES.put(Material.DARK_OAK_LOG, EnumSet.of(Material.DARK_OAK_LEAVES));
        LOG_TO_LEAVES.put(Material.MANGROVE_LOG, EnumSet.of(Material.MANGROVE_LEAVES));
        LOG_TO_LEAVES.put(Material.CHERRY_LOG, EnumSet.of(Material.CHERRY_LEAVES));
        LOG_TO_LEAVES.put(Material.PALE_OAK_LOG, EnumSet.of(Material.PALE_OAK_LEAVES));
        LOG_TO_LEAVES.put(Material.POPLAR_LOG, EnumSet.of(
            Material.ORANGE_POPLAR_LEAVES,
            Material.RED_POPLAR_LEAVES,
            Material.YELLOW_POPLAR_LEAVES
        ));
        LOG_TO_LEAVES.put(Material.CRIMSON_STEM, EnumSet.of(Material.NETHER_WART_BLOCK, Material.SHROOMLIGHT));
        LOG_TO_LEAVES.put(Material.WARPED_STEM, EnumSet.of(Material.WARPED_WART_BLOCK, Material.SHROOMLIGHT));
    }

    private final BrimVanillaPlusPlugin plugin;
    private final CoreProtectHook coreProtect;
    private final NamespacedKey speedModifierKey;
    private final NamespacedKey placedLogsKey;
    private final Map<UUID, ActiveMining> activeMining = new ConcurrentHashMap<>();
    private final Set<Long> internalBreakGuard = ConcurrentHashMap.newKeySet();

    public TreeCapitatorFeature(BrimVanillaPlusPlugin plugin, CoreProtectHook coreProtect) {
        this.plugin = plugin;
        this.coreProtect = coreProtect;
        this.speedModifierKey = new NamespacedKey(plugin, "treecapitator_speed");
        this.placedLogsKey = new NamespacedKey(plugin, "placed_natural_logs");
    }

    public void start() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().run(plugin, t -> clearSlowdown(player), null);
        }
    }

    public void stop() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            clearSlowdown(player);
        }
        for (ActiveMining state : activeMining.values()) {
            if (state.watchdog != null) {
                state.watchdog.cancel();
            }
        }
        activeMining.clear();
        internalBreakGuard.clear();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        clearSlowdown(event.getEntity());
    }

    @EventHandler
    public void onSlotChange(PlayerItemHeldEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler
    public void onSwapHand(PlayerSwapHandItemsEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler
    public void onSneakToggle(PlayerToggleSneakEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLogPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (NATURAL_LOGS.contains(placed.getType())) {
            markPlayerPlacedLog(placed);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLogBreakCleanup(BlockBreakEvent event) {
        Block broken = event.getBlock();
        if (NATURAL_LOGS.contains(broken.getType())) {
            unmarkPlayerPlacedLog(broken);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        World world = event.getWorld();
        for (BlockState state : event.getBlocks()) {
            if (!NATURAL_LOGS.contains(state.getType())) {
                continue;
            }
            int cx = state.getX() >> 4;
            int cz = state.getZ() >> 4;
            if (Bukkit.isOwnedByCurrentRegion(world, cx, cz) && world.isChunkLoaded(cx, cz)) {
                unmarkPlayerPlacedLog(world.getBlockAt(state.getX(), state.getY(), state.getZ()));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDamage(BlockDamageEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlock();
        ItemStack tool = event.getItemInHand();

        if (!isEligible(player, block, tool)) {
            clearSlowdown(player);
            return;
        }

        // Reuse fresh scan if player is already damaging this exact block with the same axe
        ActiveMining existing = activeMining.get(player.getUniqueId());
        if (existing != null
            && existing.isSameBlock(block)
            && existing.toolType == tool.getType()
            && (System.currentTimeMillis() - existing.scannedAtMs) < 1500L) {
            return;
        }

        TreeCluster cluster = scanTreeCluster(block);
        if (cluster == null || cluster.logs.size() <= 1) {
            clearSlowdown(player);
            return;
        }

        int effectiveCount = computeEffectiveLogCount(cluster.logs.size(), tool);
        if (effectiveCount <= 1) {
            clearSlowdown(player);
            return;
        }

        applySlowdown(player, block, tool.getType(), effectiveCount, cluster.logs.size());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockDamageAbort(BlockDamageAbortEvent event) {
        clearSlowdown(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block origin = event.getBlock();
        long blockKey = packPos(origin.getX(), origin.getY(), origin.getZ());
        if (internalBreakGuard.contains(blockKey)) {
            return;
        }

        Player player = event.getPlayer();
        ItemStack tool = player.getInventory().getItemInMainHand();
        ActiveMining mining = activeMining.get(player.getUniqueId());

        // Always remove break-speed slowdown immediately upon breaking any block
        clearSlowdown(player);

        if (!isEligible(player, origin, tool)) {
            return;
        }

        // Require a continuous, uninterrupted slowed TreeCapitator mining session on this exact block.
        // Prevents holding Shift to mine 99% at 1x speed and releasing Shift right before breaking.
        if (mining == null || !mining.isSameBlock(origin) || mining.toolType != tool.getType()) {
            return;
        }

        TreeCluster cluster = scanTreeCluster(origin);
        if (cluster == null || cluster.logs.size() <= 1) {
            return;
        }

        // Prepare durability accounting (vanilla consumes 1 durability for `origin` right after this event)
        ItemMeta meta = tool.getItemMeta();
        if (!(meta instanceof Damageable damageable)) {
            return;
        }
        int maxDurability = tool.getType().getMaxDurability();
        int currentDamage = damageable.getDamage();
        int unbreakingLevel = tool.getEnchantmentLevel(Enchantment.UNBREAKING);

        // Sort extra logs top-to-bottom so if axe durability runs out, the crown breaks first
        List<Block> extraLogs = new ArrayList<>(cluster.logs.size() - 1);
        for (Block b : cluster.logs) {
            if (!b.equals(origin)) {
                extraLogs.add(b);
            }
        }
        extraLogs.sort(Comparator.comparingInt(Block::getY).reversed());

        // Determine legitimate tree roots BEFORE breaking any blocks (since extraLogs breaks top-to-bottom).
        // Prevents sapling dupes from player-built log strips touching a natural tree.
        Set<Long> eligibleRootKeys = computeEligibleRootKeys(cluster);

        // Track replant candidates (only legitimate roots that are actually broken)
        List<ReplantTarget> replants = new ArrayList<>();
        addReplantIfEligibleRoot(origin, origin.getType(), eligibleRootKeys, replants);

        // Pick at most one representative log per 8x8x8 spatial cell to fire a synthetic BlockBreakEvent
        // so FastLeafDecay triggers across the entire canopy of tall trees and wide tree farms.
        Set<Long> triggeredDecayCells = new HashSet<>();
        triggeredDecayCells.add(packCell(origin.getX(), origin.getY(), origin.getZ()));

        int extraBroken = 0;
        int newDamage = currentDamage;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        String playerName = player.getName();

        for (Block log : extraLogs) {
            if (!NATURAL_LOGS.contains(log.getType())) {
                continue;
            }
            // Reserve 1 durability point for the original block broken by vanilla
            if (maxDurability > 0 && newDamage >= maxDurability - 1) {
                break;
            }

            Material logMat = log.getType();
            BlockData oldData = log.getBlockData().clone();
            Location logLoc = log.getLocation();

            long cell = packCell(log.getX(), log.getY(), log.getZ());
            boolean firedSyntheticEvent = false;
            if (triggeredDecayCells.add(cell)) {
                long key = packPos(log.getX(), log.getY(), log.getZ());
                internalBreakGuard.add(key);
                try {
                    BlockBreakEvent notifyEvent = new BlockBreakEvent(log, player);
                    Bukkit.getPluginManager().callEvent(notifyEvent);
                    if (notifyEvent.isCancelled()) {
                        continue;
                    }
                    firedSyntheticEvent = true;
                } finally {
                    internalBreakGuard.remove(key);
                }
            }

            // Break in-place so items drop exactly where each log stood (no magnetizing)
            boolean broken = log.breakNaturally(tool);
            if (!broken) {
                continue;
            }

            if (!firedSyntheticEvent) {
                coreProtect.logRemoval(playerName, logLoc, oldData);
            }

            extraBroken++;
            player.incrementStatistic(Statistic.MINE_BLOCK, logMat);
            addReplantIfEligibleRoot(log, logMat, eligibleRootKeys, replants);

            if (maxDurability > 0 && !meta.isUnbreakable()) {
                if (unbreakingLevel <= 0 || rng.nextInt(unbreakingLevel + 1) == 0) {
                    newDamage++;
                }
            }
        }

        if (extraBroken > 0) {
            // Apply exact vanilla durability spend across all extra broken logs
            if (maxDurability > 0 && !meta.isUnbreakable() && newDamage != currentDamage) {
                damageable.setDamage(Math.min(newDamage, maxDurability - 1));
                tool.setItemMeta(meta);
                player.getInventory().setItemInMainHand(tool);
            }

            // Apply exact vanilla hunger exhaustion (0.005f per broken block; origin is already applied by vanilla)
            player.setExhaustion(player.getExhaustion() + (0.005f * extraBroken));

            // Subtle wood-fall sound
            origin.getWorld().playSound(origin.getLocation().add(0.5, 0.5, 0.5), Sound.BLOCK_WOOD_BREAK, 0.85f, 0.85f);
        }

        // Schedule auto-replant 1 tick later on each root's exact region
        if (!replants.isEmpty()) {
            for (ReplantTarget target : replants) {
                Location spotLoc = target.location;
                Material sapling = target.sapling;
                Material expectedLog = target.originalLog;
                Bukkit.getRegionScheduler().runDelayed(plugin, spotLoc, task -> {
                    Block spot = spotLoc.getBlock();
                    if (!spot.getType().isAir()) {
                        return;
                    }
                    Block below = spot.getRelative(BlockFace.DOWN);
                    if (!isValidReplantSoil(expectedLog, below.getType())) {
                        return;
                    }
                    spot.setType(sapling, true);
                    coreProtect.logPlacement(playerName, spotLoc, spot.getBlockData());
                }, 1L);
            }
        }
    }

    private boolean isEligible(Player player, Block block, ItemStack tool) {
        if (player == null || block == null || tool == null) {
            return false;
        }
        if (player.getGameMode() != GameMode.SURVIVAL) {
            return false;
        }
        if (player.isSneaking()) {
            return false;
        }
        if (!player.hasPermission("brimvanillaplus.treecapitator")) {
            return false;
        }
        if (!AXES.contains(tool.getType())) {
            return false;
        }
        return NATURAL_LOGS.contains(block.getType());
    }

    private int computeEffectiveLogCount(int totalLogs, ItemStack tool) {
        if (tool == null || !tool.hasItemMeta() || !(tool.getItemMeta() instanceof Damageable dmg)) {
            return totalLogs;
        }
        if (tool.getItemMeta().isUnbreakable()) {
            return totalLogs;
        }
        int maxDur = tool.getType().getMaxDurability();
        if (maxDur <= 0) {
            return totalLogs;
        }
        int remaining = Math.max(1, maxDur - dmg.getDamage());
        int unbreaking = tool.getEnchantmentLevel(Enchantment.UNBREAKING);
        long expectedCapacity = (long) remaining * (unbreaking + 1);
        return (int) Math.min(totalLogs, Math.max(1L, expectedCapacity));
    }

    private void applySlowdown(Player player, Block block, Material toolType, int effectiveCount, int totalLogs) {
        clearSlowdown(player);

        AttributeInstance attr = player.getAttribute(Attribute.BLOCK_BREAK_SPEED);
        if (attr == null) {
            return;
        }
        // MULTIPLY_SCALAR_1 multiplies speed by (1 + amount) = 1 / effectiveCount
        // => total mining time = single_log_time * effectiveCount for any axe, Efficiency, or Haste level!
        double amount = (1.0 / effectiveCount) - 1.0;
        AttributeModifier mod = new AttributeModifier(
            speedModifierKey,
            amount,
            AttributeModifier.Operation.MULTIPLY_SCALAR_1,
            EquipmentSlotGroup.ANY
        );
        attr.addTransientModifier(mod);

        UUID uuid = player.getUniqueId();
        World world = block.getWorld();
        int bx = block.getX();
        int by = block.getY();
        int bz = block.getZ();

        String suffix = effectiveCount < totalLogs
            ? " <gray>(прочности хватит на ~" + effectiveCount + ")</gray>"
            : "";
        player.sendActionBar(MM.deserialize(
            "<gold>🪓 Рубка дерева:</gold> <yellow>" + totalLogs + "</yellow> <gray>брёвен</gray>"
            + suffix + " <dark_gray>• Shift — 1 блок</dark_gray>"
        ));

        ScheduledTask watchdog = player.getScheduler().runAtFixedRate(
            plugin,
            task -> {
                if (!player.isOnline() || player.isSneaking() || player.getGameMode() != GameMode.SURVIVAL) {
                    clearSlowdown(player);
                    return;
                }
                ItemStack inHand = player.getInventory().getItemInMainHand();
                if (!AXES.contains(inHand.getType())) {
                    clearSlowdown(player);
                    return;
                }
                if (!player.getWorld().equals(world)
                    || player.getLocation().distanceSquared(new Location(world, bx + 0.5, by + 0.5, bz + 0.5)) > 64.0) {
                    clearSlowdown(player);
                    return;
                }
                // Use ignorePassableBlocks=true so pale hanging moss, leaf litter, vines, or grass
                // between the player and the trunk never prematurely cancel an active chop.
                Location eye = player.getEyeLocation();
                RayTraceResult hit = world.rayTraceBlocks(eye, eye.getDirection(), 6.5, FluidCollisionMode.NEVER, true);
                Block target = hit != null ? hit.getHitBlock() : null;
                if (target == null || !target.getWorld().equals(world)
                    || target.getX() != bx || target.getY() != by || target.getZ() != bz
                    || !NATURAL_LOGS.contains(target.getType())) {
                    clearSlowdown(player);
                }
            },
            () -> activeMining.remove(uuid),
            4L,
            4L
        );

        activeMining.put(uuid, new ActiveMining(world.getUID(), bx, by, bz, toolType, System.currentTimeMillis(), watchdog));
    }

    private void clearSlowdown(Player player) {
        if (player == null) {
            return;
        }
        ActiveMining prev = activeMining.remove(player.getUniqueId());
        if (prev != null && prev.watchdog != null) {
            prev.watchdog.cancel();
        }
        AttributeInstance attr = player.getAttribute(Attribute.BLOCK_BREAK_SPEED);
        if (attr != null) {
            attr.removeModifier(speedModifierKey);
        }
    }

    private TreeCluster scanTreeCluster(Block origin) {
        if (isPlayerPlacedLog(origin)) {
            return null;
        }
        World world = origin.getWorld();
        int ox = origin.getX();
        int oy = origin.getY();
        int oz = origin.getZ();

        List<Block> logs = new ArrayList<>();
        Map<Long, Material> logTypesByPos = new HashMap<>();
        Set<Long> verticalAxisPos = new HashSet<>();
        Set<Long> visited = new HashSet<>();
        ArrayDeque<Block> queue = new ArrayDeque<>();

        long originKey = packPos(ox, oy, oz);
        visited.add(originKey);
        queue.add(origin);

        int minY = oy;
        int maxY = oy;
        Set<Material> speciesPresent = EnumSet.noneOf(Material.class);

        while (!queue.isEmpty()) {
            Block current = queue.poll();
            Material mat = current.getType();
            if (!NATURAL_LOGS.contains(mat) || isPlayerPlacedLog(current)) {
                continue;
            }
            int cx = current.getX();
            int cy = current.getY();
            int cz = current.getZ();
            long curKey = packPos(cx, cy, cz);

            logs.add(current);
            logTypesByPos.put(curKey, mat);
            if (isVerticalAxis(current)) {
                verticalAxisPos.add(curKey);
            }
            speciesPresent.add(mat);
            if (logs.size() > MAX_LOGS) {
                return null;
            }

            minY = Math.min(minY, cy);
            maxY = Math.max(maxY, cy);
            if (maxY - minY > MAX_VERTICAL_SPAN) {
                return null;
            }

            for (int dx = -1; dx <= 1; dx++) {
                int nx = cx + dx;
                if (Math.abs(nx - ox) > MAX_HORIZONTAL_RADIUS) {
                    continue;
                }
                for (int dz = -1; dz <= 1; dz++) {
                    int nz = cz + dz;
                    if (Math.abs(nz - oz) > MAX_HORIZONTAL_RADIUS) {
                        continue;
                    }
                    int chunkX = nx >> 4;
                    int chunkZ = nz >> 4;
                    if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
                        continue;
                    }
                    for (int dy = -1; dy <= 1; dy++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        int ny = cy + dy;
                        if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                            continue;
                        }
                        long key = packPos(nx, ny, nz);
                        if (!visited.add(key)) {
                            continue;
                        }
                        Block neighbor = world.getBlockAt(nx, ny, nz);
                        Material neighborMat = neighbor.getType();
                        if (NATURAL_LOGS.contains(neighborMat) && !isPlayerPlacedLog(neighbor)) {
                            // Do not drag leafless horizontal fallen logs of another species into this tree cluster
                            if (neighborMat != mat
                                && !isVerticalAxis(neighbor)
                                && !hasAnyMatchingLeafNear(world, nx, ny, nz, neighborMat)) {
                                continue;
                            }
                            queue.add(neighbor);
                        }
                    }
                }
            }

            // Dark Oak & Pale Oak (DarkOakTrunkPlacer) place 2-4 block vertical side-branch pillars
            // around the trunk base coordinates even after the upper 2x2 trunk leans 1-2 blocks away,
            // leaving a 1-block gap of air/leaves between the crown and those floating branch pillars.
            // Pick up ungrounded same-species canopy branches within Chebyshev distance 2.
            if ((mat == Material.DARK_OAK_LOG || mat == Material.PALE_OAK_LOG)
                && (cy >= minY + 2 || !isNaturalTreeSupport(mat, current.getRelative(BlockFace.DOWN).getType()))
                && hasAnyMatchingLeafNear(world, cx, cy, cz, mat)) {
                for (int dx = -2; dx <= 2; dx++) {
                    int nx = cx + dx;
                    if (Math.abs(nx - ox) > MAX_HORIZONTAL_RADIUS) {
                        continue;
                    }
                    for (int dz = -2; dz <= 2; dz++) {
                        int nz = cz + dz;
                        if (Math.abs(nz - oz) > MAX_HORIZONTAL_RADIUS) {
                            continue;
                        }
                        if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) {
                            continue; // already covered by 26-neighbor loop above
                        }
                        int chunkX = nx >> 4;
                        int chunkZ = nz >> 4;
                        if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
                            continue;
                        }
                        for (int dy = -1; dy <= 1; dy++) {
                            int ny = cy + dy;
                            if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                                continue;
                            }
                            long key = packPos(nx, ny, nz);
                            if (visited.contains(key)) {
                                continue;
                            }
                            Block candidate = world.getBlockAt(nx, ny, nz);
                            if (candidate.getType() != mat || isPlayerPlacedLog(candidate)) {
                                continue;
                            }
                            if (isFloatingCanopyBranch(world, nx, ny, nz, mat)) {
                                visited.add(key);
                                queue.add(candidate);
                            }
                        }
                    }
                }
            }
        }

        if (logs.size() <= 1) {
            return null;
        }

        // === Anti-house & natural tree verification ===
        boolean hasNaturalRoot = false;
        Set<Long> softManMadeCoords = new HashSet<>();

        for (Block log : logs) {
            Material logMat = log.getType();
            Block below = log.getRelative(BlockFace.DOWN);
            if (isNaturalTreeSupport(logMat, below.getType())) {
                hasNaturalRoot = true;
            }

            for (BlockFace face : CARDINAL_6) {
                Block adj = log.getRelative(face);
                Material adjMat = adj.getType();
                if (adjMat.isAir() || NATURAL_LOGS.contains(adjMat)) {
                    continue;
                }
                if (isHardBuildingBlock(adjMat)) {
                    // Unmistakable player build (planks, doors, glass, stairs, slabs, bricks, chests, stripped logs, etc.)
                    return null;
                }
                if (isSoftManMadeBlock(adjMat)) {
                    softManMadeCoords.add(packPos(adj.getX(), adj.getY(), adj.getZ()));
                    if (softManMadeCoords.size() > MAX_SOFT_MANMADE_TOUCHES) {
                        return null;
                    }
                }
            }
        }

        if (!hasNaturalRoot) {
            return null;
        }

        // Count natural (non-persistent!) leaves/canopy blocks within 2 blocks of the cluster
        Map<Material, Integer> leafCountsBySpecies = new EnumMap<>(Material.class);
        for (Material sp : speciesPresent) {
            leafCountsBySpecies.put(sp, 0);
        }
        Set<Long> countedLeaves = new HashSet<>();
        int totalNaturalLeaves = 0;

        for (Block log : logs) {
            int lx = log.getX();
            int ly = log.getY();
            int lz = log.getZ();
            for (int dx = -2; dx <= 2; dx++) {
                int nx = lx + dx;
                for (int dz = -2; dz <= 2; dz++) {
                    int nz = lz + dz;
                    int chunkX = nx >> 4;
                    int chunkZ = nz >> 4;
                    if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
                        continue;
                    }
                    for (int dy = -1; dy <= 2; dy++) {
                        int ny = ly + dy;
                        if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                            continue;
                        }
                        long key = packPos(nx, ny, nz);
                        if (countedLeaves.contains(key)) {
                            continue;
                        }
                        Block candidate = world.getBlockAt(nx, ny, nz);
                        Material cMat = candidate.getType();
                        if (!isNaturalCanopyBlock(candidate, cMat)) {
                            continue;
                        }
                        countedLeaves.add(key);
                        totalNaturalLeaves++;
                        for (Material sp : speciesPresent) {
                            Set<Material> allowedLeaves = LOG_TO_LEAVES.get(sp);
                            if (allowedLeaves != null && allowedLeaves.contains(cMat)) {
                                leafCountsBySpecies.merge(sp, 1, Integer::sum);
                            }
                        }
                    }
                }
            }
        }

        if (totalNaturalLeaves < MIN_NATURAL_LEAVES_TOTAL) {
            return null;
        }
        // Every log species present in the cluster must have its own natural non-persistent canopy nearby.
        // This prevents a spruce/dark-oak log cabin standing underneath a natural oak tree from ever chopping.
        for (Material sp : speciesPresent) {
            if (leafCountsBySpecies.getOrDefault(sp, 0) < MIN_NATURAL_LEAVES_PER_SPECIES) {
                return null;
            }
        }

        return new TreeCluster(logs, logTypesByPos, verticalAxisPos);
    }

    private Set<Long> computeEligibleRootKeys(TreeCluster cluster) {
        Set<Long> roots = new HashSet<>();
        Map<Long, Material> types = cluster.logTypesByPos();
        Set<Long> verticals = cluster.verticalAxisPos();

        for (Block log : cluster.logs()) {
            Material logMat = log.getType();
            if (!LOG_TO_SAPLING.containsKey(logMat)) {
                continue;
            }
            Block below = log.getRelative(BlockFace.DOWN);
            if (!isValidReplantSoil(logMat, below.getType())) {
                continue;
            }
            int x = log.getX();
            int y = log.getY();
            int z = log.getZ();
            long rootKey = packPos(x, y, z);

            // 1. Root block itself must be a vertical trunk log (Axis.Y)
            if (!verticals.contains(rootKey)) {
                continue;
            }

            // 2. Directly above (x, y+1, z) MUST be a vertical trunk log of the same species
            //    (or a natural CREAKING_HEART embedded inside a Pale Oak trunk, with PALE_OAK_LOG above it).
            long up1Key = packPos(x, y + 1, z);
            int curX = x;
            int curY = y + 1;
            int curZ = z;
            World world = log.getWorld();
            if (types.get(up1Key) == logMat && verticals.contains(up1Key)) {
                int[] next = findUpwardTrunkStep(curX, curY, curZ, logMat, types);
                if (next == null) {
                    if (logMat == Material.PALE_OAK_LOG
                        && world.getBlockAt(curX, curY + 1, curZ).getType() == Material.CREAKING_HEART
                        && types.get(packPos(curX, curY + 2, curZ)) == logMat) {
                        curY += 2;
                    } else {
                        continue;
                    }
                } else {
                    curX = next[0];
                    curY = next[1];
                    curZ = next[2];
                }
            } else if (logMat == Material.PALE_OAK_LOG
                && world.getBlockAt(x, y + 1, z).getType() == Material.CREAKING_HEART
                && types.get(packPos(x, y + 2, z)) == logMat) {
                curY = y + 2;
            } else {
                continue;
            }

            // 4. Trace up to the top of this trunk column and verify real natural canopy overhead.
            Set<Material> allowedLeaves = LOG_TO_LEAVES.get(logMat);
            if (allowedLeaves == null || allowedLeaves.isEmpty()) {
                continue;
            }
            int leafHits = countNaturalLeavesNear(world, curX, curY, curZ, allowedLeaves);
            int steps = 0;
            while (leafHits < MIN_NATURAL_LEAVES_PER_SPECIES && steps < MAX_VERTICAL_SPAN) {
                int[] step = findUpwardTrunkStep(curX, curY, curZ, logMat, types);
                if (step == null) {
                    break;
                }
                curX = step[0];
                curY = step[1];
                curZ = step[2];
                steps++;
                leafHits += countNaturalLeavesNear(world, curX, curY, curZ, allowedLeaves);
            }
            if (leafHits < MIN_NATURAL_LEAVES_PER_SPECIES) {
                leafHits += countNaturalLeavesNear(world, curX, curY + 2, curZ, allowedLeaves);
            }
            if (leafHits >= MIN_NATURAL_LEAVES_PER_SPECIES) {
                roots.add(rootKey);
            }
        }
        return roots;
    }

    private static int[] findUpwardTrunkStep(int x, int y, int z, Material logMat, Map<Long, Material> types) {
        int ny = y + 1;
        // Prefer straight up first
        if (types.get(packPos(x, ny, z)) == logMat) {
            return new int[] { x, ny, z };
        }
        // Fallback: 1-block diagonal lean (acacia, cherry, fancy oak)
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (types.get(packPos(x + dx, ny, z + dz)) == logMat) {
                    return new int[] { x + dx, ny, z + dz };
                }
            }
        }
        return null;
    }

    private static boolean hasAnyMatchingLeafNear(World world, int cx, int cy, int cz, Material logMat) {
        Set<Material> allowed = LOG_TO_LEAVES.get(logMat);
        if (allowed == null || allowed.isEmpty()) {
            return false;
        }
        for (int dx = -1; dx <= 1; dx++) {
            int nx = cx + dx;
            for (int dz = -1; dz <= 1; dz++) {
                int nz = cz + dz;
                int chunkX = nx >> 4;
                int chunkZ = nz >> 4;
                if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
                    continue;
                }
                for (int dy = -1; dy <= 2; dy++) {
                    int ny = cy + dy;
                    if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                        continue;
                    }
                    Block b = world.getBlockAt(nx, ny, nz);
                    if (allowed.contains(b.getType()) && isNaturalCanopyBlock(b, b.getType())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Checks whether a dark-oak / pale-oak log is an ungrounded floating canopy branch pillar
     * (generated by DarkOakTrunkPlacer up to 2 blocks off the leaned upper trunk) rather than
     * a separate grounded neighbor tree.
     */
    private static boolean isFloatingCanopyBranch(World world, int x, int y, int z, Material logMat) {
        if (!hasAnyMatchingLeafNear(world, x, y, z, logMat)) {
            return false;
        }
        // Walk down along this vertical log column; a floating side-branch ends in air/leaves within <= 5 blocks
        int minY = world.getMinHeight();
        int curY = y;
        for (int step = 0; step < 6 && curY > minY; step++) {
            Material below = world.getBlockAt(x, curY - 1, z).getType();
            if (below == logMat) {
                curY--;
                continue;
            }
            // If this column rests on tree soil or solid terrain, it's a grounded trunk (another tree), not a floating branch
            if (isNaturalTreeSupport(logMat, below)) {
                return false;
            }
            return below.isAir() || below.name().endsWith("_LEAVES")
                || below == Material.PALE_HANGING_MOSS || below == Material.VINE;
        }
        return false;
    }

    private static int countNaturalLeavesNear(World world, int cx, int cy, int cz, Set<Material> allowedLeaves) {
        int found = 0;
        for (int dx = -2; dx <= 2; dx++) {
            int nx = cx + dx;
            for (int dz = -2; dz <= 2; dz++) {
                int nz = cz + dz;
                int chunkX = nx >> 4;
                int chunkZ = nz >> 4;
                if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
                    continue;
                }
                for (int dy = 0; dy <= 2; dy++) {
                    int ny = cy + dy;
                    if (ny < world.getMinHeight() || ny >= world.getMaxHeight()) {
                        continue;
                    }
                    Block b = world.getBlockAt(nx, ny, nz);
                    Material m = b.getType();
                    if (allowedLeaves.contains(m) && isNaturalCanopyBlock(b, m)) {
                        found++;
                        if (found >= MIN_NATURAL_LEAVES_PER_SPECIES) {
                            return found;
                        }
                    }
                }
            }
        }
        return found;
    }

    private static boolean isVerticalAxis(Block block) {
        BlockData data = block.getBlockData();
        return !(data instanceof Orientable orientable) || orientable.getAxis() == Axis.Y;
    }

    private boolean isPlayerPlacedLog(Block block) {
        if (block == null) {
            return false;
        }
        Chunk chunk = block.getChunk();
        long[] arr = chunk.getPersistentDataContainer().get(placedLogsKey, PersistentDataType.LONG_ARRAY);
        if (arr == null || arr.length == 0) {
            return false;
        }
        long target = packLocalPos(block.getX() & 15, block.getY(), block.getZ() & 15);
        for (long v : arr) {
            if (v == target) {
                return true;
            }
        }
        return false;
    }

    private void markPlayerPlacedLog(Block block) {
        Chunk chunk = block.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        long[] existing = pdc.get(placedLogsKey, PersistentDataType.LONG_ARRAY);
        long target = packLocalPos(block.getX() & 15, block.getY(), block.getZ() & 15);

        if (existing == null || existing.length == 0) {
            pdc.set(placedLogsKey, PersistentDataType.LONG_ARRAY, new long[] { target });
            return;
        }

        // Deduplicate and prune stale entries that are no longer natural logs
        List<Long> kept = new ArrayList<>(Math.min(existing.length + 1, MAX_TRACKED_PLACED_LOGS_PER_CHUNK));
        for (long v : existing) {
            if (v == target) {
                return; // already tracked
            }
            int lx = (int) ((v >>> 4) & 0xFL);
            int lz = (int) (v & 0xFL);
            int y = (int) ((v >>> 8) & 0xFFFFL) - 2048;
            if (y >= block.getWorld().getMinHeight() && y < block.getWorld().getMaxHeight()) {
                if (NATURAL_LOGS.contains(chunk.getBlock(lx, y, lz).getType())) {
                    kept.add(v);
                }
            }
        }
        while (kept.size() >= MAX_TRACKED_PLACED_LOGS_PER_CHUNK) {
            kept.removeFirst();
        }
        kept.add(target);

        long[] out = new long[kept.size()];
        for (int i = 0; i < kept.size(); i++) {
            out[i] = kept.get(i);
        }
        pdc.set(placedLogsKey, PersistentDataType.LONG_ARRAY, out);
    }

    private void unmarkPlayerPlacedLog(Block block) {
        Chunk chunk = block.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        long[] existing = pdc.get(placedLogsKey, PersistentDataType.LONG_ARRAY);
        if (existing == null || existing.length == 0) {
            return;
        }
        long target = packLocalPos(block.getX() & 15, block.getY(), block.getZ() & 15);
        int idx = -1;
        for (int i = 0; i < existing.length; i++) {
            if (existing[i] == target) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return;
        }
        if (existing.length == 1) {
            pdc.remove(placedLogsKey);
            return;
        }
        long[] out = new long[existing.length - 1];
        System.arraycopy(existing, 0, out, 0, idx);
        System.arraycopy(existing, idx + 1, out, idx, existing.length - idx - 1);
        pdc.set(placedLogsKey, PersistentDataType.LONG_ARRAY, out);
    }

    private static long packLocalPos(int lx, int y, int lz) {
        return (((long) (y + 2048) & 0xFFFFL) << 8) | ((lx & 0xFL) << 4) | (lz & 0xFL);
    }

    private static boolean isNaturalCanopyBlock(Block block, Material mat) {
        if (mat == Material.NETHER_WART_BLOCK || mat == Material.WARPED_WART_BLOCK || mat == Material.SHROOMLIGHT) {
            return true;
        }
        BlockData data = block.getBlockData();
        return data instanceof Leaves leaves && !leaves.isPersistent();
    }

    private static boolean isNaturalTreeSupport(Material logMat, Material belowMat) {
        if (logMat == Material.CRIMSON_STEM || logMat == Material.WARPED_STEM) {
            return NETHER_FUNGUS_SOILS.contains(belowMat) || belowMat == Material.NETHERRACK;
        }
        if (logMat == Material.MANGROVE_LOG && belowMat == Material.MANGROVE_ROOTS) {
            return true;
        }
        return OVERWORLD_SOILS.contains(belowMat);
    }

    private static boolean isValidReplantSoil(Material logMat, Material belowMat) {
        if (logMat == Material.CRIMSON_STEM || logMat == Material.WARPED_STEM) {
            return NETHER_FUNGUS_SOILS.contains(belowMat);
        }
        if (logMat == Material.MANGROVE_LOG) {
            return OVERWORLD_SOILS.contains(belowMat) || belowMat == Material.CLAY;
        }
        return OVERWORLD_SOILS.contains(belowMat);
    }

    private static void addReplantIfEligibleRoot(Block logBlock, Material logMat, Set<Long> eligibleRootKeys, List<ReplantTarget> out) {
        long key = packPos(logBlock.getX(), logBlock.getY(), logBlock.getZ());
        if (!eligibleRootKeys.contains(key)) {
            return;
        }
        Material sapling = LOG_TO_SAPLING.get(logMat);
        if (sapling == null) {
            return;
        }
        Block below = logBlock.getRelative(BlockFace.DOWN);
        if (isValidReplantSoil(logMat, below.getType())) {
            out.add(new ReplantTarget(logBlock.getLocation(), logMat, sapling));
        }
    }

    private static boolean isHardBuildingBlock(Material mat) {
        // Explicit natural worldgen exceptions before suffix/prefix checks:
        // PALE_MOSS_CARPET grows directly against Pale Oak trunks in Pale Gardens;
        // MOSS_CARPET grows in Lush Caves/Jungles; NETHER_QUARTZ_ORE in Nether; SMOOTH_BASALT in geodes.
        if (mat == Material.PALE_MOSS_CARPET
            || mat == Material.MOSS_CARPET
            || mat == Material.NETHER_QUARTZ_ORE
            || mat == Material.SMOOTH_BASALT) {
            return false;
        }
        String name = mat.name();
        if (name.startsWith("STRIPPED_")
            || name.endsWith("_PLANKS")
            || name.endsWith("_WOOD")
            || name.endsWith("_HYPHAE")
            || name.endsWith("_STAIRS")
            || name.endsWith("_SLAB")
            || name.endsWith("_DOOR")
            || name.endsWith("_TRAPDOOR")
            || name.endsWith("_BED")
            || name.endsWith("_WOOL")
            || name.endsWith("_CARPET")
            || name.endsWith("_CONCRETE")
            || name.endsWith("_CONCRETE_POWDER")
            || name.endsWith("_GLAZED_TERRACOTTA")
            || name.endsWith("_GLASS")
            || name.endsWith("_GLASS_PANE")
            || name.endsWith("_BANNER")
            || name.endsWith("_SIGN")
            || name.endsWith("_HANGING_SIGN")
            || name.endsWith("_SHULKER_BOX")
            || name.endsWith("_SHELF")
            || name.contains("COPPER_CHEST")
            || name.contains("COPPER_BARS")
            || name.contains("COPPER_CHAIN")
            || name.contains("BRICK")
            || name.startsWith("POLISHED_")
            || name.startsWith("SMOOTH_")
            || name.startsWith("CHISELED_")
            || name.startsWith("CUT_")
            || name.startsWith("WAXED_")
            || name.contains("COPPER_GRATE")
            || name.contains("COPPER_BULB")
            || name.contains("QUARTZ")) {
            return true;
        }
        return switch (mat) {
            case GLASS, GLASS_PANE, TINTED_GLASS,
                CHEST, TRAPPED_CHEST, ENDER_CHEST, BARREL,
                CRAFTING_TABLE, FURNACE, BLAST_FURNACE, SMOKER,
                ANVIL, CHIPPED_ANVIL, DAMAGED_ANVIL,
                ENCHANTING_TABLE, BOOKSHELF, CHISELED_BOOKSHELF, LECTERN,
                JUKEBOX, NOTE_BLOCK, LOOM, CARTOGRAPHY_TABLE, FLETCHING_TABLE,
                SMITHING_TABLE, STONECUTTER, GRINDSTONE, BREWING_STAND, CAULDRON,
                IRON_BARS, BELL, BEACON, CONDUIT, LODESTONE, RESPAWN_ANCHOR,
                SHULKER_BOX, HOPPER, DISPENSER, DROPPER, OBSERVER, PISTON, STICKY_PISTON,
                REDSTONE_LAMP, DAYLIGHT_DETECTOR, TARGET, HAY_BLOCK, DRIED_KELP_BLOCK -> true;
            default -> false;
        };
    }

    private static boolean isSoftManMadeBlock(Material mat) {
        String name = mat.name();
        if (name.endsWith("_FENCE")
            || name.endsWith("_FENCE_GATE")
            || name.endsWith("_WALL")
            || name.endsWith("_BUTTON")
            || name.endsWith("_PRESSURE_PLATE")
            || name.endsWith("_TERRACOTTA")
            || name.contains("TORCH")
            || name.contains("LANTERN")
            || name.endsWith("_CANDLE")) {
            return true;
        }
        return switch (mat) {
            case COBBLESTONE, MOSSY_COBBLESTONE, COBBLED_DEEPSLATE,
                LADDER, SCAFFOLDING, LEVER, FLOWER_POT, CAMPFIRE, SOUL_CAMPFIRE,
                RAIL, POWERED_RAIL, DETECTOR_RAIL, ACTIVATOR_RAIL -> true;
            default -> false;
        };
    }

    private static long packPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    private static long packCell(int x, int y, int z) {
        return packPos(Math.floorDiv(x, 8), Math.floorDiv(y, 8), Math.floorDiv(z, 8));
    }

    private record TreeCluster(
        List<Block> logs,
        Map<Long, Material> logTypesByPos,
        Set<Long> verticalAxisPos
    ) {}

    private record ReplantTarget(Location location, Material originalLog, Material sapling) {}

    private record ActiveMining(
        UUID worldUid,
        int x,
        int y,
        int z,
        Material toolType,
        long scannedAtMs,
        ScheduledTask watchdog
    ) {
        boolean isSameBlock(Block b) {
            return b.getX() == x && b.getY() == y && b.getZ() == z && b.getWorld().getUID().equals(worldUid);
        }
    }
}

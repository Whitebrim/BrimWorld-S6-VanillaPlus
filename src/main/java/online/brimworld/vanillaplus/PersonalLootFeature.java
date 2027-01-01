package online.brimworld.vanillaplus;

import io.papermc.paper.loot.LootContextKeys;
import net.kyori.adventure.text.Component;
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
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Lidded;
import org.bukkit.block.TileState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootContext;
import org.bukkit.loot.LootTable;
import org.bukkit.loot.Lootable;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Folia-native per-player dungeon loot container system (Lootr-like, pure Paper 26.4 API, zero NMS).
 *
 * <p>Architecture & Folia invariants:
 * <ul>
 *   <li>All persistent state lives directly inside each container's {@link PersistentDataContainer}
 *       (block {@link TileState} or {@link StorageMinecart}), so there is no global mutable cache and
 *       data moves/backs up atomically with the world chunks.</li>
 *   <li>For double chests, each half stores its own 27-slot personal loot independently in its own
 *       {@link TileState} PDC. Opening either half stitches both halves into a seamless 54-slot
 *       virtual GUI; shift-breaking one half leaves the other half intact.</li>
 *   <li>Once a player empties all items from a 27-slot container, their serialized item blob is deleted
 *       and replaced by a single UUID entry in {@code personal_loot_empty} to keep chunk NBT tiny.</li>
 *   <li>Every PDC write runs strictly on the container's owning Folia region/entity thread.</li>
 * </ul>
 */
public final class PersonalLootFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final int SINGLE_SIZE = 27;
    private static final int DOUBLE_SIZE = 54;
    private static final long HINT_COOLDOWN_MS = 2000L;

    private final BrimVanillaPlusPlugin plugin;
    private final PastPortalFeature pastPortal;

    private final NamespacedKey keyLootTable;
    private final NamespacedKey keyEmptyPlayers;
    private final String itemKeyPrefix;

    private final boolean enabled;
    private final boolean allowShiftBreak;
    private final boolean preventPuttingItems;
    private final boolean preventExplosions;
    private final boolean preventHoppers;
    private final Set<String> blacklistedWorlds;

    /** Tracks active open virtual inventories by viewer UUID (for forced close on break/shutdown). */
    private final Map<UUID, LootSession> activeSessions = new ConcurrentHashMap<>();
    /** Tracks open viewer count per canonical block key so Lidded open/close works cleanly with multiple players. */
    private final Map<BlockKey, Set<UUID>> blockViewers = new ConcurrentHashMap<>();
    /** Throttles repeated actionbar warnings per player. */
    private final Map<UUID, Long> lastHintAt = new ConcurrentHashMap<>();

    public PersonalLootFeature(BrimVanillaPlusPlugin plugin, PastPortalFeature pastPortal) {
        this.plugin = plugin;
        this.pastPortal = pastPortal;

        this.keyLootTable = new NamespacedKey(plugin, "personal_loot_table");
        this.keyEmptyPlayers = new NamespacedKey(plugin, "personal_loot_empty");
        this.itemKeyPrefix = "personal_loot_items_";

        this.enabled = plugin.getConfig().getBoolean("personal-loot.enabled", true);
        this.allowShiftBreak = plugin.getConfig().getBoolean("personal-loot.allow-shift-break", true);
        this.preventPuttingItems = plugin.getConfig().getBoolean("personal-loot.prevent-putting-items", true);
        this.preventExplosions = plugin.getConfig().getBoolean("personal-loot.prevent-explosions", true);
        this.preventHoppers = plugin.getConfig().getBoolean("personal-loot.prevent-hoppers", true);

        Set<String> bl = new HashSet<>();
        for (String worldName : plugin.getConfig().getStringList("personal-loot.blacklisted-worlds")) {
            if (worldName != null && !worldName.isBlank()) {
                bl.add(worldName.trim().toLowerCase(Locale.ROOT));
            }
        }
        this.blacklistedWorlds = Set.copyOf(bl);
    }

    public void stop() {
        List<LootSession> sessions = new ArrayList<>(activeSessions.values());
        for (LootSession session : sessions) {
            Player viewer = Bukkit.getPlayer(session.viewerId);
            if (viewer != null && viewer.isOnline()) {
                try {
                    if (viewer.getOpenInventory().getTopInventory().getHolder() == session) {
                        viewer.closeInventory();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        activeSessions.clear();
        blockViewers.clear();
        lastHintAt.clear();
    }

    // -------------------------------------------------------------------------
    // Opening containers (Chest / DoubleChest / Barrel / StorageMinecart)
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockInteract(PlayerInteractEvent event) {
        if (!enabled || event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        if (event.useInteractedBlock() == Event.Result.DENY) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null || isExcludedWorld(clicked.getWorld())) {
            return;
        }
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        // Respect vanilla Shift+RMB block/item placement against containers
        if (player.isSneaking() && (!isEmpty(player.getInventory().getItemInMainHand())
            || !isEmpty(player.getInventory().getItemInOffHand()))) {
            return;
        }

        BlockState state = clicked.getState();
        if (!isSupportedBlockState(state)) {
            return;
        }

        // Prevent opening a second virtual loot GUI while one is already active
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof LootSession) {
            event.setCancelled(true);
            return;
        }

        List<Block> halves = resolveBlockHalves(clicked, state);
        if (halves.isEmpty()) {
            return;
        }

        boolean anyLootContainer = false;
        for (Block half : halves) {
            BlockState halfState = half.getState();
            if (isPersonalOrVanillaLootBlock(halfState)) {
                anyLootContainer = true;
                break;
            }
        }
        if (!anyLootContainer) {
            return;
        }

        // Respect vanilla chest lid obstruction (solid block or sitting cat above either half)
        for (Block half : halves) {
            if (half.getState() instanceof Chest chest && chest.isBlocked()) {
                return;
            }
        }

        // Intercept before vanilla unpacks the LootTable into the shared physical inventory
        event.setCancelled(true);

        boolean isDouble = halves.size() == 2;
        ContainerKind kind = isDouble
            ? ContainerKind.DOUBLE_CHEST
            : (state instanceof Barrel ? ContainerKind.BARREL : ContainerKind.CHEST);

        ItemStack[] combined = new ItemStack[isDouble ? DOUBLE_SIZE : SINGLE_SIZE];
        boolean generatedFresh = false;

        for (int i = 0; i < halves.size(); i++) {
            Block half = halves.get(i);
            BlockState freshState = half.getState();
            if (!isSupportedBlockState(freshState)) {
                continue;
            }
            if (isPersonalOrVanillaLootBlock(freshState)) {
                ensureConvertedBlock(freshState);
                freshState = half.getState();
                LoadResult result = loadOrGenerateHalf(freshState, player);
                if (result.freshlyGenerated) {
                    generatedFresh = true;
                }
                System.arraycopy(result.items, 0, combined, i * SINGLE_SIZE, SINGLE_SIZE);
            }
        }

        boolean allEmpty = isAllEmpty(combined);
        Component title = buildTitle(kind, generatedFresh, allEmpty);

        List<Location> halfLocations = new ArrayList<>(halves.size());
        List<BlockKey> halfKeys = new ArrayList<>(halves.size());
        for (Block half : halves) {
            Location loc = half.getLocation();
            halfLocations.add(loc);
            halfKeys.add(BlockKey.of(loc));
        }

        LootSession session = new LootSession(
            player.getUniqueId(),
            kind,
            halfLocations,
            halfKeys,
            null
        );
        Inventory gui = Bukkit.createInventory(session, combined.length, title);
        gui.setContents(combined);
        session.inventory = gui;

        activeSessions.put(player.getUniqueId(), session);
        onBlockViewerOpen(halfLocations.get(0), halfKeys.get(0), player.getUniqueId());
        player.openInventory(gui);

        if (generatedFresh) {
            spawnFirstLootEffects(player, clicked.getLocation().add(0.5, 0.9, 0.5));
        } else if (allEmpty) {
            sendActionBar(player, "<gray>Ты уже забрал весь свой лут из этого контейнера.</gray>");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMinecartInteract(PlayerInteractEntityEvent event) {
        if (!enabled || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Entity clicked = event.getRightClicked();
        if (!(clicked instanceof StorageMinecart minecart)) {
            return;
        }
        if (isExcludedWorld(minecart.getWorld())) {
            return;
        }
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof LootSession) {
            event.setCancelled(true);
            return;
        }
        if (!isPersonalOrVanillaLootMinecart(minecart)) {
            return;
        }

        event.setCancelled(true);
        ensureConvertedMinecart(minecart);

        LoadResult result = loadOrGenerateMinecart(minecart, player);
        boolean allEmpty = isAllEmpty(result.items);
        Component title = buildTitle(ContainerKind.MINECART, result.freshlyGenerated, allEmpty);

        LootSession session = new LootSession(
            player.getUniqueId(),
            ContainerKind.MINECART,
            List.of(),
            List.of(),
            minecart.getUniqueId()
        );
        Inventory gui = Bukkit.createInventory(session, SINGLE_SIZE, title);
        gui.setContents(result.items);
        session.inventory = gui;

        activeSessions.put(player.getUniqueId(), session);
        minecart.getWorld().playSound(minecart.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.5f, 0.95f);
        player.openInventory(gui);

        if (result.freshlyGenerated) {
            spawnFirstLootEffects(player, minecart.getLocation().add(0.0, 0.9, 0.0));
        } else if (allEmpty) {
            sendActionBar(player, "<gray>Ты уже забрал весь свой лут из этой вагонетки.</gray>");
        }
    }

    // -------------------------------------------------------------------------
    // Virtual inventory interaction, anti-putting & immediate persist
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!enabled) {
            return;
        }
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof LootSession session)) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (session.invalidated) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }

        int topSize = top.getSize();
        int rawSlot = event.getRawSlot();
        InventoryAction action = event.getAction();
        ClickType click = event.getClick();

        if (preventPuttingItems) {
            boolean tryingToPut = false;
            if (rawSlot >= 0 && rawSlot < topSize) {
                if (!isEmpty(event.getCursor())
                    && action != InventoryAction.COLLECT_TO_CURSOR
                    && action != InventoryAction.NOTHING) {
                    tryingToPut = true;
                } else if (click == ClickType.NUMBER_KEY) {
                    int btn = event.getHotbarButton();
                    if (btn >= 0 && btn < 9 && !isEmpty(player.getInventory().getItem(btn))) {
                        tryingToPut = true;
                    }
                } else if (click == ClickType.SWAP_OFFHAND) {
                    if (!isEmpty(player.getInventory().getItemInOffHand())) {
                        tryingToPut = true;
                    }
                } else if (action == InventoryAction.PLACE_ALL
                    || action == InventoryAction.PLACE_ONE
                    || action == InventoryAction.PLACE_SOME
                    || action == InventoryAction.SWAP_WITH_CURSOR
                    || (action == InventoryAction.HOTBAR_SWAP
                        && click != ClickType.NUMBER_KEY
                        && click != ClickType.SWAP_OFFHAND)) {
                    tryingToPut = true;
                }
            } else if (rawSlot >= topSize && action == InventoryAction.MOVE_TO_OTHER_INVENTORY) {
                tryingToPut = true;
            }

            if (tryingToPut) {
                event.setCancelled(true);
                sendThrottledHint(player, "<red>В данжевый сундук нельзя класть предметы — можно только забирать.</red>");
                return;
            }
        }

        // Schedule crash-safe sync right after Bukkit applies this click mutation
        if ((rawSlot >= 0 && rawSlot < topSize) || action == InventoryAction.COLLECT_TO_CURSOR) {
            schedulePostClickSync(player, session);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!enabled) {
            return;
        }
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof LootSession session)) {
            return;
        }
        if (session.invalidated) {
            event.setCancelled(true);
            return;
        }
        int topSize = top.getSize();
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot < topSize) {
                if (preventPuttingItems) {
                    event.setCancelled(true);
                    if (event.getWhoClicked() instanceof Player player) {
                        sendThrottledHint(player, "<red>В данжевый сундук нельзя класть предметы — можно только забирать.</red>");
                    }
                    return;
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        Inventory top = event.getInventory();
        if (!(top.getHolder() instanceof LootSession session)) {
            return;
        }
        activeSessions.remove(session.viewerId, session);

        ItemStack[] snapshot = copyContents(top.getContents(), top.getSize());
        if (!session.minecartInvalidated) {
            persistSnapshot(session, snapshot);
        }

        if (session.kind == ContainerKind.MINECART) {
            if (session.minecartId != null) {
                Entity entity = Bukkit.getEntity(session.minecartId);
                if (entity instanceof StorageMinecart cart && cart.isValid()) {
                    cart.getScheduler().execute(plugin, () -> {
                        if (cart.isValid()) {
                            cart.getWorld().playSound(cart.getLocation(), Sound.BLOCK_CHEST_CLOSE, 0.5f, 0.95f);
                        }
                    }, null, 0L);
                }
            }
        } else if (!session.halfLocations.isEmpty()) {
            onBlockViewerClose(session.halfLocations.get(0), session.halfKeys.get(0), session.viewerId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        lastHintAt.remove(id);
        LootSession session = activeSessions.get(id);
        if (session != null && event.getPlayer().getOpenInventory().getTopInventory().getHolder() == session) {
            event.getPlayer().closeInventory();
        }
    }

    // -------------------------------------------------------------------------
    // Breaking, explosions, hoppers, chest merging, structure grow
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!enabled) {
            return;
        }
        Block block = event.getBlock();
        if (isExcludedWorld(block.getWorld())) {
            return;
        }
        BlockState state = block.getState();
        if (!isSupportedBlockState(state) || !isPersonalOrVanillaLootBlock(state)) {
            return;
        }

        Player player = event.getPlayer();
        boolean canBreak = allowShiftBreak
            ? player.isSneaking()
            : (player.isSneaking() && player.hasPermission("brimvanillaplus.admin"));

        if (!canBreak) {
            event.setCancelled(true);
            String msg = allowShiftBreak
                ? "<gold>Это данжевый контейнер с личным лутом для каждого игрока.</gold> <gray>Удерживай <yellow>Shift</yellow>, если точно хочешь сломать.</gray>"
                : "<red>Данжевые контейнеры с личным лутом нельзя ломать.</red>";
            sendThrottledHint(player, msg);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.7f);
            return;
        }

        // If a player cancels or another plugin doesn't cancel, actual drops happen at MONITOR
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreakConfirmed(BlockBreakEvent event) {
        if (!enabled) {
            return;
        }
        Block block = event.getBlock();
        if (isExcludedWorld(block.getWorld())) {
            return;
        }
        BlockState state = block.getState();
        if (!isSupportedBlockState(state) || !isPersonalOrVanillaLootBlock(state)) {
            return;
        }

        // Player confirmed Shift-break (and no protection plugin cancelled it):
        // force-close any active viewers of this block first (leaving surviving double-chest half flushable)
        BlockKey brokenKey = BlockKey.of(block.getLocation());
        closeSessionsForBlock(brokenKey);

        Player player = event.getPlayer();
        ItemStack[] playerDrops = null;
        if (player.getGameMode() != GameMode.CREATIVE) {
            ensureConvertedBlock(state);
            BlockState freshState = block.getState();
            LoadResult res = loadOrGenerateHalf(freshState, player);
            playerDrops = res.items;
        } else {
            // Ensure vanilla LootTable doesn't dump shared loot even in creative
            clearVanillaLootableBlock(state);
        }

        // Drop only this player's unclaimed items naturally; block itself drops via vanilla BlockBreakEvent
        if (playerDrops != null) {
            Location dropLoc = block.getLocation().add(0.5, 0.5, 0.5);
            for (ItemStack item : playerDrops) {
                if (!isEmpty(item)) {
                    block.getWorld().dropItemNaturally(dropLoc, item);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent event) {
        if (!enabled) {
            return;
        }
        Vehicle vehicle = event.getVehicle();
        if (!(vehicle instanceof StorageMinecart minecart)) {
            return;
        }
        if (isExcludedWorld(minecart.getWorld()) || !isPersonalOrVanillaLootMinecart(minecart)) {
            return;
        }

        Entity attacker = event.getAttacker();
        if (!(attacker instanceof Player player)) {
            // Protect mineshaft loot minecarts from creepers/arrows/lava/cactus
            event.setCancelled(true);
            return;
        }

        boolean canBreak = allowShiftBreak
            ? player.isSneaking()
            : (player.isSneaking() && player.hasPermission("brimvanillaplus.admin"));

        if (!canBreak) {
            event.setCancelled(true);
            String msg = allowShiftBreak
                ? "<gold>Это вагонетка с личным лутом для каждого игрока.</gold> <gray>Удерживай <yellow>Shift</yellow>, если точно хочешь сломать.</gray>"
                : "<red>Вагонетки с личным лутом нельзя ломать.</red>";
            sendThrottledHint(player, msg);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.7f);
            return;
        }

    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleDestroyConfirmed(VehicleDestroyEvent event) {
        if (!enabled) {
            return;
        }
        Vehicle vehicle = event.getVehicle();
        if (!(vehicle instanceof StorageMinecart minecart)) {
            return;
        }
        if (isExcludedWorld(minecart.getWorld()) || !isPersonalOrVanillaLootMinecart(minecart)) {
            return;
        }
        if (!(event.getAttacker() instanceof Player player)) {
            return;
        }

        closeSessionsForMinecart(minecart.getUniqueId());

        ItemStack[] playerDrops = null;
        if (player.getGameMode() != GameMode.CREATIVE) {
            ensureConvertedMinecart(minecart);
            LoadResult res = loadOrGenerateMinecart(minecart, player);
            playerDrops = res.items;
        } else {
            minecart.setLootTable(null);
            minecart.getInventory().clear();
        }

        if (playerDrops != null) {
            Location dropLoc = minecart.getLocation().add(0.0, 0.3, 0.0);
            for (ItemStack item : playerDrops) {
                if (!isEmpty(item)) {
                    minecart.getWorld().dropItemNaturally(dropLoc, item);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!enabled) {
            return;
        }
        Block placed = event.getBlockPlaced();
        if (isExcludedWorld(placed.getWorld())) {
            return;
        }

        // 1) Block merging a normal chest into a double chest with a personal/vanilla loot chest
        if (placed.getBlockData() instanceof org.bukkit.block.data.type.Chest chestData
            && chestData.getType() != org.bukkit.block.data.type.Chest.Type.SINGLE) {
            Block partner = findConnectedChestPartner(placed, chestData);
            if (partner != null && Bukkit.isOwnedByCurrentRegion(partner.getLocation())) {
                BlockState partnerState = partner.getState();
                if (isSupportedBlockState(partnerState) && isPersonalOrVanillaLootBlock(partnerState)) {
                    event.setCancelled(true);
                    sendThrottledHint(
                        event.getPlayer(),
                        "<red>Нельзя объединить обычный сундук с данжевым.</red> <gray>Ставь с Shift, чтобы поставить отдельно.</gray>"
                    );
                    return;
                }
            }
        }

        // 2) If a player places a hopper directly underneath an unconverted vanilla loot container,
        // convert that container immediately so the hopper cannot trigger vanilla LootTable unpacking.
        if (preventHoppers && placed.getType() == Material.HOPPER) {
            Block above = placed.getRelative(BlockFace.UP);
            if (Bukkit.isOwnedByCurrentRegion(above.getLocation())) {
                BlockState aboveState = above.getState();
                if (isSupportedBlockState(aboveState) && isVanillaLootable(aboveState)) {
                    ensureConvertedBlock(aboveState);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryMoveItem(InventoryMoveItemEvent event) {
        if (!enabled || !preventHoppers) {
            return;
        }
        if (isLootHolder(event.getSource().getHolder()) || isLootHolder(event.getDestination().getHolder())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onLootGenerate(LootGenerateEvent event) {
        if (!enabled || !preventHoppers) {
            return;
        }
        // Block non-player automation (hoppers, hopper minecarts) from unpacking vanilla LootTables,
        // and preserve the LootTable key in PDC in case NMS already cleared the vanilla tag before firing.
        if (event.getEntity() != null || isExcludedWorld(event.getWorld())) {
            return;
        }
        InventoryHolder holder = event.getInventoryHolder();
        if (holder == null) {
            return;
        }
        String tableKeyStr = event.getLootTable().getKey().asString();
        if (holder instanceof Chest || holder instanceof Barrel) {
            event.setCancelled(true);
            Location loc = ((BlockState) holder).getLocation();
            Bukkit.getRegionScheduler().run(plugin, loc, task -> preserveLootTableOnBlock(loc, tableKeyStr));
        } else if (holder instanceof DoubleChest dc) {
            event.setCancelled(true);
            if (dc.getLeftSide() instanceof BlockState left) {
                Location loc = left.getLocation();
                Bukkit.getRegionScheduler().run(plugin, loc, task -> preserveLootTableOnBlock(loc, tableKeyStr));
            }
            if (dc.getRightSide() instanceof BlockState right) {
                Location loc = right.getLocation();
                Bukkit.getRegionScheduler().run(plugin, loc, task -> preserveLootTableOnBlock(loc, tableKeyStr));
            }
        } else if (holder instanceof StorageMinecart cart) {
            event.setCancelled(true);
            cart.getScheduler().run(plugin, task -> {
                if (!cart.isValid()) {
                    return;
                }
                PersistentDataContainer pdc = cart.getPersistentDataContainer();
                if (!pdc.has(keyLootTable, PersistentDataType.STRING)) {
                    pdc.set(keyLootTable, PersistentDataType.STRING, tableKeyStr);
                }
                cart.setLootTable(null);
                cart.getInventory().clear();
            }, null);
        }
    }

    private void preserveLootTableOnBlock(Location loc, String tableKeyStr) {
        if (!loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            return;
        }
        BlockState bs = loc.getBlock().getState();
        if (!(bs instanceof TileState tile) || !isSupportedBlockState(bs)) {
            return;
        }
        PersistentDataContainer pdc = tile.getPersistentDataContainer();
        if (!pdc.has(keyLootTable, PersistentDataType.STRING)) {
            pdc.set(keyLootTable, PersistentDataType.STRING, tableKeyStr);
        }
        if (bs instanceof Lootable lootable) {
            lootable.setLootTable(null);
        }
        if (bs instanceof Container container) {
            container.getSnapshotInventory().clear();
        }
        tile.update(true, false);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!enabled || !preventExplosions) {
            return;
        }
        if (!event.blockList().isEmpty() && !isExcludedWorld(event.getLocation().getWorld())) {
            protectExplodedBlocks(event.blockList());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!enabled || !preventExplosions) {
            return;
        }
        if (!event.blockList().isEmpty() && !isExcludedWorld(event.getBlock().getWorld())) {
            protectExplodedBlocks(event.blockList());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        if (!enabled || isExcludedWorld(event.getWorld())) {
            return;
        }
        event.getBlocks().removeIf(bs -> {
            Location loc = bs.getLocation();
            if (!Bukkit.isOwnedByCurrentRegion(loc)) {
                return false;
            }
            BlockState live = loc.getBlock().getState();
            return isSupportedBlockState(live) && isPersonalOrVanillaLootBlock(live);
        });
    }

    // -------------------------------------------------------------------------
    // Core PDC conversion, loot generation & serialization
    // -------------------------------------------------------------------------

    private void ensureConvertedBlock(BlockState state) {
        if (!(state instanceof TileState tile) || !(state instanceof Lootable lootable)) {
            return;
        }
        PersistentDataContainer pdc = tile.getPersistentDataContainer();
        if (pdc.has(keyLootTable, PersistentDataType.STRING)) {
            return;
        }
        LootTable table = lootable.getLootTable();
        if (table == null) {
            return;
        }
        pdc.set(keyLootTable, PersistentDataType.STRING, table.getKey().asString());
        lootable.setLootTable(null);
        if (state instanceof Container container) {
            container.getSnapshotInventory().clear();
        }
        tile.update(true, false);
    }

    private void clearVanillaLootableBlock(BlockState state) {
        if (!(state instanceof TileState tile) || !(state instanceof Lootable lootable)) {
            return;
        }
        lootable.setLootTable(null);
        if (state instanceof Container container) {
            container.getSnapshotInventory().clear();
        }
        tile.update(true, false);
    }

    private void ensureConvertedMinecart(StorageMinecart minecart) {
        PersistentDataContainer pdc = minecart.getPersistentDataContainer();
        if (pdc.has(keyLootTable, PersistentDataType.STRING)) {
            return;
        }
        LootTable table = minecart.getLootTable();
        if (table == null) {
            return;
        }
        pdc.set(keyLootTable, PersistentDataType.STRING, table.getKey().asString());
        minecart.setLootTable(null);
        minecart.getInventory().clear();
    }

    private LoadResult loadOrGenerateHalf(BlockState state, Player player) {
        if (!(state instanceof TileState tile)) {
            return new LoadResult(new ItemStack[SINGLE_SIZE], false);
        }
        PersistentDataContainer pdc = tile.getPersistentDataContainer();
        LoadResult result = loadOrGenerateFromPdc(pdc, state.getLocation().add(0.5, 0.5, 0.5), player);
        if (result.dirty) {
            tile.update(true, false);
        }
        return result;
    }

    private LoadResult loadOrGenerateMinecart(StorageMinecart minecart, Player player) {
        return loadOrGenerateFromPdc(minecart.getPersistentDataContainer(), minecart.getLocation(), player);
    }

    private LoadResult loadOrGenerateFromPdc(PersistentDataContainer pdc, Location origin, Player player) {
        UUID playerId = player.getUniqueId();
        NamespacedKey playerKey = playerItemsKey(playerId);

        // 1) Player already has saved remaining items
        byte[] compressed = pdc.get(playerKey, PersistentDataType.BYTE_ARRAY);
        if (compressed != null) {
            ItemStack[] items = deserializeSlots(compressed);
            return new LoadResult(items, false, false);
        }

        // 2) Player already opened and emptied this container completely
        Set<String> emptySet = readEmptySet(pdc);
        if (emptySet.contains(playerId.toString())) {
            return new LoadResult(new ItemStack[SINGLE_SIZE], false, false);
        }

        // 3) First time this player opens this container: roll their unique personal loot once
        String tableStr = pdc.get(keyLootTable, PersistentDataType.STRING);
        ItemStack[] rolled = rollPersonalLoot(tableStr, origin, player);
        writePlayerSlotsToPdc(pdc, playerId, rolled);
        return new LoadResult(rolled, true, true);
    }

    private ItemStack[] rollPersonalLoot(@Nullable String tableKeyString, Location origin, Player player) {
        ItemStack[] result = new ItemStack[SINGLE_SIZE];
        if (tableKeyString == null || tableKeyString.isEmpty()) {
            return result;
        }
        NamespacedKey key = NamespacedKey.fromString(tableKeyString);
        if (key == null) {
            plugin.getLogger().warning("PersonalLoot: некорректный ключ LootTable: " + tableKeyString);
            return result;
        }
        LootTable table = Bukkit.getLootTable(key);
        if (table == null) {
            plugin.getLogger().warning("PersonalLoot: не найдена LootTable: " + tableKeyString);
            return result;
        }

        float luck = 0.0f;
        AttributeInstance luckAttr = player.getAttribute(Attribute.LUCK);
        if (luckAttr != null) {
            luck = (float) luckAttr.getValue();
        }

        LootContext context = LootContext.builder(origin.getWorld())
            .with(LootContextKeys.ORIGIN, origin)
            .with(LootContextKeys.THIS_ENTITY, player)
            .luck(luck)
            .withRandom(new Random(ThreadLocalRandom.current().nextLong()))
            .build();

        Inventory temp = Bukkit.createInventory(null, SINGLE_SIZE);
        try {
            table.fillInventory(temp, context);
            ItemStack[] contents = temp.getContents();
            System.arraycopy(contents, 0, result, 0, Math.min(contents.length, SINGLE_SIZE));
        } catch (Throwable t) {
            plugin.getLogger().warning("PersonalLoot: ошибка генерации лута для " + tableKeyString + ": " + t.getMessage());
        }
        return result;
    }

    private void schedulePostClickSync(Player player, LootSession session) {
        if (session.syncScheduled) {
            return;
        }
        session.syncScheduled = true;
        player.getScheduler().runDelayed(plugin, task -> {
            session.syncScheduled = false;
            if (session.invalidated || session.inventory == null) {
                return;
            }
            if (activeSessions.get(session.viewerId) != session) {
                return;
            }
            ItemStack[] snapshot = copyContents(session.inventory.getContents(), session.inventory.getSize());
            persistSnapshot(session, snapshot);
        }, null, 1L);
    }

    private void persistSnapshot(LootSession session, ItemStack[] snapshot) {
        if (session.kind == ContainerKind.MINECART) {
            if (session.minecartId == null) {
                return;
            }
            Entity entity = Bukkit.getEntity(session.minecartId);
            if (!(entity instanceof StorageMinecart cart) || !cart.isValid()) {
                return;
            }
            ItemStack[] slice = copyRange(snapshot, 0, SINGLE_SIZE);
            Runnable saveTask = () -> {
                if (!cart.isValid()) {
                    return;
                }
                PersistentDataContainer pdc = cart.getPersistentDataContainer();
                if (!pdc.has(keyLootTable, PersistentDataType.STRING)) {
                    return;
                }
                writePlayerSlotsToPdc(pdc, session.viewerId, slice);
            };
            if (Bukkit.isOwnedByCurrentRegion(cart)) {
                saveTask.run();
            } else {
                cart.getScheduler().execute(plugin, saveTask, null, 0L);
            }
            return;
        }

        for (int i = 0; i < session.halfLocations.size(); i++) {
            BlockKey key = session.halfKeys.get(i);
            if (session.brokenKeys.contains(key)) {
                continue;
            }
            Location loc = session.halfLocations.get(i);
            ItemStack[] slice = copyRange(snapshot, i * SINGLE_SIZE, SINGLE_SIZE);
            Runnable saveTask = () -> {
                if (!loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
                    return;
                }
                BlockState bs = loc.getBlock().getState();
                if (!(bs instanceof TileState tile) || !isSupportedBlockState(bs)) {
                    return;
                }
                PersistentDataContainer pdc = tile.getPersistentDataContainer();
                if (!pdc.has(keyLootTable, PersistentDataType.STRING)) {
                    return;
                }
                writePlayerSlotsToPdc(pdc, session.viewerId, slice);
                tile.update(true, false);
            };
            if (Bukkit.isOwnedByCurrentRegion(loc)) {
                saveTask.run();
            } else {
                Bukkit.getRegionScheduler().execute(plugin, loc, saveTask);
            }
        }
    }

    private void writePlayerSlotsToPdc(PersistentDataContainer pdc, UUID playerId, ItemStack[] slots) {
        NamespacedKey playerKey = playerItemsKey(playerId);
        Set<String> emptySet = readEmptySet(pdc);
        String idStr = playerId.toString();

        if (isAllEmpty(slots)) {
            pdc.remove(playerKey);
            if (emptySet.add(idStr)) {
                writeEmptySet(pdc, emptySet);
            }
        } else {
            byte[] encoded = serializeSlots(slots);
            if (encoded != null) {
                pdc.set(playerKey, PersistentDataType.BYTE_ARRAY, encoded);
                if (emptySet.remove(idStr)) {
                    writeEmptySet(pdc, emptySet);
                }
            }
        }
    }

    private byte @Nullable [] serializeSlots(ItemStack[] slots) {
        ItemStack[] normalized = new ItemStack[SINGLE_SIZE];
        for (int i = 0; i < SINGLE_SIZE; i++) {
            ItemStack item = i < slots.length ? slots[i] : null;
            normalized[i] = isEmpty(item) ? ItemStack.empty() : item;
        }
        try {
            byte[] raw = ItemStack.serializeItemsAsBytes(normalized);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length);
            try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
                gzip.write(raw);
            }
            return baos.toByteArray();
        } catch (Throwable t) {
            plugin.getLogger().warning("PersonalLoot: ошибка сериализации предметов: " + t.getMessage());
            return null;
        }
    }

    private ItemStack[] deserializeSlots(byte[] compressed) {
        ItemStack[] out = new ItemStack[SINGLE_SIZE];
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] raw = gzip.readAllBytes();
            ItemStack[] decoded = ItemStack.deserializeItemsFromBytes(raw);
            int len = Math.min(decoded.length, SINGLE_SIZE);
            for (int i = 0; i < len; i++) {
                ItemStack item = decoded[i];
                out[i] = isEmpty(item) ? null : item;
            }
        } catch (IOException | RuntimeException t) {
            plugin.getLogger().warning("PersonalLoot: ошибка десериализации предметов: " + t.getMessage());
        }
        return out;
    }

    private Set<String> readEmptySet(PersistentDataContainer pdc) {
        String raw = pdc.get(keyEmptyPlayers, PersistentDataType.STRING);
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) {
            return set;
        }
        for (String part : raw.split(",")) {
            if (!part.isEmpty()) {
                set.add(part);
            }
        }
        return set;
    }

    private void writeEmptySet(PersistentDataContainer pdc, Set<String> emptySet) {
        if (emptySet.isEmpty()) {
            pdc.remove(keyEmptyPlayers);
        } else {
            pdc.set(keyEmptyPlayers, PersistentDataType.STRING, String.join(",", emptySet));
        }
    }

    private NamespacedKey playerItemsKey(UUID playerId) {
        return new NamespacedKey(plugin, itemKeyPrefix + playerId.toString().replace("-", ""));
    }

    // -------------------------------------------------------------------------
    // Lidded open/close & session teardown helpers
    // -------------------------------------------------------------------------

    private void onBlockViewerOpen(Location canonicalLoc, BlockKey key, UUID viewerId) {
        Set<UUID> viewers = blockViewers.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
        boolean wasEmpty = viewers.isEmpty();
        viewers.add(viewerId);
        if (wasEmpty) {
            Runnable openLid = () -> {
                if (canonicalLoc.getBlock().getState() instanceof Lidded lidded) {
                    lidded.open();
                }
            };
            if (Bukkit.isOwnedByCurrentRegion(canonicalLoc)) {
                openLid.run();
            } else {
                Bukkit.getRegionScheduler().execute(plugin, canonicalLoc, openLid);
            }
        }
    }

    private void onBlockViewerClose(Location canonicalLoc, BlockKey key, UUID viewerId) {
        Set<UUID> viewers = blockViewers.get(key);
        if (viewers == null) {
            return;
        }
        viewers.remove(viewerId);
        if (viewers.isEmpty()) {
            blockViewers.remove(key, viewers);
            Runnable closeLid = () -> {
                if (canonicalLoc.getWorld().isChunkLoaded(canonicalLoc.getBlockX() >> 4, canonicalLoc.getBlockZ() >> 4)
                    && canonicalLoc.getBlock().getState() instanceof Lidded lidded) {
                    lidded.close();
                }
            };
            if (Bukkit.isOwnedByCurrentRegion(canonicalLoc)) {
                closeLid.run();
            } else {
                Bukkit.getRegionScheduler().execute(plugin, canonicalLoc, closeLid);
            }
        }
    }

    private void closeSessionsForBlock(BlockKey brokenKey) {
        for (LootSession session : activeSessions.values()) {
            if (session.halfKeys.contains(brokenKey)) {
                session.brokenKeys.add(brokenKey);
                session.invalidated = true;
                Player viewer = Bukkit.getPlayer(session.viewerId);
                if (viewer != null && viewer.isOnline()) {
                    viewer.getScheduler().execute(plugin, () -> {
                        if (viewer.getOpenInventory().getTopInventory().getHolder() == session) {
                            viewer.closeInventory();
                        }
                    }, null, 0L);
                }
            }
        }
    }

    private void closeSessionsForMinecart(UUID minecartId) {
        for (LootSession session : activeSessions.values()) {
            if (minecartId.equals(session.minecartId)) {
                session.minecartInvalidated = true;
                session.invalidated = true;
                Player viewer = Bukkit.getPlayer(session.viewerId);
                if (viewer != null && viewer.isOnline()) {
                    viewer.getScheduler().execute(plugin, () -> {
                        if (viewer.getOpenInventory().getTopInventory().getHolder() == session) {
                            viewer.closeInventory();
                        }
                    }, null, 0L);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Container resolution & detection helpers
    // -------------------------------------------------------------------------

    private List<Block> resolveBlockHalves(Block clicked, BlockState state) {
        if (state instanceof Chest chest) {
            Inventory inv = chest.getInventory();
            if (inv instanceof DoubleChestInventory dci && dci.getHolder() instanceof DoubleChest dc) {
                InventoryHolder leftHolder = dc.getLeftSide();
                InventoryHolder rightHolder = dc.getRightSide();
                if (leftHolder instanceof Chest leftChest && rightHolder instanceof Chest rightChest) {
                    Block leftBlock = leftChest.getBlock();
                    Block rightBlock = rightChest.getBlock();
                    if (Bukkit.isOwnedByCurrentRegion(leftBlock.getLocation())
                        && Bukkit.isOwnedByCurrentRegion(rightBlock.getLocation())) {
                        return List.of(leftBlock, rightBlock);
                    }
                }
            }
        }
        return List.of(clicked);
    }

    private @Nullable Block findConnectedChestPartner(Block chestBlock, org.bukkit.block.data.type.Chest chestData) {
        BlockFace facing = chestData.getFacing();
        BlockFace dir;
        if (chestData.getType() == org.bukkit.block.data.type.Chest.Type.LEFT) {
            dir = rotateClockwise(facing);
        } else if (chestData.getType() == org.bukkit.block.data.type.Chest.Type.RIGHT) {
            dir = rotateCounterClockwise(facing);
        } else {
            return null;
        }
        Block neighbor = chestBlock.getRelative(dir);
        return neighbor.getType() == chestBlock.getType() ? neighbor : null;
    }

    private static BlockFace rotateClockwise(BlockFace face) {
        return switch (face) {
            case NORTH -> BlockFace.EAST;
            case EAST -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.WEST;
            case WEST -> BlockFace.NORTH;
            default -> BlockFace.SELF;
        };
    }

    private static BlockFace rotateCounterClockwise(BlockFace face) {
        return switch (face) {
            case NORTH -> BlockFace.WEST;
            case WEST -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.EAST;
            case EAST -> BlockFace.NORTH;
            default -> BlockFace.SELF;
        };
    }

    private boolean isSupportedBlockState(BlockState state) {
        return (state instanceof Chest || state instanceof Barrel) && state instanceof TileState && state instanceof Lootable;
    }

    private boolean isPersonalOrVanillaLootBlock(BlockState state) {
        if (state instanceof TileState tile
            && tile.getPersistentDataContainer().has(keyLootTable, PersistentDataType.STRING)) {
            return true;
        }
        return isVanillaLootable(state);
    }

    private boolean isVanillaLootable(BlockState state) {
        return state instanceof Lootable lootable && lootable.getLootTable() != null;
    }

    private boolean isPersonalOrVanillaLootMinecart(StorageMinecart cart) {
        return cart.getPersistentDataContainer().has(keyLootTable, PersistentDataType.STRING)
            || cart.getLootTable() != null;
    }

    private boolean isLootHolder(@Nullable InventoryHolder holder) {
        if (holder == null) {
            return false;
        }
        if (holder instanceof DoubleChest dc) {
            return isLootHolder(dc.getLeftSide()) || isLootHolder(dc.getRightSide());
        }
        if (holder instanceof BlockState state) {
            return isSupportedBlockState(state) && isPersonalOrVanillaLootBlock(state);
        }
        if (holder instanceof StorageMinecart cart) {
            return isPersonalOrVanillaLootMinecart(cart);
        }
        return false;
    }

    private void protectExplodedBlocks(List<Block> blocks) {
        blocks.removeIf(b -> {
            if (!Bukkit.isOwnedByCurrentRegion(b.getLocation())) {
                return false;
            }
            BlockState state = b.getState();
            return isSupportedBlockState(state) && isPersonalOrVanillaLootBlock(state);
        });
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

    // -------------------------------------------------------------------------
    // UI & Utility helpers
    // -------------------------------------------------------------------------

    private Component buildTitle(ContainerKind kind, boolean freshlyGenerated, boolean allEmpty) {
        String baseName = switch (kind) {
            case CHEST -> "Сундук данжа";
            case DOUBLE_CHEST -> "Большой сундук данжа";
            case BARREL -> "Бочка данжа";
            case MINECART -> "Вагонетка с лутом";
        };
        if (freshlyGenerated) {
            return MM.deserialize("<dark_green>✦ " + baseName + "</dark_green>");
        }
        if (allEmpty) {
            return MM.deserialize("<dark_gray>" + baseName + " (пусто)</dark_gray>");
        }
        return MM.deserialize("<dark_aqua>" + baseName + " (остаток)</dark_aqua>");
    }

    private void spawnFirstLootEffects(Player player, Location effectLoc) {
        effectLoc.getWorld().spawnParticle(Particle.END_ROD, effectLoc, 8, 0.25, 0.15, 0.25, 0.02);
        player.playSound(effectLoc, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.45f, 1.35f);
        sendActionBar(player, "<gold>✦</gold> <green>Личный лут открыт!</green> <gray>У каждого игрока здесь своя награда.</gray>");
    }

    private void sendActionBar(Player player, String miniMessage) {
        player.sendActionBar(MM.deserialize(miniMessage));
    }

    private void sendThrottledHint(Player player, String miniMessage) {
        long now = System.currentTimeMillis();
        Long prev = lastHintAt.get(player.getUniqueId());
        if (prev != null && (now - prev) < HINT_COOLDOWN_MS) {
            return;
        }
        lastHintAt.put(player.getUniqueId(), now);
        player.sendActionBar(MM.deserialize(miniMessage));
    }

    private static boolean isEmpty(@Nullable ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    private static boolean isAllEmpty(ItemStack[] items) {
        for (ItemStack item : items) {
            if (!isEmpty(item)) {
                return false;
            }
        }
        return true;
    }

    private static ItemStack[] copyContents(ItemStack[] source, int length) {
        ItemStack[] copy = new ItemStack[length];
        for (int i = 0; i < Math.min(source.length, length); i++) {
            ItemStack item = source[i];
            copy[i] = isEmpty(item) ? null : item.clone();
        }
        return copy;
    }

    private static ItemStack[] copyRange(ItemStack[] source, int offset, int length) {
        ItemStack[] out = new ItemStack[length];
        for (int i = 0; i < length; i++) {
            int idx = offset + i;
            if (idx < source.length) {
                ItemStack item = source[idx];
                out[i] = isEmpty(item) ? null : item.clone();
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Internal value types
    // -------------------------------------------------------------------------

    private enum ContainerKind {
        CHEST,
        DOUBLE_CHEST,
        BARREL,
        MINECART
    }

    private record LoadResult(ItemStack[] items, boolean freshlyGenerated, boolean dirty) {
        LoadResult(ItemStack[] items, boolean freshlyGenerated) {
            this(items, freshlyGenerated, false);
        }
    }

    private record BlockKey(UUID worldId, int x, int y, int z) {
        static BlockKey of(Location loc) {
            return new BlockKey(
                Objects.requireNonNull(loc.getWorld()).getUID(),
                loc.getBlockX(),
                loc.getBlockY(),
                loc.getBlockZ()
            );
        }
    }

    private static final class LootSession implements InventoryHolder {
        final UUID viewerId;
        final ContainerKind kind;
        final List<Location> halfLocations;
        final List<BlockKey> halfKeys;
        final @Nullable UUID minecartId;
        final Set<BlockKey> brokenKeys = ConcurrentHashMap.newKeySet();
        volatile Inventory inventory;
        volatile boolean invalidated;
        volatile boolean minecartInvalidated;
        volatile boolean syncScheduled;

        LootSession(
            UUID viewerId,
            ContainerKind kind,
            List<Location> halfLocations,
            List<BlockKey> halfKeys,
            @Nullable UUID minecartId
        ) {
            this.viewerId = viewerId;
            this.kind = kind;
            this.halfLocations = halfLocations;
            this.halfKeys = halfKeys;
            this.minecartId = minecartId;
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }
    }
}

package online.brimworld.vanillaplus;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hardens AxGraves 1.34.0 against right-click block-placement / inventory-desync bugs:
 *  1) AxGraves' PlayerInteractListener runs at LOWEST and does NOT cancel PlayerInteractEvent,
 *     allowing a right-click with a block in hand to simultaneously open/instant-pickup a grave
 *     AND place the block into/beside the grave.
 *  2) AxGraves' Grave.interact() does not check Grave.removed or debounce duplicate fires
 *     (e.g. MAIN_HAND + OFF_HAND or PacketEntityInteractEvent + PlayerInteractEvent).
 */
public final class GraveGuardFeature implements Listener {
    private static final long DUPLICATE_INTERACT_DEBOUNCE_MS = 150L;
    private static final long POST_GRAVE_PLACE_LOCK_MS = 250L;

    private final BrimVanillaPlusPlugin plugin;
    private final Map<UUID, Long> recentGraveInteractMs = new ConcurrentHashMap<>();
    private final Map<UUID, LastGraveClick> lastGraveClicks = new ConcurrentHashMap<>();

    // Reflection handles into AxGraves (no hard compile dependency)
    private volatile boolean hooked;
    private volatile Method spawnedGravesGetGraves;
    private volatile Method graveGetLocation;
    private volatile Method graveCountItems;
    private volatile Method graveGetStoredXP;
    private volatile Field graveRemovedField;
    private volatile Method interactEventGetOpener;
    private volatile Method interactEventGetGrave;

    public GraveGuardFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Plugin axGraves = Bukkit.getPluginManager().getPlugin("AxGraves");
        if (axGraves == null || !axGraves.isEnabled()) {
            plugin.getLogger().info("GraveGuard: AxGraves не найден, защита могил не требуется.");
            return;
        }
        try {
            ClassLoader cl = axGraves.getClass().getClassLoader();
            Class<?> spawnedGravesCls = Class.forName("com.artillexstudios.axgraves.grave.SpawnedGraves", true, cl);
            Class<?> graveCls = Class.forName("com.artillexstudios.axgraves.grave.Grave", true, cl);
            @SuppressWarnings("unchecked")
            Class<? extends Event> graveInteractCls = (Class<? extends Event>) Class.forName(
                "com.artillexstudios.axgraves.api.events.GraveInteractEvent", true, cl
            );

            this.spawnedGravesGetGraves = spawnedGravesCls.getMethod("getGraves");
            this.graveGetLocation = graveCls.getMethod("getLocation");
            this.graveCountItems = graveCls.getMethod("countItems");
            this.graveGetStoredXP = graveCls.getMethod("getStoredXP");
            Field remField = graveCls.getDeclaredField("removed");
            remField.setAccessible(true);
            this.graveRemovedField = remField;

            this.interactEventGetOpener = graveInteractCls.getMethod("getOpener");
            this.interactEventGetGrave = graveInteractCls.getMethod("getGrave");

            EventExecutor executor = (listener, event) -> {
                if (graveInteractCls.isInstance(event)) {
                    handleGraveInteract(event);
                }
            };
            Bukkit.getPluginManager().registerEvent(
                graveInteractCls,
                this,
                EventPriority.LOWEST,
                executor,
                plugin,
                false
            );
            this.hooked = true;
            plugin.getLogger().info("GraveGuard: защита AxGraves от постановки блоков/повторного взаимодействия активна.");
        } catch (Throwable t) {
            this.hooked = false;
            plugin.getLogger().warning("GraveGuard: не удалось подключиться к AxGraves (" + t.getMessage() + ").");
        }
    }

    public void stop() {
        recentGraveInteractMs.clear();
        lastGraveClicks.clear();
        hooked = false;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        recentGraveInteractMs.remove(uuid);
        lastGraveClicks.remove(uuid);
    }

    private void handleGraveInteract(Event event) {
        if (!(event instanceof Cancellable cancellable)) {
            return;
        }
        try {
            Object openerObj = interactEventGetOpener.invoke(event);
            Object graveObj = interactEventGetGrave.invoke(event);
            if (!(openerObj instanceof Player player) || graveObj == null) {
                return;
            }
            UUID uuid = player.getUniqueId();
            long now = System.currentTimeMillis();

            // Always record recent grave interaction so any concurrent block-place packet in this window is cancelled.
            recentGraveInteractMs.put(uuid, now);

            // 1. Reject interaction with a grave that is already removed, unregistered, or emptied (waiting 1 tick for remove()).
            if (isGraveRemovedOrEmpty(graveObj)) {
                cancellable.setCancelled(true);
                return;
            }

            // 2. Debounce rapid duplicate firing on the same grave (e.g. MAIN_HAND+OFF_HAND or PacketEntity+Block interact).
            int graveId = System.identityHashCode(graveObj);
            LastGraveClick prev = lastGraveClicks.get(uuid);
            if (prev != null && prev.graveIdentityHash == graveId && (now - prev.timestampMs) < DUPLICATE_INTERACT_DEBOUNCE_MS) {
                cancellable.setCancelled(true);
                return;
            }
            lastGraveClicks.put(uuid, new LastGraveClick(graveId, now));
        } catch (Throwable t) {
            plugin.getLogger().fine("GraveGuard GraveInteractEvent error: " + t.getMessage());
        }
    }

    /**
     * Runs at HIGH — strictly AFTER AxGraves' PlayerInteractListener (LOWEST).
     * Cancels block placement / item use whenever a right-click interacted with a grave
     * or would place a block/fluid into an active grave coordinate.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (!hooked || event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Player player = event.getPlayer();
        Block clicked = event.getClickedBlock();
        if (clicked == null) {
            return;
        }

        boolean shouldDeny = isRecentGraveInteract(player.getUniqueId(), POST_GRAVE_PLACE_LOCK_MS);
        if (!shouldDeny && isActiveGraveAt(clicked)) {
            shouldDeny = true;
        }
        if (!shouldDeny) {
            Block target = clicked.getRelative(event.getBlockFace());
            if (isPlaceableItem(event.getItem()) && isActiveGraveAt(target)) {
                shouldDeny = true;
            }
        }

        if (shouldDeny) {
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!hooked) {
            return;
        }
        Player player = event.getPlayer();
        if (isRecentGraveInteract(player.getUniqueId(), POST_GRAVE_PLACE_LOCK_MS)
            || isActiveGraveAt(event.getBlockPlaced())) {
            event.setCancelled(true);
            player.updateInventory();
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (!hooked) {
            return;
        }
        Player player = event.getPlayer();
        if (isRecentGraveInteract(player.getUniqueId(), POST_GRAVE_PLACE_LOCK_MS)
            || isActiveGraveAt(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    private boolean isRecentGraveInteract(UUID uuid, long windowMs) {
        Long ts = recentGraveInteractMs.get(uuid);
        return ts != null && (System.currentTimeMillis() - ts) <= windowMs;
    }

    private boolean isGraveRemovedOrEmpty(Object graveObj) {
        try {
            if (graveRemovedField != null && graveRemovedField.getBoolean(graveObj)) {
                return true;
            }
            Collection<?> graves = getSpawnedGraves();
            if (graves != null && !graves.contains(graveObj)) {
                return true;
            }
            int items = ((Number) graveCountItems.invoke(graveObj)).intValue();
            int xp = ((Number) graveGetStoredXP.invoke(graveObj)).intValue();
            return items <= 0 && xp <= 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isActiveGraveAt(Block block) {
        if (block == null) {
            return false;
        }
        Collection<?> graves = getSpawnedGraves();
        if (graves == null || graves.isEmpty()) {
            return false;
        }
        World w = block.getWorld();
        int bx = block.getX();
        int by = block.getY();
        int bz = block.getZ();

        for (Object grave : graves) {
            try {
                if (graveRemovedField != null && graveRemovedField.getBoolean(grave)) {
                    continue;
                }
                Location loc = (Location) graveGetLocation.invoke(grave);
                if (loc == null || loc.getWorld() == null || !loc.getWorld().equals(w)) {
                    continue;
                }
                if (loc.getBlockX() == bx && loc.getBlockY() == by && loc.getBlockZ() == bz) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private Collection<?> getSpawnedGraves() {
        try {
            Object res = spawnedGravesGetGraves.invoke(null);
            return (res instanceof Collection<?> col) ? col : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPlaceableItem(ItemStack item) {
        if (item == null || item.getType().isAir()) {
            return false;
        }
        Material mat = item.getType();
        if (mat.isBlock()) {
            return true;
        }
        String name = mat.name();
        return name.endsWith("_BUCKET")
            || name.endsWith("_SIGN")
            || name.endsWith("_HANGING_SIGN")
            || name.endsWith("_BOAT")
            || name.endsWith("_RAFT")
            || name.endsWith("_MINECART")
            || name.endsWith("_SEEDS")
            || mat == Material.ARMOR_STAND
            || mat == Material.ITEM_FRAME
            || mat == Material.GLOW_ITEM_FRAME
            || mat == Material.PAINTING
            || mat == Material.END_CRYSTAL
            || mat == Material.FLINT_AND_STEEL
            || mat == Material.FIRE_CHARGE
            || mat == Material.REDSTONE
            || mat == Material.STRING
            || mat == Material.SWEET_BERRIES
            || mat == Material.GLOW_BERRIES
            || mat == Material.CARROT
            || mat == Material.POTATO
            || mat == Material.NETHER_WART
            || mat == Material.COCOA_BEANS;
    }

    private record LastGraveClick(int graveIdentityHash, long timestampMs) {}
}

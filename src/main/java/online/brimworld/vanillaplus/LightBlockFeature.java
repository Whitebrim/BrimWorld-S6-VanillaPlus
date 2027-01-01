package online.brimworld.vanillaplus;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.BlockDataMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class LightBlockFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final int VISIBILITY_RADIUS = 10;
    private static final long VISIBILITY_PERIOD_TICKS = 14L;

    private final BrimVanillaPlusPlugin plugin;
    private final CoreProtectHook coreProtect;
    private final NamespacedKey lightItemKey;
    private final NamespacedKey recipeKey;
    private final Map<UUID, ScheduledTask> visibilityTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> interactCooldowns = new ConcurrentHashMap<>();

    public LightBlockFeature(BrimVanillaPlusPlugin plugin, CoreProtectHook coreProtect) {
        this.plugin = plugin;
        this.coreProtect = coreProtect;
        this.lightItemKey = new NamespacedKey(plugin, "invisible_light");
        this.recipeKey = new NamespacedKey(plugin, "invisible_light_recipe");
    }

    public void registerRecipe() {
        Bukkit.removeRecipe(recipeKey);
        ShapedRecipe recipe = new ShapedRecipe(recipeKey, createLightItem(1));
        recipe.shape(" G ", "GLG", " G ");
        recipe.setIngredient('G', Material.GLASS_PANE);
        recipe.setIngredient('L', Material.GLOWSTONE_DUST);
        Bukkit.addRecipe(recipe);
    }

    public void start() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            startVisibilityTask(player);
        }
    }

    public void stop() {
        for (ScheduledTask task : visibilityTasks.values()) {
            if (task != null) {
                task.cancel();
            }
        }
        visibilityTasks.clear();
        interactCooldowns.clear();
    }

    public ItemStack createLightItem(int amount) {
        ItemStack item = new ItemStack(Material.LIGHT, Math.max(1, amount));
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof BlockDataMeta blockMeta) {
            BlockData data = Bukkit.createBlockData(Material.LIGHT);
            if (data instanceof Levelled levelled) {
                levelled.setLevel(15);
            }
            blockMeta.setBlockData(data);
        }
        meta.displayName(MM.deserialize("<!italic><gradient:#FFD700:#FFA500><bold>Невидимый свет</bold></gradient>"));
        meta.lore(List.of(
            MM.deserialize("<!italic><gray>Невидимый источник света (яркость 15)</gray>"),
            MM.deserialize("<!italic><dark_gray>────────────────────────</dark_gray>"),
            MM.deserialize("<!italic><yellow>В руке</yellow> <gray>— подсвечивает блоки света вокруг</gray>"),
            MM.deserialize("<!italic><yellow>ПКМ по свету</yellow> <gray>— изменить яркость (1–15)</gray>"),
            MM.deserialize("<!italic><yellow>ЛКМ по свету</yellow> <gray>— сломать и забрать блок</gray>")
        ));
        meta.getPersistentDataContainer().set(lightItemKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isHoldingLight(Player player) {
        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        return (main != null && main.getType() == Material.LIGHT)
            || (off != null && off.getType() == Material.LIGHT);
    }

    private void startVisibilityTask(Player player) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = visibilityTasks.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }
        ScheduledTask task = player.getScheduler().runAtFixedRate(
            plugin,
            scheduledTask -> renderNearbyLightMarkers(player),
            () -> visibilityTasks.remove(uuid),
            10L,
            VISIBILITY_PERIOD_TICKS
        );
        if (task != null) {
            visibilityTasks.put(uuid, task);
        }
    }

    private void renderNearbyLightMarkers(Player player) {
        if (!player.isOnline()) {
            return;
        }
        GameMode mode = player.getGameMode();
        // Creative client renders BLOCK_MARKER natively; in Survival/Adventure we mirror it server-side.
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return;
        }
        if (!isHoldingLight(player)) {
            return;
        }

        Location eye = player.getEyeLocation();
        World world = eye.getWorld();
        if (world == null) {
            return;
        }

        int cx = eye.getBlockX();
        int cy = eye.getBlockY();
        int cz = eye.getBlockZ();
        int minY = Math.max(world.getMinHeight(), cy - VISIBILITY_RADIUS);
        int maxY = Math.min(world.getMaxHeight() - 1, cy + VISIBILITY_RADIUS);
        int rSq = VISIBILITY_RADIUS * VISIBILITY_RADIUS;

        int minChunkX = (cx - VISIBILITY_RADIUS) >> 4;
        int maxChunkX = (cx + VISIBILITY_RADIUS) >> 4;
        int minChunkZ = (cz - VISIBILITY_RADIUS) >> 4;
        int maxChunkZ = (cz + VISIBILITY_RADIUS) >> 4;

        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
                    continue;
                }
                if (!world.isChunkLoaded(chunkX, chunkZ)) {
                    continue;
                }
                int xStart = Math.max(cx - VISIBILITY_RADIUS, chunkX << 4);
                int xEnd = Math.min(cx + VISIBILITY_RADIUS, (chunkX << 4) + 15);
                int zStart = Math.max(cz - VISIBILITY_RADIUS, chunkZ << 4);
                int zEnd = Math.min(cz + VISIBILITY_RADIUS, (chunkZ << 4) + 15);

                for (int x = xStart; x <= xEnd; x++) {
                    int dx = x - cx;
                    int dxSq = dx * dx;
                    for (int z = zStart; z <= zEnd; z++) {
                        int dz = z - cz;
                        int horizSq = dxSq + dz * dz;
                        if (horizSq > rSq) {
                            continue;
                        }
                        for (int y = minY; y <= maxY; y++) {
                            int dy = y - cy;
                            if (horizSq + dy * dy > rSq) {
                                continue;
                            }
                            Block block = world.getBlockAt(x, y, z);
                            if (block.getType() == Material.LIGHT) {
                                player.spawnParticle(
                                    Particle.BLOCK_MARKER,
                                    x + 0.5,
                                    y + 0.5,
                                    z + 0.5,
                                    1,
                                    0.0,
                                    0.0,
                                    0.0,
                                    0.0,
                                    block.getBlockData()
                                );
                            }
                        }
                    }
                }
            }
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        player.discoverRecipe(recipeKey);
        startVisibilityTask(player);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        ScheduledTask task = visibilityTasks.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        interactCooldowns.remove(uuid);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onLightPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        if (block.getType() != Material.LIGHT) {
            return;
        }
        Player player = event.getPlayer();
        if (!player.hasPermission("brimvanillaplus.light")) {
            event.setCancelled(true);
            return;
        }
        if (block.getBlockData() instanceof Levelled levelled) {
            ItemStack inHand = event.getItemInHand();
            int level = 15;
            if (inHand.hasItemMeta() && inHand.getItemMeta() instanceof BlockDataMeta blockMeta && blockMeta.hasBlockData()) {
                BlockData itemData = blockMeta.getBlockData(Material.LIGHT);
                if (itemData instanceof Levelled itemLevelled && itemLevelled.getLevel() > 0) {
                    level = itemLevelled.getLevel();
                }
            }
            levelled.setLevel(Math.clamp(level, 1, levelled.getMaximumLevel()));
            block.setBlockData(levelled, false);
        }
        // Immediately show marker for the freshly placed light block in survival
        if (player.getGameMode() != GameMode.CREATIVE && player.getGameMode() != GameMode.SPECTATOR) {
            Location loc = block.getLocation();
            BlockData placedData = block.getBlockData();
            player.getScheduler().runDelayed(plugin, t -> {
                if (player.isOnline()) {
                    player.spawnParticle(Particle.BLOCK_MARKER, loc.getX() + 0.5, loc.getY() + 0.5, loc.getZ() + 0.5, 1, 0, 0, 0, 0, placedData);
                }
            }, null, 1L);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onLightInteract(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.LIGHT) {
            return;
        }
        Player player = event.getPlayer();
        GameMode mode = player.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return;
        }
        if (!player.hasPermission("brimvanillaplus.light")) {
            return;
        }

        Action action = event.getAction();
        if (action == Action.LEFT_CLICK_BLOCK) {
            if (event.getHand() != null && event.getHand() != EquipmentSlot.HAND) {
                return;
            }
            if (!isHoldingLight(player)) {
                return;
            }
            event.setCancelled(true);

            BlockData oldData = block.getBlockData().clone();
            boolean wasWaterlogged = oldData instanceof Waterlogged wl && wl.isWaterlogged();

            Location loc = block.getLocation();
            block.setType(wasWaterlogged ? Material.WATER : Material.AIR, true);
            coreProtect.logRemoval(player.getName(), loc, oldData);

            Location dropLoc = loc.clone().add(0.5, 0.35, 0.5);
            block.getWorld().dropItemNaturally(dropLoc, createLightItem(1));
            block.getWorld().playSound(dropLoc, Sound.BLOCK_GLASS_BREAK, 0.45f, 1.35f);
            player.swingMainHand();
            return;
        }

        if (action == Action.RIGHT_CLICK_BLOCK) {
            if (event.getHand() != EquipmentSlot.HAND) {
                return;
            }
            ItemStack main = player.getInventory().getItemInMainHand();
            if (main == null || main.getType() != Material.LIGHT) {
                return;
            }
            // Shift + Right Click with LIGHT on LIGHT -> still cycle brightness backwards (like creative / debug stick)
            long now = System.currentTimeMillis();
            Long last = interactCooldowns.get(player.getUniqueId());
            if (last != null && now - last < 90L) {
                event.setCancelled(true);
                return;
            }
            interactCooldowns.put(player.getUniqueId(), now);

            if (!(block.getBlockData() instanceof Levelled levelled)) {
                return;
            }
            event.setCancelled(true);

            BlockData oldData = block.getBlockData().clone();
            int cur = levelled.getLevel();
            int next;
            if (player.isSneaking()) {
                next = cur <= 1 ? 15 : cur - 1;
            } else {
                next = cur >= 15 ? 1 : cur + 1;
            }
            levelled.setLevel(next);
            block.setBlockData(levelled, false);
            coreProtect.logBlockStateChange(player.getName(), block.getLocation(), oldData, levelled);

            player.swingMainHand();
            player.playSound(block.getLocation(), Sound.UI_BUTTON_CLICK, 0.4f, 0.85f + (next * 0.04f));
            player.sendActionBar(MM.deserialize(
                "<gold>Невидимый свет</gold> <dark_gray>• </dark_gray><gray>Яркость:</gray> <yellow>" + next + "/15</yellow>"
            ));
            player.spawnParticle(
                Particle.BLOCK_MARKER,
                block.getX() + 0.5,
                block.getY() + 0.5,
                block.getZ() + 0.5,
                1,
                0,
                0,
                0,
                0,
                levelled
            );
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onLightBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (block.getType() != Material.LIGHT) {
            return;
        }
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        if (!isHoldingLight(player)) {
            return;
        }
        event.setDropItems(false);
        Location dropLoc = block.getLocation().add(0.5, 0.35, 0.5);
        block.getWorld().dropItemNaturally(dropLoc, createLightItem(1));
    }
}

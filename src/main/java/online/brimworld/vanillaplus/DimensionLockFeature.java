package online.brimworld.vanillaplus;

import io.papermc.paper.event.entity.EntityInsideBlockEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.PortalType;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Locks access to Nether (with automatic scheduled unlock at e.g. 2027-01-03 12:00 MSK)
 * and The End (manual admin unlock, no timer) for BrimWorld S6.
 * Does NOT affect Season 1 archive dimensions (brimworld:s1_*).
 *
 * <p>CanvasMC / Folia 26.4.1 note: Folia/CanvasMC replaced vanilla synchronous portal
 * transitions with async {@code portalToAsync}, so legacy {@link PlayerPortalEvent},
 * {@link EntityPortalEvent}, and {@link PlayerTeleportEvent} do NOT fire for Nether/End
 * portals. This class hooks all CanvasMC/Paper layers:
 * {@link EntityInsideBlockEvent}, {@link EntityPortalEnterEvent},
 * {@code io.canvasmc.canvas.event.EntityPortalAsyncEvent},
 * {@code io.canvasmc.canvas.event.EntityTeleportAsyncEvent},
 * {@link PlayerChangedWorldEvent}, {@link PlayerJoinEvent}, and a periodic enforcement sweep.
 */
public final class DimensionLockFeature implements Listener, CommandExecutor, TabCompleter {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter FMT_MSK = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm 'МСК'");

    private static final NamespacedKey KEY_OVERWORLD = NamespacedKey.minecraft("overworld");
    private static final NamespacedKey KEY_NETHER = NamespacedKey.minecraft("the_nether");
    private static final NamespacedKey KEY_END = NamespacedKey.minecraft("the_end");

    private final JavaPlugin plugin;
    private final Map<UUID, Long> lastNotifyMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEjectMs = new ConcurrentHashMap<>();

    private volatile boolean enabled;
    private volatile boolean netherLocked;
    private volatile @Nullable Instant netherUnlockAt;
    private volatile boolean netherAnnounced;

    private volatile boolean endLocked;
    private volatile @Nullable Instant endUnlockAt;
    private volatile boolean endAnnounced;

    private ScheduledTask timerTask;
    private boolean canvasHooksRegistered;

    public DimensionLockFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        loadFromConfig();
    }

    private void loadFromConfig() {
        this.enabled = plugin.getConfig().getBoolean("dimension-lock.enabled", true);

        this.netherLocked = plugin.getConfig().getBoolean("dimension-lock.nether.locked", true);
        this.netherUnlockAt = parseInstant(plugin.getConfig().getString("dimension-lock.nether.unlock-at", "2027-01-03T12:00:00+03:00"));
        this.netherAnnounced = plugin.getConfig().getBoolean("dimension-lock.nether.announced", false);

        this.endLocked = plugin.getConfig().getBoolean("dimension-lock.end.locked", true);
        this.endUnlockAt = parseInstant(plugin.getConfig().getString("dimension-lock.end.unlock-at", ""));
        this.endAnnounced = plugin.getConfig().getBoolean("dimension-lock.end.announced", false);
    }

    @Nullable
    private Instant parseInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return ZonedDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException e) {
            try {
                return Instant.parse(raw.trim());
            } catch (DateTimeParseException e2) {
                plugin.getLogger().warning("DimensionLock: некорректный формат времени '" + raw + "', таймер отключён.");
                return null;
            }
        }
    }

    private void persistConfig() {
        plugin.getConfig().set("dimension-lock.enabled", enabled);
        plugin.getConfig().set("dimension-lock.nether.locked", netherLocked);
        plugin.getConfig().set("dimension-lock.nether.unlock-at",
            netherUnlockAt != null ? ZonedDateTime.ofInstant(netherUnlockAt, MSK).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) : "");
        plugin.getConfig().set("dimension-lock.nether.announced", netherAnnounced);

        plugin.getConfig().set("dimension-lock.end.locked", endLocked);
        plugin.getConfig().set("dimension-lock.end.unlock-at",
            endUnlockAt != null ? ZonedDateTime.ofInstant(endUnlockAt, MSK).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) : "");
        plugin.getConfig().set("dimension-lock.end.announced", endAnnounced);
        plugin.saveConfig();
    }

    public void start() {
        registerCanvasAsyncHooks();

        World nether = Bukkit.getWorld(KEY_NETHER);
        String scaleStr = nether != null ? String.valueOf(nether.getCoordinateScale()) : "N/A";

        // Check immediately on boot in case unlock time already passed while server was offline
        checkTimers(false);

        plugin.getLogger().info(String.format(
            "DimensionLock: Незер [%s, coordinate_scale=%s], Энд [%s] (CanvasMC async-хуки: %s)",
            netherLocked ? ("ЗАКРЫТ" + (netherUnlockAt != null ? " до " + formatMsk(netherUnlockAt) : "")) : "ОТКРЫТ",
            scaleStr,
            endLocked ? ("ЗАКРЫТ" + (endUnlockAt != null ? " до " + formatMsk(endUnlockAt) : " до ручного открытия")) : "ОТКРЫТ",
            canvasHooksRegistered ? "активны" : "не найдены (используются Paper-хуки)"
        ));

        if (enabled) {
            this.timerTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
                checkTimers(true);
                ejectLockedPlayers();
            }, 40L, 100L);
        }
    }

    @SuppressWarnings("unchecked")
    private void registerCanvasAsyncHooks() {
        if (canvasHooksRegistered) return;
        int registered = 0;

        // 1. io.canvasmc.canvas.event.EntityPortalAsyncEvent (fires in Entity.portalToAsync before region transfer)
        try {
            Class<? extends Event> portalAsyncCls =
                (Class<? extends Event>) Class.forName("io.canvasmc.canvas.event.EntityPortalAsyncEvent");
            Method getEntity = portalAsyncCls.getMethod("getEntity");
            Method getTo = portalAsyncCls.getMethod("getTo");
            Method setCancelled = portalAsyncCls.getMethod("setCancelled", boolean.class);

            EventExecutor exec = (listener, event) -> {
                if (!enabled || !portalAsyncCls.isInstance(event)) return;
                try {
                    World toWorld = (World) getTo.invoke(event);
                    if (!isLockedWorld(toWorld)) return;
                    Entity entity = (Entity) getEntity.invoke(event);
                    boolean isNether = KEY_NETHER.equals(toWorld.getKey());
                    if (entity instanceof Player player) {
                        if (canBypass(player)) {
                            notifyAdminBypass(player, isNether ? "Незер" : "Энд");
                            return;
                        }
                        setCancelled.invoke(event, true);
                        notifyBlocked(player, isNether);
                    } else {
                        setCancelled.invoke(event, true);
                    }
                } catch (ReflectiveOperationException ex) {
                    plugin.getLogger().warning("DimensionLock EntityPortalAsyncEvent error: " + ex.getMessage());
                }
            };
            Bukkit.getPluginManager().registerEvent(portalAsyncCls, this, EventPriority.HIGHEST, exec, plugin, true);
            registered++;
        } catch (ClassNotFoundException ignored) {
            // Not running on CanvasMC
        } catch (Throwable t) {
            plugin.getLogger().warning("DimensionLock: не удалось зарегистрировать EntityPortalAsyncEvent: " + t.getMessage());
        }

        // 2. io.canvasmc.canvas.event.EntityTeleportAsyncEvent (fires for plugin/command/pearl teleportAsync)
        try {
            Class<? extends Event> tpAsyncCls =
                (Class<? extends Event>) Class.forName("io.canvasmc.canvas.event.EntityTeleportAsyncEvent");
            Method getEntity = tpAsyncCls.getMethod("getEntity");
            Method getFrom = tpAsyncCls.getMethod("getFrom");
            Method getTo = tpAsyncCls.getMethod("getTo");
            Method getCause = tpAsyncCls.getMethod("getCause");
            Method setCancelled = tpAsyncCls.getMethod("setCancelled", boolean.class);

            EventExecutor exec = (listener, event) -> {
                if (!enabled || !tpAsyncCls.isInstance(event)) return;
                try {
                    // Portal transfers have a non-PluginTeleportAsyncState in CanvasMC;
                    // cancelling EntityTeleportAsyncEvent on portal causes throws IllegalStateException.
                    // Portals are already cleanly blocked by EntityInsideBlockEvent + EntityPortalEnterEvent + EntityPortalAsyncEvent.
                    PlayerTeleportEvent.TeleportCause cause = (PlayerTeleportEvent.TeleportCause) getCause.invoke(event);
                    if (cause == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL
                        || cause == PlayerTeleportEvent.TeleportCause.END_PORTAL
                        || cause == PlayerTeleportEvent.TeleportCause.END_GATEWAY) {
                        return;
                    }
                    Location from = (Location) getFrom.invoke(event);
                    Location to = (Location) getTo.invoke(event);
                    World fromWorld = from != null ? from.getWorld() : null;
                    World toWorld = to != null ? to.getWorld() : null;
                    if (toWorld == null || toWorld.equals(fromWorld) || !isLockedWorld(toWorld)) {
                        return;
                    }
                    Entity entity = (Entity) getEntity.invoke(event);
                    boolean isNether = KEY_NETHER.equals(toWorld.getKey());
                    if (entity instanceof Player player) {
                        if (canBypass(player)) {
                            notifyAdminBypass(player, isNether ? "Незер" : "Энд");
                            return;
                        }
                        setCancelled.invoke(event, true);
                        notifyBlocked(player, isNether);
                    } else {
                        setCancelled.invoke(event, true);
                    }
                } catch (ReflectiveOperationException ex) {
                    plugin.getLogger().warning("DimensionLock EntityTeleportAsyncEvent error: " + ex.getMessage());
                }
            };
            Bukkit.getPluginManager().registerEvent(tpAsyncCls, this, EventPriority.HIGHEST, exec, plugin, true);
            registered++;
        } catch (ClassNotFoundException ignored) {
            // Not running on CanvasMC
        } catch (Throwable t) {
            plugin.getLogger().warning("DimensionLock: не удалось зарегистрировать EntityTeleportAsyncEvent: " + t.getMessage());
        }

        this.canvasHooksRegistered = registered > 0;
    }

    public void stop() {
        if (timerTask != null) {
            timerTask.cancel();
            timerTask = null;
        }
    }

    private void checkTimers(boolean announceOnline) {
        if (!enabled) return;
        Instant now = Instant.now();
        boolean changed = false;

        if (netherLocked && netherUnlockAt != null && !now.isBefore(netherUnlockAt)) {
            netherLocked = false;
            changed = true;
            if (!netherAnnounced) {
                netherAnnounced = true;
                plugin.getLogger().info("DimensionLock: таймер сработал — Незер автоматически открыт!");
                if (announceOnline) {
                    broadcastUnlock("nether");
                }
            }
        }

        if (endLocked && endUnlockAt != null && !now.isBefore(endUnlockAt)) {
            endLocked = false;
            changed = true;
            if (!endAnnounced) {
                endAnnounced = true;
                plugin.getLogger().info("DimensionLock: таймер сработал — Энд автоматически открыт!");
                if (announceOnline) {
                    broadcastUnlock("end");
                }
            }
        }

        if (changed) {
            persistConfig();
        }
    }

    private void ejectLockedPlayers() {
        if (!enabled || (!netherLocked && !endLocked)) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().run(plugin, task -> {
                if (!player.isOnline()) return;
                if (isLockedWorld(player.getWorld()) && !canBypass(player)) {
                    ejectToOverworld(player, KEY_NETHER.equals(player.getWorld().getKey()));
                }
            }, null);
        }
    }

    private void ejectToOverworld(Player player, boolean fromNether) {
        long now = System.currentTimeMillis();
        long prev = lastEjectMs.getOrDefault(player.getUniqueId(), 0L);
        if (now - prev < 4000L) {
            return;
        }
        lastEjectMs.put(player.getUniqueId(), now);

        World overworld = Bukkit.getWorld(KEY_OVERWORLD);
        if (overworld == null) return;
        Location spawn = overworld.getSpawnLocation().clone().add(0.5, 0.5, 0.5);
        plugin.getLogger().info("DimensionLock: возвращаем " + player.getName()
            + " из закрытого измерения (" + (fromNether ? "Незер" : "Энд") + ") на спавн Верхнего мира.");
        player.teleportAsync(spawn).thenAccept(ok -> {
            if (Boolean.TRUE.equals(ok)) {
                player.getScheduler().run(plugin, t2 -> {
                    if (!player.isOnline()) return;
                    notifyBlocked(player, fromNether);
                    player.sendMessage(MM.deserialize(
                        "<gold>[BrimWorld]</gold> <yellow>Это измерение сейчас закрыто — вы перенесены на спавн Верхнего мира.</yellow>"
                    ));
                }, null);
            }
        });
    }

    private void broadcastUnlock(String dim) {
        boolean isNether = "nether".equals(dim);
        Component title = isNether
            ? MM.deserialize("<gradient:#ff6b35:#f7c548><bold>🔥 Незер открыт!</bold></gradient>")
            : MM.deserialize("<gradient:#a855f7:#38bdf8><bold>🌌 Энд открыт!</bold></gradient>");
        Component subtitle = isNether
            ? MM.deserialize("<gray>Печать снята • Порталы активны (координаты 1:1)</gray>")
            : MM.deserialize("<gray>Печать снята • Портал в Край открыт</gray>");
        Component chatMsg = isNether
            ? MM.deserialize("\n<gold><bold>✦ BrimWorld S6 ✦</bold></gold>\n<red><bold>🔥 Печать с Незера снята!</bold></red> <gray>Теперь можно заходить в адские порталы (координаты в Незере </gray><yellow>1:1</yellow><gray>).</gray>\n")
            : MM.deserialize("\n<gold><bold>✦ BrimWorld S6 ✦</bold></gold>\n<light_purple><bold>🌌 Печать с Энда снята!</bold></light_purple> <gray>Теперь можно отправляться в Край.</gray>\n");

        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getScheduler().run(plugin, task -> {
                if (!p.isOnline()) return;
                p.sendMessage(chatMsg);
                p.showTitle(Title.title(title, subtitle, Title.Times.times(Duration.ofMillis(400), Duration.ofMillis(3500), Duration.ofMillis(900))));
                p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 0.45f, isNether ? 0.9f : 1.15f);
                p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.7f, 1.0f);
            }, null);
        }
    }

    public boolean isNetherLocked() {
        return enabled && netherLocked;
    }

    public boolean isEndLocked() {
        return enabled && endLocked;
    }

    private boolean isLockedWorld(@Nullable World world) {
        if (!enabled || world == null) return false;
        NamespacedKey key = world.getKey();
        if (KEY_NETHER.equals(key)) return netherLocked;
        if (KEY_END.equals(key)) return endLocked;
        return false;
    }

    private boolean canBypass(Player player) {
        if (player.hasPermission("brimvanillaplus.dimlock.bypass")) {
            return true;
        }
        return player.hasPermission("brimvanillaplus.admin")
            && (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR);
    }

    // ==================== CANVASMC / PAPER PORTAL ENTRY GUARDS ====================

    /**
     * Primary portal block guard on CanvasMC/Folia 26.4.1.
     * Fires inside NetherPortalBlock.entityInside and EndPortalBlock.entityInside
     * BEFORE entity.setAsInsidePortal(...) is called.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityInsidePortalBlock(EntityInsideBlockEvent event) {
        if (!enabled) return;
        Material type = event.getBlock().getType();
        boolean isNetherPortal = type == Material.NETHER_PORTAL;
        boolean isEndPortal = type == Material.END_PORTAL;
        if (!isNetherPortal && !isEndPortal) return;

        // Only block outbound entry from S6 Overworld (allow returning from Nether/End & ignore S1 archive worlds)
        World world = event.getBlock().getWorld();
        if (!KEY_OVERWORLD.equals(world.getKey())) return;

        if (isNetherPortal && isNetherLocked()) {
            Entity entity = event.getEntity();
            if (entity instanceof Player player) {
                if (canBypass(player)) {
                    notifyAdminBypass(player, "Незер");
                    return;
                }
                event.setCancelled(true);
                notifyBlocked(player, true);
            } else {
                event.setCancelled(true);
            }
            return;
        }

        if (isEndPortal && isEndLocked()) {
            Entity entity = event.getEntity();
            if (entity instanceof Player player) {
                if (canBypass(player)) {
                    notifyAdminBypass(player, "Энд");
                    return;
                }
                event.setCancelled(true);
                notifyBlocked(player, false);
                if (player.getVelocity().getY() < 0.35) {
                    player.setVelocity(new Vector(0, 0.55, 0));
                }
            } else {
                event.setCancelled(true);
            }
        }
    }

    /**
     * Secondary portal block guard. On CanvasMC 26.4.1 EntityPortalEnterEvent implements Cancellable
     * and returns before setAsInsidePortal when cancelled.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        if (!enabled) return;
        World world = event.getLocation().getWorld();
        if (world == null || !KEY_OVERWORLD.equals(world.getKey())) return;

        PortalType type = event.getPortalType();
        boolean blockNether = type == PortalType.NETHER && isNetherLocked();
        boolean blockEnd = type == PortalType.ENDER && isEndLocked();
        if (!blockNether && !blockEnd) return;

        Entity entity = event.getEntity();
        if (entity instanceof Player player) {
            if (canBypass(player)) {
                notifyAdminBypass(player, blockNether ? "Незер" : "Энд");
                return;
            }
            if (event instanceof Cancellable cancellable) {
                cancellable.setCancelled(true);
            }
            notifyBlocked(player, blockNether);
            if (blockEnd && player.getVelocity().getY() < 0.35) {
                player.setVelocity(new Vector(0, 0.55, 0));
            }
        } else if (event instanceof Cancellable cancellable) {
            cancellable.setCancelled(true);
        }
    }

    // ==================== LEGACY BUKKIT PORTAL & TELEPORT GUARDS ====================

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        World toWorld = event.getTo() != null ? event.getTo().getWorld() : null;

        boolean targetNether = (toWorld != null && KEY_NETHER.equals(toWorld.getKey()))
            || (toWorld == null && event.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL && !KEY_NETHER.equals(player.getWorld().getKey()));
        boolean targetEnd = (toWorld != null && KEY_END.equals(toWorld.getKey()))
            || (toWorld == null && event.getCause() == PlayerTeleportEvent.TeleportCause.END_PORTAL && !KEY_END.equals(player.getWorld().getKey()));

        if (targetNether && isNetherLocked()) {
            if (canBypass(player)) {
                notifyAdminBypass(player, "Незер");
                return;
            }
            event.setCancelled(true);
            notifyBlocked(player, true);
            return;
        }

        if (targetEnd && isEndLocked()) {
            if (canBypass(player)) {
                notifyAdminBypass(player, "Энд");
                return;
            }
            event.setCancelled(true);
            notifyBlocked(player, false);
            player.setVelocity(new Vector(0, 0.5, 0));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        if (!enabled) return;
        World toWorld = event.getTo() != null ? event.getTo().getWorld() : null;
        if (isLockedWorld(toWorld)) {
            event.setCancelled(true);
            return;
        }
        PortalType type = event.getPortalType();
        if (type == PortalType.NETHER && isNetherLocked() && !KEY_NETHER.equals(event.getFrom().getWorld().getKey())) {
            event.setCancelled(true);
        } else if (type == PortalType.ENDER && isEndLocked() && !KEY_END.equals(event.getFrom().getWorld().getKey())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (!enabled) return;
        World from = event.getFrom().getWorld();
        World to = event.getTo() != null ? event.getTo().getWorld() : null;
        if (from == null || to == null || from.equals(to)) return;

        if (KEY_NETHER.equals(to.getKey()) && isNetherLocked()) {
            if (canBypass(event.getPlayer())) {
                notifyAdminBypass(event.getPlayer(), "Незер");
                return;
            }
            event.setCancelled(true);
            notifyBlocked(event.getPlayer(), true);
        } else if (KEY_END.equals(to.getKey()) && isEndLocked()) {
            if (canBypass(event.getPlayer())) {
                notifyAdminBypass(event.getPlayer(), "Энд");
                return;
            }
            event.setCancelled(true);
            notifyBlocked(event.getPlayer(), false);
        }
    }

    // ==================== FALLBACK WORLD-ENTRY ENFORCEMENT ====================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        if (!isLockedWorld(player.getWorld()) || canBypass(player)) {
            return;
        }
        boolean fromNether = KEY_NETHER.equals(player.getWorld().getKey());
        player.getScheduler().run(plugin, task -> {
            if (!player.isOnline()) return;
            if (isLockedWorld(player.getWorld()) && !canBypass(player)) {
                ejectToOverworld(player, fromNether);
            }
        }, null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        if (!isLockedWorld(player.getWorld()) || canBypass(player)) {
            return;
        }
        boolean fromNether = KEY_NETHER.equals(player.getWorld().getKey());
        player.getScheduler().run(plugin, task -> {
            if (!player.isOnline()) return;
            if (isLockedWorld(player.getWorld()) && !canBypass(player)) {
                ejectToOverworld(player, fromNether);
            }
        }, null);
    }

    private void notifyBlocked(Player player, boolean isNether) {
        long now = System.currentTimeMillis();
        long prev = lastNotifyMs.getOrDefault(player.getUniqueId(), 0L);
        if (now - prev < 3000L) {
            return;
        }
        lastNotifyMs.put(player.getUniqueId(), now);

        Component msg;
        Component bar;
        if (isNether) {
            if (netherUnlockAt != null) {
                String rem = formatRemaining(netherUnlockAt);
                msg = MM.deserialize(
                    "<gold>[BrimWorld]</gold> <red>🔥 Незер сейчас запечатан!</red> "
                    + "<gray>Откроется </gray><yellow>" + formatMsk(netherUnlockAt) + "</yellow> "
                    + "<gray>(осталось: </gray><aqua>" + rem + "</aqua><gray>).</gray>"
                );
                bar = MM.deserialize("<red>🔥 Незер запечатан • До открытия: </red><yellow>" + rem + "</yellow>");
            } else {
                msg = MM.deserialize("<gold>[BrimWorld]</gold> <red>🔥 Незер сейчас запечатан до распоряжения администрации.</red>");
                bar = MM.deserialize("<red>🔥 Незер сейчас запечатан</red>");
            }
        } else {
            if (endUnlockAt != null) {
                String rem = formatRemaining(endUnlockAt);
                msg = MM.deserialize(
                    "<gold>[BrimWorld]</gold> <light_purple>🌌 Энд сейчас запечатан!</light_purple> "
                    + "<gray>Откроется </gray><yellow>" + formatMsk(endUnlockAt) + "</yellow> "
                    + "<gray>(осталось: </gray><aqua>" + rem + "</aqua><gray>).</gray>"
                );
                bar = MM.deserialize("<light_purple>🌌 Энд запечатан • До открытия: </light_purple><yellow>" + rem + "</yellow>");
            } else {
                msg = MM.deserialize("<gold>[BrimWorld]</gold> <light_purple>🌌 Энд сейчас запечатан до дальнейших распоряжений администрации.</light_purple>");
                bar = MM.deserialize("<light_purple>🌌 Энд запечатан до распоряжения администрации</light_purple>");
            }
        }

        player.sendMessage(msg);
        player.sendActionBar(bar);
        player.playSound(player.getLocation(), Sound.BLOCK_RESPAWN_ANCHOR_DEPLETE, 0.7f, 0.7f);
    }

    private void notifyAdminBypass(Player player, String dimName) {
        long now = System.currentTimeMillis();
        long prev = lastNotifyMs.getOrDefault(player.getUniqueId(), 0L);
        if (now - prev < 5000L) return;
        lastNotifyMs.put(player.getUniqueId(), now);
        player.sendMessage(MM.deserialize("<dark_gray>[Админ-обход]</dark_gray> <yellow>" + dimName + " сейчас закрыт для обычных игроков.</yellow>"));
    }

    // ==================== COMMAND /dimlock ====================

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            sendStatus(sender);
            return true;
        }

        if (!sender.hasPermission("brimvanillaplus.admin")) {
            sender.sendMessage(MM.deserialize("<red>Недостаточно прав. Используйте /dimlock для просмотра статуса измерений.</red>"));
            return true;
        }

        String action = args[0].toLowerCase(Locale.ROOT);
        if (args.length < 2) {
            sender.sendMessage(MM.deserialize("<yellow>Использование: /dimlock [status | open <nether|end> | close <nether|end> | timer <nether|end> <ISO-8601|off>]</yellow>"));
            return true;
        }

        String target = args[1].toLowerCase(Locale.ROOT);
        boolean isNether = target.equals("nether") || target.equals("ад") || target.equals("незер");
        boolean isEnd = target.equals("end") || target.equals("энд") || target.equals("край");
        if (!isNether && !isEnd) {
            sender.sendMessage(MM.deserialize("<red>Укажите измерение: nether или end.</red>"));
            return true;
        }

        switch (action) {
            case "open", "unlock" -> {
                if (isNether) {
                    netherLocked = false;
                    netherUnlockAt = null;
                    netherAnnounced = true;
                    persistConfig();
                    broadcastUnlock("nether");
                    sender.sendMessage(MM.deserialize("<green>Незер открыт для всех игроков.</green>"));
                } else {
                    endLocked = false;
                    endUnlockAt = null;
                    endAnnounced = true;
                    persistConfig();
                    broadcastUnlock("end");
                    sender.sendMessage(MM.deserialize("<green>Энд открыт для всех игроков.</green>"));
                }
                return true;
            }
            case "close", "lock" -> {
                if (isNether) {
                    netherLocked = true;
                    netherAnnounced = false;
                    persistConfig();
                    ejectLockedPlayers();
                    sender.sendMessage(MM.deserialize("<yellow>Незер снова запечатан (игроки без обхода перенесены на спавн).</yellow>"));
                } else {
                    endLocked = true;
                    endUnlockAt = null;
                    endAnnounced = false;
                    persistConfig();
                    ejectLockedPlayers();
                    sender.sendMessage(MM.deserialize("<yellow>Энд снова запечатан (игроки без обхода перенесены на спавн).</yellow>"));
                }
                return true;
            }
            case "timer" -> {
                if (args.length < 3) {
                    sender.sendMessage(MM.deserialize("<yellow>Пример: /dimlock timer nether 2027-01-03T12:00:00+03:00 (или off)</yellow>"));
                    return true;
                }
                String raw = args[2];
                Instant parsed = raw.equalsIgnoreCase("off") || raw.equalsIgnoreCase("none") ? null : parseInstant(raw);
                if (!raw.equalsIgnoreCase("off") && !raw.equalsIgnoreCase("none") && parsed == null) {
                    sender.sendMessage(MM.deserialize("<red>Неверный формат времени. Используйте ISO-8601, например: 2027-01-03T12:00:00+03:00</red>"));
                    return true;
                }
                if (isNether) {
                    netherUnlockAt = parsed;
                    if (parsed != null) {
                        netherLocked = true;
                        netherAnnounced = false;
                    }
                } else {
                    endUnlockAt = parsed;
                    if (parsed != null) {
                        endLocked = true;
                        endAnnounced = false;
                    }
                }
                persistConfig();
                checkTimers(true);
                ejectLockedPlayers();
                sendStatus(sender);
                return true;
            }
            default -> {
                sender.sendMessage(MM.deserialize("<yellow>Использование: /dimlock [status | open <nether|end> | close <nether|end> | timer <nether|end> <ISO-8601|off>]</yellow>"));
                return true;
            }
        }
    }

    private void sendStatus(CommandSender sender) {
        World nether = Bukkit.getWorld(KEY_NETHER);
        String scale = nether != null ? String.format(Locale.ROOT, "%.0f:1", nether.getCoordinateScale()) : "?";
        String netherState = isNetherLocked()
            ? ("<red>ЗАКРЫТ</red>" + (netherUnlockAt != null
                ? " <gray>— откроется </gray><yellow>" + formatMsk(netherUnlockAt) + "</yellow> <gray>(осталось: </gray><aqua>" + formatRemaining(netherUnlockAt) + "</aqua><gray>)</gray>"
                : " <gray>— до распоряжения администрации</gray>"))
            : "<green>ОТКРЫТ</green>";
        String endState = isEndLocked()
            ? ("<light_purple>ЗАКРЫТ</light_purple>" + (endUnlockAt != null
                ? " <gray>— откроется </gray><yellow>" + formatMsk(endUnlockAt) + "</yellow> <gray>(осталось: </gray><aqua>" + formatRemaining(endUnlockAt) + "</aqua><gray>)</gray>"
                : " <gray>— до распоряжения администрации</gray>"))
            : "<green>ОТКРЫТ</green>";

        sender.sendMessage(MM.deserialize(
            "\n<gold><bold>✦ BrimWorld S6 — Статус измерений ✦</bold></gold>\n"
            + "<gray>• </gray><red>Незер</red> <dark_gray>(координаты " + scale + ")</dark_gray><gray>: </gray>" + netherState + "\n"
            + "<gray>• </gray><light_purple>Энд</light_purple><gray>: </gray>" + endState + "\n"
        ));
    }

    @Override
    public @NotNull List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            if (sender.hasPermission("brimvanillaplus.admin")) {
                return List.of("status", "open", "close", "timer").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
            }
            return List.of("status");
        }
        if (args.length == 2 && sender.hasPermission("brimvanillaplus.admin")) {
            return List.of("nether", "end").stream()
                .filter(s -> s.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("timer") && sender.hasPermission("brimvanillaplus.admin")) {
            return List.of("2027-01-03T12:00:00+03:00", "off");
        }
        return Collections.emptyList();
    }

    private static String formatMsk(Instant instant) {
        return ZonedDateTime.ofInstant(instant, MSK).format(FMT_MSK);
    }

    private static String formatRemaining(Instant target) {
        long sec = Duration.between(Instant.now(), target).getSeconds();
        if (sec <= 0) return "меньше минуты";
        long days = sec / 86400;
        long hours = (sec % 86400) / 3600;
        long mins = (sec % 3600) / 60;
        StringBuilder sb = new StringBuilder();
        if (days > 0) sb.append(days).append(" д. ");
        if (hours > 0 || days > 0) sb.append(hours).append(" ч. ");
        sb.append(mins).append(" мин.");
        return sb.toString().trim();
    }
}

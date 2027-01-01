package online.brimworld.vanillaplus;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Grants a join grace period (up to 60s, or until the player actually moves/acts + 2s grace tail)
 * so slow-loading clients (chunk/shader/Distant Horizons loading) cannot be killed by mobs
 * before the player even renders the world.
 *
 * Anti-abuse:
 *  - Re-logging within 60s of the previous protection (or within 15s of combat) caps protection to 5s.
 *  - Attacking, breaking, or placing blocks removes protection immediately.
 *  - Server-side teleports (EssentialsC first-join spawn, nLogin limbo) update the anchor instead of cancelling.
 */
public final class JoinProtectionFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private static final long FULL_GRACE_MS = 60_000L;
    private static final long RELOG_SHORT_GRACE_MS = 5_000L;
    private static final long MOVE_IGNORE_INITIAL_MS = 1_500L;
    private static final long MOVE_RELEASE_TAIL_MS = 2_000L;
    private static final long RELOG_COOLDOWN_MS = 60_000L;
    private static final long COMBAT_RELOG_WINDOW_MS = 15_000L;
    private static final double MOVE_THRESHOLD_SQ = 0.0625; // 0.25 blocks horizontally
    private static final double JUMP_THRESHOLD_Y = 0.45;

    private final BrimVanillaPlusPlugin plugin;
    private final Map<UUID, GraceSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastProtectionGrantMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastCombatMs = new ConcurrentHashMap<>();

    public JoinProtectionFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
    }

    public void stop() {
        for (GraceSession session : activeSessions.values()) {
            if (session.ticker != null) {
                session.ticker.cancel();
            }
        }
        activeSessions.clear();
        lastProtectionGrantMs.clear();
        lastCombatMs.clear();
    }

    public boolean isProtected(UUID uuid) {
        GraceSession session = activeSessions.get(uuid);
        if (session == null) {
            return false;
        }
        if (System.currentTimeMillis() >= session.expiresAtMs) {
            endSession(uuid, null, false);
            return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }

        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();

        Long prevGrant = lastProtectionGrantMs.get(uuid);
        Long prevCombat = lastCombatMs.get(uuid);
        boolean rapidRelog = prevGrant != null && (now - prevGrant) < RELOG_COOLDOWN_MS;
        boolean combatRelog = prevCombat != null && (now - prevCombat) < COMBAT_RELOG_WINDOW_MS;
        long durationMs = (rapidRelog || combatRelog) ? RELOG_SHORT_GRACE_MS : FULL_GRACE_MS;

        if (!rapidRelog) {
            lastProtectionGrantMs.put(uuid, now);
        }

        GraceSession old = activeSessions.remove(uuid);
        if (old != null && old.ticker != null) {
            old.ticker.cancel();
        }

        GraceSession session = new GraceSession(
            now,
            now + durationMs,
            player.getLocation().clone()
        );
        activeSessions.put(uuid, session);

        // Immediately drop aggro from any nearby mobs on the player's region thread
        player.getScheduler().runDelayed(plugin, task -> {
            if (!player.isOnline() || activeSessions.get(uuid) != session) {
                return;
            }
            dropNearbyMobAggro(player);
            sendStatusBar(player, session);
        }, null, 1L);

        // Periodic 1s countdown & expiry ticker on the player's EntityScheduler (100% Folia-safe)
        session.ticker = player.getScheduler().runAtFixedRate(
            plugin,
            task -> {
                if (!player.isOnline() || activeSessions.get(uuid) != session) {
                    task.cancel();
                    return;
                }
                if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) {
                    endSession(uuid, player, false);
                    return;
                }
                long current = System.currentTimeMillis();
                if (current >= session.expiresAtMs) {
                    endSession(uuid, player, true);
                    return;
                }
                dropNearbyMobAggro(player);
                sendStatusBar(player, session);
            },
            () -> activeSessions.remove(uuid, session),
            20L,
            20L
        );
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        GraceSession session = activeSessions.remove(uuid);
        if (session != null && session.ticker != null) {
            session.ticker.cancel();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        GraceSession session = activeSessions.get(player.getUniqueId());
        if (session == null || event.getTo() == null) {
            return;
        }
        // Server-side teleports (EssentialsC first-join spawn, nLogin, /tp) should not cancel join protection
        session.anchor = event.getTo().clone();
        session.ignoreMoveUntilMs = Math.max(session.ignoreMoveUntilMs, System.currentTimeMillis() + 500L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        GraceSession session = activeSessions.get(uuid);
        if (session == null || session.movingTailStarted) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < session.ignoreMoveUntilMs) {
            return;
        }
        Location to = event.getTo();
        Location anchor = session.anchor;
        if (to == null || anchor == null || to.getWorld() == null || !to.getWorld().equals(anchor.getWorld())) {
            return;
        }
        double dx = to.getX() - anchor.getX();
        double dz = to.getZ() - anchor.getZ();
        double dy = to.getY() - anchor.getY();
        if ((dx * dx + dz * dz) > MOVE_THRESHOLD_SQ || dy > JUMP_THRESHOLD_Y) {
            session.movingTailStarted = true;
            long shortened = now + MOVE_RELEASE_TAIL_MS;
            if (shortened < session.expiresAtMs) {
                session.expiresAtMs = shortened;
            }
            sendStatusBar(player, session);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        UUID uuid = player.getUniqueId();
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.VOID || cause == EntityDamageEvent.DamageCause.KILL) {
            return;
        }
        if (isProtected(uuid)) {
            event.setCancelled(true);
            if (player.getFireTicks() > 0 && (cause == EntityDamageEvent.DamageCause.FIRE
                || cause == EntityDamageEvent.DamageCause.FIRE_TICK
                || cause == EntityDamageEvent.DamageCause.LAVA)) {
                player.setFireTicks(0);
            }
            return;
        }
        // Track combat timestamp for anti-relog abuse
        if (event instanceof EntityDamageByEntityEvent) {
            lastCombatMs.put(uuid, System.currentTimeMillis());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerAttack(EntityDamageByEntityEvent event) {
        Player attacker = resolveAttackingPlayer(event.getDamager());
        if (attacker == null) {
            return;
        }
        UUID uuid = attacker.getUniqueId();
        lastCombatMs.put(uuid, System.currentTimeMillis());
        if (activeSessions.containsKey(uuid)) {
            endSession(uuid, attacker, true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMobTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() instanceof Player player && isProtected(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHostilePotion(EntityPotionEffectEvent event) {
        if (!(event.getEntity() instanceof Player player) || !isProtected(player.getUniqueId())) {
            return;
        }
        EntityPotionEffectEvent.Cause cause = event.getCause();
        if (cause == EntityPotionEffectEvent.Cause.ATTACK
            || cause == EntityPotionEffectEvent.Cause.ARROW
            || cause == EntityPotionEffectEvent.Cause.POTION_SPLASH
            || cause == EntityPotionEffectEvent.Cause.AREA_EFFECT_CLOUD
            || cause == EntityPotionEffectEvent.Cause.WARDEN) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (activeSessions.containsKey(player.getUniqueId())) {
            endSession(player.getUniqueId(), player, true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        if (activeSessions.containsKey(player.getUniqueId())) {
            endSession(player.getUniqueId(), player, true);
        }
    }

    private void endSession(UUID uuid, Player player, boolean notify) {
        GraceSession removed = activeSessions.remove(uuid);
        if (removed == null) {
            return;
        }
        if (removed.ticker != null) {
            removed.ticker.cancel();
        }
        if (notify && player != null && player.isOnline()) {
            player.sendActionBar(MM.deserialize("<gray>🛡 Защита при входе снята</gray>"));
        }
    }

    private static void dropNearbyMobAggro(Player player) {
        try {
            for (Entity near : player.getNearbyEntities(24.0, 16.0, 24.0)) {
                if (near instanceof Mob mob && player.equals(mob.getTarget())) {
                    mob.setTarget(null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void sendStatusBar(Player player, GraceSession session) {
        long remMs = Math.max(0L, session.expiresAtMs - System.currentTimeMillis());
        long remSec = (remMs + 999L) / 1000L;
        if (remSec <= 0) {
            return;
        }
        if (session.movingTailStarted) {
            player.sendActionBar(MM.deserialize(
                "<green>🛡 Защита при входе:</green> <yellow>" + remSec + "с</yellow>"
            ));
        } else {
            player.sendActionBar(MM.deserialize(
                "<green>🛡 Защита при входе:</green> <yellow>" + remSec + "с</yellow> <dark_gray>• начните движение, чтобы снять</dark_gray>"
            ));
        }
    }

    private static Player resolveAttackingPlayer(Entity damager) {
        if (damager instanceof Player p) {
            return p;
        }
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            return p;
        }
        return null;
    }

    private static final class GraceSession {
        volatile long ignoreMoveUntilMs;
        volatile long expiresAtMs;
        volatile Location anchor;
        volatile boolean movingTailStarted;
        volatile ScheduledTask ticker;

        GraceSession(long startedAtMs, long expiresAtMs, Location anchor) {
            this.ignoreMoveUntilMs = startedAtMs + MOVE_IGNORE_INITIAL_MS;
            this.expiresAtMs = expiresAtMs;
            this.anchor = anchor;
        }
    }
}

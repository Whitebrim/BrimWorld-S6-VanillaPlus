package online.brimworld.vanillaplus;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.util.TriState;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.GameRule;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Painting;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Portal to the Past (BrimWorld Season 1, 2022).
 *
 * Design guarantees:
 * 1. Zero inventory loss/dupe risk: Player inventory is NEVER cleared or serialized.
 *    Instead, visitors enter GameMode.SPECTATOR with full event locks.
 * 2. Crash & disconnect safety: Return coordinates are persisted atomically to both
 *    the player's PersistentDataContainer AND plugins/BrimVanillaPlus/past-sessions.yml
 *    BEFORE teleporting. Any player rejoining while in a Past world or with a saved
 *    session is unconditionally returned to their exact S6 location in SURVIVAL.
 * 3. Zero exploit surface: Blocks combat/lava/fall entry, cross-world spectator TP,
 *    /back or external TP into Past worlds, portals, and teleport commands while inside.
 * 4. Read-only museum worlds: autoSave=false, frozen time/weather/ticks, peaceful,
 *    frozen entity AI, zero chunk generation overhead outside S1 explored regions.
 */
public final class PastPortalFeature implements Listener, CommandExecutor, TabCompleter {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    public static final NamespacedKey KEY_S1_OVERWORLD = new NamespacedKey("brimworld", "s1_overworld");
    public static final NamespacedKey KEY_S1_NETHER = new NamespacedKey("brimworld", "s1_nether");
    public static final NamespacedKey KEY_S1_END = new NamespacedKey("brimworld", "s1_end");

    private static final NamespacedKey KEY_MC_OVERWORLD = NamespacedKey.minecraft("overworld");
    private static final NamespacedKey KEY_MC_NETHER = NamespacedKey.minecraft("the_nether");
    private static final NamespacedKey KEY_MC_END = NamespacedKey.minecraft("the_end");

    private static final Set<String> ALLOWED_PAST_COMMANDS = Set.of(
        "past", "s1", "прошлое", "назад", "present",
        "login", "l", "log", "register", "reg",
        "msg", "w", "tell", "r", "reply", "list",
        "skinweb", "site", "web", "skinportal", "скинсайт",
        "vc", "voicechat", "helpop"
    );

    private final JavaPlugin plugin;
    private final NamespacedKey pdcSessionKey;
    private final File sessionsFile;
    private final Object fileLock = new Object();

    private final boolean enabled;
    private final int cooldownSeconds;
    private final int combatSeconds;
    private final double s1SpawnX;
    private final double s1SpawnY;
    private final double s1SpawnZ;

    private volatile World s1Overworld;
    private volatile World s1Nether;
    private volatile World s1End;

    private final Map<UUID, PastSession> sessions = new ConcurrentHashMap<>();
    private final Set<UUID> activeInPast = ConcurrentHashMap.newKeySet();
    private final Set<UUID> transitionLock = ConcurrentHashMap.newKeySet();
    private final Set<UUID> allowingEnter = ConcurrentHashMap.newKeySet();
    private final Set<UUID> allowingExit = ConcurrentHashMap.newKeySet();
    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastToggleMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastCombatMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> recoveryShieldUntilMs = new ConcurrentHashMap<>();

    public record PastSession(
        String worldKey,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        String prevGameMode,
        long enteredAtMs
    ) {
        String serialize() {
            return worldKey + "|" + x + "|" + y + "|" + z + "|" + yaw + "|" + pitch + "|" + prevGameMode + "|" + enteredAtMs;
        }

        @Nullable
        static PastSession deserialize(@Nullable String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String[] p = raw.split("\\|");
            if (p.length < 7) return null;
            try {
                long entered = p.length >= 8 ? Long.parseLong(p[7]) : System.currentTimeMillis();
                return new PastSession(
                    p[0],
                    Double.parseDouble(p[1]),
                    Double.parseDouble(p[2]),
                    Double.parseDouble(p[3]),
                    Float.parseFloat(p[4]),
                    Float.parseFloat(p[5]),
                    p[6],
                    entered
                );
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
    }

    public PastPortalFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.pdcSessionKey = new NamespacedKey(plugin, "past_session");
        this.sessionsFile = new File(plugin.getDataFolder(), "past-sessions.yml");

        this.enabled = plugin.getConfig().getBoolean("past-portal.enabled", true);
        this.cooldownSeconds = Math.max(1, plugin.getConfig().getInt("past-portal.cooldown-seconds", 5));
        this.combatSeconds = Math.max(0, plugin.getConfig().getInt("past-portal.combat-lock-seconds", 10));
        this.s1SpawnX = plugin.getConfig().getDouble("past-portal.s1-spawn.x", 16.5);
        this.s1SpawnY = plugin.getConfig().getDouble("past-portal.s1-spawn.y", 92.0);
        this.s1SpawnZ = plugin.getConfig().getDouble("past-portal.s1-spawn.z", -16.5);
    }

    public void init() {
        loadSessionsFromDisk();
        if (!enabled) {
            plugin.getLogger().info("PastPortal отключён в config.yml.");
            return;
        }
        initPastWorlds();
    }

    public void shutdown() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            BossBar bar = bossBars.remove(player.getUniqueId());
            if (bar != null) {
                player.hideBossBar(bar);
            }
        }
        bossBars.clear();
        activeInPast.clear();
        saveSessionsToDisk();
    }

    private void initPastWorlds() {
        this.s1Overworld = loadPastWorld("s1_overworld", KEY_S1_OVERWORLD, World.Environment.NORMAL);
        this.s1Nether = loadPastWorld("s1_nether", KEY_S1_NETHER, World.Environment.NETHER);
        this.s1End = loadPastWorld("s1_end", KEY_S1_END, World.Environment.THE_END);
        plugin.getLogger().info(String.format(
            "PastPortal: загружены архивные измерения S1 [overworld=%s, nether=%s, end=%s]",
            s1Overworld != null ? s1Overworld.getKey() : "FAILED",
            s1Nether != null ? s1Nether.getKey() : "FAILED",
            s1End != null ? s1End.getKey() : "FAILED"
        ));
    }

    @Nullable
    private World loadPastWorld(String name, NamespacedKey key, World.Environment env) {
        try {
            World existing = Bukkit.getWorld(key);
            if (existing == null) {
                existing = Bukkit.getWorld(name);
            }
            World world = existing;
            if (world == null) {
                WorldCreator wc = WorldCreator.ofKey(key)
                    .environment(env)
                    .generator(new VoidChunkGenerator())
                    .generateStructures(false);
                world = Bukkit.createWorld(wc);
            }
            if (world != null) {
                final World loaded = world;
                try {
                    loaded.setAutoSave(false);
                } catch (Throwable ignored) {}
                Bukkit.getGlobalRegionScheduler().run(plugin, task -> configureMuseumWorld(loaded, env));
            }
            return world;
        } catch (Throwable t) {
            plugin.getLogger().severe("Не удалось загрузить измерение прошлого " + key + ": " + t.getMessage());
            t.printStackTrace();
            return null;
        }
    }

    private void configureMuseumWorld(World world, World.Environment env) {
        try {
            world.setAutoSave(false);
        } catch (Throwable ignored) {}
        try {
            world.setDifficulty(Difficulty.PEACEFUL);
        } catch (Throwable ignored) {}
        try {
            world.setStorm(false);
            world.setThundering(false);
            if (env == World.Environment.NORMAL) {
                world.setTime(6000L);
            }
        } catch (Throwable ignored) {}

        setRuleSafe(world, GameRules.ADVANCE_TIME, false);
        setRuleSafe(world, GameRules.ADVANCE_WEATHER, false);
        setRuleSafe(world, GameRules.SPAWN_MOBS, false);
        setRuleSafe(world, GameRules.SPAWN_MONSTERS, false);
        setRuleSafe(world, GameRules.SPAWN_PATROLS, false);
        setRuleSafe(world, GameRules.SPAWN_PHANTOMS, false);
        setRuleSafe(world, GameRules.SPAWN_WANDERING_TRADERS, false);
        setRuleSafe(world, GameRules.SPAWN_WARDENS, false);
        setRuleSafe(world, GameRules.SPAWNER_BLOCKS_WORK, false);
        setRuleSafe(world, GameRules.MOB_GRIEFING, false);
        setRuleSafe(world, GameRules.RANDOM_TICK_SPEED, 0);
        setRuleSafe(world, GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        setRuleSafe(world, GameRules.TNT_EXPLODES, false);
        setRuleSafe(world, GameRules.BLOCK_DROPS, false);
        setRuleSafe(world, GameRules.ENTITY_DROPS, false);
        setRuleSafe(world, GameRules.MOB_DROPS, false);
        setRuleSafe(world, GameRules.PVP, false);
        setRuleSafe(world, GameRules.RAIDS, false);
        setRuleSafe(world, GameRules.SPREAD_VINES, false);
        setRuleSafe(world, GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        setRuleSafe(world, GameRules.SPECTATORS_GENERATE_CHUNKS, true);
        setRuleSafe(world, GameRules.SHOW_ADVANCEMENT_MESSAGES, false);
        setRuleSafe(world, GameRules.SHOW_DEATH_MESSAGES, false);
        plugin.getLogger().info("PastPortal: музейный режим и gamerules применены для " + world.getKey());
    }

    private <T> void setRuleSafe(World world, GameRule<T> rule, T value) {
        try {
            world.setGameRule(rule, value);
        } catch (Throwable ignored) {}
    }

    public boolean isPastWorld(@Nullable World world) {
        if (world == null) return false;
        NamespacedKey k = world.getKey();
        return KEY_S1_OVERWORLD.equals(k) || KEY_S1_NETHER.equals(k) || KEY_S1_END.equals(k);
    }

    @Nullable
    private World resolvePastTarget(World presentWorld, boolean toSpawn) {
        if (toSpawn) {
            return s1Overworld;
        }
        NamespacedKey key = presentWorld.getKey();
        if (KEY_MC_OVERWORLD.equals(key)) return s1Overworld;
        if (KEY_MC_NETHER.equals(key)) return s1Nether;
        if (KEY_MC_END.equals(key)) return s1End;
        return null;
    }

    private String pastDimensionLabel(World world) {
        NamespacedKey k = world.getKey();
        if (KEY_S1_NETHER.equals(k)) return "Незер S1 (2022)";
        if (KEY_S1_END.equals(k)) return "Энд S1 (2022)";
        return "Верхний мир S1 (2022)";
    }

    // ==================== COMMAND ====================

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Эту команду может использовать только игрок.");
            return true;
        }
        if (!enabled) {
            player.sendMessage(MM.deserialize("<red>Портал в прошлое сейчас отключён.</red>"));
            return true;
        }
        if (!player.hasPermission("brimvanillaplus.past")) {
            player.sendMessage(MM.deserialize("<red>Недостаточно прав для использования портала в прошлое.</red>"));
            return true;
        }

        boolean wantSpawn = args.length > 0 && (
            args[0].equalsIgnoreCase("spawn")
                || args[0].equalsIgnoreCase("спавн")
                || args[0].equalsIgnoreCase("0")
        );

        UUID uuid = player.getUniqueId();

        // Already inside a Past world
        if (isPastWorld(player.getWorld())) {
            if (wantSpawn) {
                if (s1Overworld == null) {
                    player.sendMessage(MM.deserialize("<red>Мир 1 сезона не загружен.</red>"));
                    return true;
                }
                if (!transitionLock.add(uuid)) {
                    return true;
                }
                Location spawnLoc = new Location(s1Overworld, s1SpawnX, s1SpawnY, s1SpawnZ, 0f, 10f);
                allowingEnter.add(uuid);
                allowingExit.add(uuid);
                player.teleportAsync(spawnLoc).whenComplete((ok, err) -> {
                    allowingEnter.remove(uuid);
                    allowingExit.remove(uuid);
                    transitionLock.remove(uuid);
                    player.getScheduler().run(plugin, task -> {
                        if (Boolean.TRUE.equals(ok)) {
                            player.setGameMode(GameMode.SPECTATOR);
                            updateBossBar(player, s1Overworld);
                            player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.2f);
                            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <gray>Вы перенесены на спавн 1 сезона (</gray><yellow>16, 92, -16</yellow><gray>). Введите </gray><aqua>/past</aqua><gray> чтобы вернуться обратно в S6.</gray>"));
                        }
                    }, null);
                });
                return true;
            }
            // Return to Present (S6)
            returnToPresent(player, false);
            return true;
        }

        // Entering Past from S6
        if (!player.hasPermission("brimvanillaplus.admin")) {
            long now = System.currentTimeMillis();
            long last = lastToggleMs.getOrDefault(uuid, 0L);
            long remMs = (cooldownSeconds * 1000L) - (now - last);
            if (remMs > 0) {
                long sec = (remMs + 999) / 1000;
                player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Подождите ещё " + sec + " сек. перед повторным переходом.</red>"));
                return true;
            }
        }

        String blockReason = checkEntrySafety(player);
        if (blockReason != null) {
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>" + blockReason + "</red>"));
            return true;
        }

        World targetWorld = resolvePastTarget(player.getWorld(), wantSpawn);
        if (targetWorld == null) {
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Архивное измерение S1 для этого мира недоступно.</red>"));
            return true;
        }

        enterPast(player, targetWorld, wantSpawn);
        return true;
    }

    @Override
    public @NotNull List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            if ("spawn".startsWith(prefix)) {
                return List.of("spawn");
            }
        }
        return Collections.emptyList();
    }

    @Nullable
    private String checkEntrySafety(Player player) {
        if (player.isDead()) return "Нельзя открыть портал во время смерти.";
        if (player.isSleeping()) return "Сначала встаньте с кровати.";
        if (player.isInsideVehicle()) return "Сначала слезьте с транспорта/сиденья.";
        if (player.getFireTicks() > 0) return "Нельзя уйти в прошлое, пока вы горите!";

        Location loc = player.getLocation();
        Block feet = loc.getBlock();
        Block below = loc.clone().subtract(0, 1, 0).getBlock();
        if (feet.getType() == Material.LAVA || below.getType() == Material.LAVA) {
            return "Нельзя открыть портал в лаве!";
        }

        if (!player.hasPermission("brimvanillaplus.admin") && player.getGameMode() == GameMode.SURVIVAL) {
            if (combatSeconds > 0) {
                long now = System.currentTimeMillis();
                long lastHit = lastCombatMs.getOrDefault(player.getUniqueId(), 0L);
                long rem = (combatSeconds * 1000L) - (now - lastHit);
                if (rem > 0) {
                    long sec = (rem + 999) / 1000;
                    return "Вы недавно получили урон! Подождите " + sec + " сек.";
                }
            }

            if (player.getFallDistance() > 2.0f) {
                return "Нельзя открыть портал во время падения!";
            }
            if (!player.isOnGround() && !player.isInWater() && !player.isGliding() && !player.isFlying()) {
                boolean nearSupport = false;
                for (int dy = 1; dy <= 3; dy++) {
                    Material m = loc.clone().subtract(0, dy, 0).getBlock().getType();
                    if (!m.isAir()) {
                        nearSupport = true;
                        break;
                    }
                }
                if (!nearSupport) {
                    return "Встаньте на твёрдую поверхность, чтобы открыть портал в прошлое.";
                }
            }
        }
        return null;
    }

    private void enterPast(Player player, World targetWorld, boolean toSpawn) {
        UUID uuid = player.getUniqueId();
        if (!transitionLock.add(uuid)) {
            return;
        }

        Location origin = player.getLocation().clone();
        GameMode prevMode = player.getGameMode();
        if (prevMode == GameMode.SPECTATOR && !player.hasPermission("brimvanillaplus.admin")) {
            prevMode = GameMode.SURVIVAL;
        }

        PastSession session = new PastSession(
            origin.getWorld().getKey().asString(),
            origin.getX(),
            origin.getY(),
            origin.getZ(),
            origin.getYaw(),
            origin.getPitch(),
            prevMode.name(),
            System.currentTimeMillis()
        );

        // Persist return state BEFORE teleporting (both PDC and disk)
        saveSession(player, session);
        activeInPast.add(uuid);
        lastToggleMs.put(uuid, System.currentTimeMillis());

        Location dest;
        if (toSpawn) {
            dest = new Location(targetWorld, s1SpawnX, s1SpawnY, s1SpawnZ, 0f, 10f);
        } else {
            double clampedY = Math.max(targetWorld.getMinHeight() + 8.0, Math.min(targetWorld.getMaxHeight() - 8.0, origin.getY() + 0.5));
            dest = new Location(targetWorld, origin.getX(), clampedY, origin.getZ(), origin.getYaw(), origin.getPitch());
        }

        // Play departure effect at origin and switch to SPECTATOR before arrival
        // so the client never sees a 1-tick suffocation or fall glitch if S1 has blocks at origin XYZ.
        origin.getWorld().spawnParticle(Particle.REVERSE_PORTAL, origin.clone().add(0, 1.0, 0), 35, 0.45, 0.7, 0.45, 0.05);
        recoveryShieldUntilMs.remove(uuid);
        final GameMode rollbackMode = prevMode;
        allowingEnter.add(uuid);
        player.setGameMode(GameMode.SPECTATOR);
        player.setFallDistance(0f);

        player.teleportAsync(dest).whenComplete((ok, err) -> {
            allowingEnter.remove(uuid);
            transitionLock.remove(uuid);

            player.getScheduler().run(plugin, task -> {
                if (!Boolean.TRUE.equals(ok) || err != null) {
                    activeInPast.remove(uuid);
                    clearSession(player);
                    player.setGameMode(rollbackMode);
                    player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Не удалось перенестись в 1 сезон. Попробуйте ещё раз.</red>"));
                    return;
                }

                player.setGameMode(GameMode.SPECTATOR);
                player.setFallDistance(0f);
                updateBossBar(player, targetWorld);

                Location arrived = player.getLocation();
                arrived.getWorld().spawnParticle(Particle.REVERSE_PORTAL, arrived.clone().add(0, 1.0, 0), 40, 0.5, 0.8, 0.5, 0.05);
                player.playSound(arrived, Sound.BLOCK_PORTAL_TRAVEL, 0.25f, 1.35f);
                player.playSound(arrived, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 1.0f);

                player.showTitle(Title.title(
                    MM.deserialize("<gradient:#f5c542:#c084fc><bold>✦ BrimWorld S1 ✦</bold></gradient>"),
                    MM.deserialize("<gray>" + pastDimensionLabel(targetWorld) + " • Вы в режиме наблюдателя</gray>"),
                    Title.Times.times(Duration.ofMillis(300), Duration.ofMillis(2600), Duration.ofMillis(800))
                ));

                // Check if this chunk was ever explored in S1 (void check)
                int highest = targetWorld.getHighestBlockYAt(arrived.getBlockX(), arrived.getBlockZ());
                boolean looksUnexplored = highest <= targetWorld.getMinHeight()
                    && targetWorld.getBlockAt(arrived.getBlockX(), highest, arrived.getBlockZ()).getType().isAir();

                if (looksUnexplored) {
                    player.sendMessage(MM.deserialize(
                        "<gold>[Прошлое]</gold> <yellow>В 1 сезоне до этих координат ещё не добирались (край исследованного мира).</yellow>\n"
                        + "<gray>Введите </gray><aqua>/past spawn</aqua><gray> чтобы перелететь на спавн S1, или </gray><aqua>/past</aqua><gray> чтобы вернуться в S6.</gray>"
                    ));
                } else {
                    player.sendMessage(MM.deserialize(
                        "<gold>[Прошлое]</gold> <gray>Добро пожаловать в </gray><light_purple>BrimWorld S1 (весна 2022)</light_purple><gray>! "
                        + "Ваш инвентарь в полной безопасности. Введите </gray><aqua>/past</aqua><gray> чтобы вернуться в настоящее, или </gray><aqua>/past spawn</aqua><gray> на спавн S1.</gray>"
                    ));
                }
            }, null);
        });
    }

    private void returnToPresent(Player player, boolean recoveryReason) {
        UUID uuid = player.getUniqueId();
        if (!transitionLock.add(uuid)) {
            return;
        }

        PastSession session = getSession(player);
        Location returnLoc = resolveReturnLocation(session);
        GameMode targetMode = resolveReturnGameMode(player, session);

        lastToggleMs.put(uuid, System.currentTimeMillis());

        allowingExit.add(uuid);
        player.teleportAsync(returnLoc).whenComplete((ok, err) -> {
            allowingExit.remove(uuid);
            transitionLock.remove(uuid);

            player.getScheduler().run(plugin, task -> {
                if (!Boolean.TRUE.equals(ok) || err != null) {
                    if (!recoveryReason) {
                        player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Ошибка возврата, пробуем ещё раз...</red>"));
                    }
                    // Retry once after 1 second
                    player.getScheduler().runDelayed(plugin, retry -> {
                        if (player.isOnline() && (isPastWorld(player.getWorld()) || getSession(player) != null)) {
                            returnToPresent(player, true);
                        }
                    }, null, 20L);
                    return;
                }

                activeInPast.remove(uuid);
                clearSession(player);
                hideBossBar(player);

                if (recoveryReason) {
                    // Shield against auth plugins (nLogin Limbo) restoring stale SPECTATOR mode
                    // after async premium auto-login or delayed /login.
                    recoveryShieldUntilMs.put(uuid, System.currentTimeMillis() + 60_000L);
                }

                player.setFallDistance(0f);
                allowingExit.add(uuid);
                try {
                    player.setGameMode(targetMode);
                    if (targetMode == GameMode.SURVIVAL) {
                        player.setAllowFlight(false);
                        player.setFlying(false);
                    }
                } finally {
                    allowingExit.remove(uuid);
                }

                Location back = player.getLocation();
                back.getWorld().spawnParticle(Particle.PORTAL, back.clone().add(0, 1.0, 0), 30, 0.4, 0.7, 0.4, 0.08);
                player.playSound(back, Sound.ENTITY_ENDERMAN_TELEPORT, 0.5f, 1.15f);

                if (recoveryReason) {
                    player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <green>Вы вышли в Прошлом — безопасно вернули вас обратно в BrimWorld S6!</green>"));
                } else {
                    player.showTitle(Title.title(
                        MM.deserialize("<gradient:#38bdf8:#4ade80><bold>✦ BrimWorld S6 ✦</bold></gradient>"),
                        MM.deserialize("<gray>Вы вернулись в настоящее</gray>"),
                        Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(1400), Duration.ofMillis(500))
                    ));
                    player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <green>Вы вернулись в настоящее (BrimWorld S6).</green>"));
                }
            }, null);
        });
    }

    private Location resolveReturnLocation(@Nullable PastSession session) {
        if (session != null) {
            NamespacedKey key = NamespacedKey.fromString(session.worldKey());
            World w = key != null ? Bukkit.getWorld(key) : null;
            if (w != null && !isPastWorld(w)) {
                return new Location(w, session.x(), session.y(), session.z(), session.yaw(), session.pitch());
            }
        }
        World overworld = Bukkit.getWorld(KEY_MC_OVERWORLD);
        if (overworld == null && !Bukkit.getWorlds().isEmpty()) {
            overworld = Bukkit.getWorlds().get(0);
        }
        return overworld != null ? overworld.getSpawnLocation().clone().add(0.5, 0.5, 0.5) : new Location(null, 0, 100, 0);
    }

    private GameMode resolveReturnGameMode(Player player, @Nullable PastSession session) {
        if (session != null && player.hasPermission("brimvanillaplus.admin")) {
            try {
                GameMode saved = GameMode.valueOf(session.prevGameMode());
                if (saved != GameMode.SPECTATOR) {
                    return saved;
                }
            } catch (IllegalArgumentException ignored) {}
        }
        return GameMode.SURVIVAL;
    }

    // ==================== BOSSBAR ====================

    private void updateBossBar(Player player, World pastWorld) {
        hideBossBar(player);
        Component title = MM.deserialize(
            "<gold>⏳</gold> <light_purple><bold>Прошлое</bold></light_purple> <dark_gray>•</dark_gray> "
            + "<yellow>" + pastDimensionLabel(pastWorld) + "</yellow> <dark_gray>•</dark_gray> "
            + "<aqua>/past</aqua> <gray>вернуться</gray>"
        );
        BossBar bar = BossBar.bossBar(title, 1.0f, BossBar.Color.PURPLE, BossBar.Overlay.NOTCHED_6);
        bossBars.put(player.getUniqueId(), bar);
        player.showBossBar(bar);
    }

    private void hideBossBar(Player player) {
        BossBar old = bossBars.remove(player.getUniqueId());
        if (old != null) {
            player.hideBossBar(old);
        }
    }

    // ==================== SESSION PERSISTENCE ====================

    @Nullable
    private PastSession getSession(Player player) {
        PastSession inMem = sessions.get(player.getUniqueId());
        if (inMem != null) return inMem;
        PersistentDataContainer pdc = player.getPersistentDataContainer();
        String raw = pdc.get(pdcSessionKey, PersistentDataType.STRING);
        return PastSession.deserialize(raw);
    }

    private void saveSession(Player player, PastSession session) {
        sessions.put(player.getUniqueId(), session);
        player.getPersistentDataContainer().set(pdcSessionKey, PersistentDataType.STRING, session.serialize());
        saveSessionsToDisk();
    }

    private void clearSession(Player player) {
        sessions.remove(player.getUniqueId());
        player.getPersistentDataContainer().remove(pdcSessionKey);
        saveSessionsToDisk();
    }

    private void loadSessionsFromDisk() {
        sessions.clear();
        if (!sessionsFile.exists()) return;
        synchronized (fileLock) {
            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(sessionsFile);
            ConfigurationSection sec = cfg.getConfigurationSection("sessions");
            if (sec == null) return;
            for (String uuidStr : sec.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(uuidStr);
                    PastSession s = PastSession.deserialize(sec.getString(uuidStr));
                    if (s != null) {
                        sessions.put(uuid, s);
                    }
                } catch (IllegalArgumentException ignored) {}
            }
        }
        if (!sessions.isEmpty()) {
            plugin.getLogger().info("PastPortal: загружено " + sessions.size() + " сохранённых сессий возврата после перезапуска/выхода.");
        }
    }

    private void saveSessionsToDisk() {
        synchronized (fileLock) {
            try {
                if (!plugin.getDataFolder().exists()) {
                    plugin.getDataFolder().mkdirs();
                }
                YamlConfiguration cfg = new YamlConfiguration();
                for (Map.Entry<UUID, PastSession> e : sessions.entrySet()) {
                    cfg.set("sessions." + e.getKey().toString(), e.getValue().serialize());
                }
                File tmp = new File(plugin.getDataFolder(), "past-sessions.yml.tmp");
                cfg.save(tmp);
                try {
                    Files.move(tmp.toPath(), sessionsFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp.toPath(), sessionsFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                plugin.getLogger().warning("PastPortal: не удалось сохранить past-sessions.yml: " + e.getMessage());
            }
        }
    }

    // ==================== CRASH / REJOIN / QUIT SAFETY ====================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        hideBossBar(player);
        activeInPast.remove(uuid);
        lastCombatMs.remove(uuid);

        // Restore non-spectator GameMode BEFORE playerdata saves to disk so auth plugins
        // (nLogin Limbo) never snapshot SPECTATOR on the next login.
        // Keep the saved PastSession in PDC + past-sessions.yml so onPlayerJoin teleports
        // the player safely back to their exact S6 location (damage in Past is cancelled).
        PastSession session = getSession(player);
        if (isPastWorld(player.getWorld()) || session != null) {
            GameMode targetMode = resolveReturnGameMode(player, session);
            allowingExit.add(uuid);
            try {
                player.setGameMode(targetMode);
                if (targetMode == GameMode.SURVIVAL) {
                    player.setAllowFlight(false);
                    player.setFlying(false);
                }
            } finally {
                allowingExit.remove(uuid);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        PastSession session = getSession(player);
        if (!activeInPast.contains(uuid) && (isPastWorld(player.getWorld()) || session != null)) {
            // Immediately strip SPECTATOR at LOWEST priority (before nLogin Limbo snapshots stats)
            // in case the previous shutdown was an abrupt crash without PlayerQuitEvent.
            GameMode targetMode = resolveReturnGameMode(player, session);
            recoveryShieldUntilMs.put(uuid, System.currentTimeMillis() + 60_000L);
            allowingExit.add(uuid);
            try {
                if (player.getGameMode() == GameMode.SPECTATOR) {
                    player.setGameMode(targetMode);
                }
                if (targetMode == GameMode.SURVIVAL) {
                    player.setAllowFlight(false);
                    player.setFlying(false);
                }
            } finally {
                allowingExit.remove(uuid);
            }
            scheduleRecovery(player);
        }
    }

    private void scheduleRecovery(Player player) {
        // Self-cancelling repeating recovery task: immediately attempts return on tick 1,
        // and keeps retrying every second if an auth plugin (nLogin) temporarily blocks teleports
        // until the player logs in. Cancels automatically once safely back in S6 or offline.
        UUID uuid = player.getUniqueId();
        player.getScheduler().runAtFixedRate(plugin, task -> {
            if (!player.isOnline() || activeInPast.contains(uuid)) {
                task.cancel();
                return;
            }
            if (!isPastWorld(player.getWorld()) && getSession(player) == null) {
                task.cancel();
                return;
            }
            returnToPresent(player, true);
        }, null, 1L, 20L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        if (isPastWorld(event.getRespawnLocation().getWorld()) || isPastWorld(event.getPlayer().getWorld())) {
            PastSession session = getSession(event.getPlayer());
            event.setRespawnLocation(resolveReturnLocation(session));
            activeInPast.remove(event.getPlayer().getUniqueId());
            clearSession(event.getPlayer());
            hideBossBar(event.getPlayer());
            event.getPlayer().getScheduler().run(plugin, task -> event.getPlayer().setGameMode(GameMode.SURVIVAL), null);
        }
    }

    // ==================== ANTI-EXPLOIT & VISITOR LOCKS ====================

    private boolean isProtectedPastPlayer(Player player) {
        return isPastWorld(player.getWorld()) || sessions.containsKey(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        World from = event.getFrom().getWorld();
        World to = event.getTo() != null ? event.getTo().getWorld() : null;
        if (from == null || to == null) return;

        boolean fromPast = isPastWorld(from);
        boolean toPast = isPastWorld(to);

        // 1. Block ANY unauthorized entry into a Past world (e.g. /back, /tp, /tpa, /home)
        if (toPast && !fromPast && !allowingEnter.contains(uuid)) {
            event.setCancelled(true);
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Вход в прошлое возможен только командой </red><aqua>/past</aqua><red>.</red>"));
            return;
        }

        // 2. Block Spectator hotbar teleporting out of Past or across worlds
        if (fromPast && event.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE && !toPast) {
            event.setCancelled(true);
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Введите </red><aqua>/past</aqua><red> чтобы вернуться в настоящее.</red>"));
            return;
        }

        // 3. Block leaving a Past world via external teleports (/spawn, /home, /tpa, /tp)
        if (fromPast && !toPast && !allowingExit.contains(uuid)) {
            event.setCancelled(true);
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Чтобы покинуть прошлое, используйте команду </red><aqua>/past</aqua><red>.</red>"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPortal(PlayerPortalEvent event) {
        if (isPastWorld(event.getFrom().getWorld()) || (event.getTo() != null && isPastWorld(event.getTo().getWorld()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (isPastWorld(player.getWorld())
            && event.getNewGameMode() != GameMode.SPECTATOR
            && !allowingExit.contains(uuid)) {
            event.setCancelled(true);
            return;
        }

        // Block stale plugin-triggered SPECTATOR restoration (e.g. nLogin Limbo) right after
        // recovering a player who disconnected while in the Past. Manual /gamemode commands still work.
        if (!isPastWorld(player.getWorld())
            && !activeInPast.contains(uuid)
            && !allowingEnter.contains(uuid)
            && event.getNewGameMode() == GameMode.SPECTATOR
            && event.getCause() == PlayerGameModeChangeEvent.Cause.PLUGIN) {
            Long shieldUntil = recoveryShieldUntilMs.get(uuid);
            if (shieldUntil != null && System.currentTimeMillis() < shieldUntil) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!isPastWorld(player.getWorld())) return;
        if (player.hasPermission("brimvanillaplus.admin")) return;

        String msg = event.getMessage().trim();
        if (!msg.startsWith("/")) return;
        String base = msg.substring(1).split("\\s+")[0].toLowerCase(Locale.ROOT);
        int colon = base.indexOf(':');
        if (colon >= 0) {
            base = base.substring(colon + 1);
        }
        if (!ALLOWED_PAST_COMMANDS.contains(base)) {
            event.setCancelled(true);
            player.sendMessage(MM.deserialize("<gold>[Прошлое]</gold> <red>Эта команда недоступна в Прошлом. Введите </red><aqua>/past</aqua><red> чтобы вернуться в S6.</red>"));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCombatDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player victim) {
            if (isProtectedPastPlayer(victim)) return;
            if (event.getFinalDamage() > 0.0) {
                lastCombatMs.put(victim.getUniqueId(), System.currentTimeMillis());
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (isPastWorld(event.getEntity().getWorld())) {
            event.setCancelled(true);
            return;
        }
        if (event.getEntity() instanceof Player player && !activeInPast.contains(player.getUniqueId()) && getSession(player) != null) {
            // Protect orphaned player during recovery teleport
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (isPastWorld(event.getEntity().getWorld()) || isPastWorld(event.getDamager().getWorld())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (!isPastWorld(player.getWorld())) return;

        // Recover orphaned player if join teleport was delayed by auth
        if (!activeInPast.contains(player.getUniqueId())) {
            returnToPresent(player, true);
            return;
        }

        // Prevent falling deep into void below minHeight
        if (event.getTo().getY() < player.getWorld().getMinHeight() - 16) {
            Location safe = event.getFrom().clone();
            safe.setY(player.getWorld().getMinHeight() + 8);
            event.setTo(safe);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player p && isProtectedPastPlayer(p)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player p && isProtectedPastPlayer(p)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (isPastWorld(event.getEntity().getWorld())) {
            event.setCancelled(true);
        } else if (event.getEntity() instanceof Player p && isProtectedPastPlayer(p)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHand(PlayerSwapHandItemsEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractAtEntity(PlayerInteractAtEntityEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (isProtectedPastPlayer(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    // ==================== FROZEN MUSEUM WORLD PROTECTION ====================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (!isPastWorld(event.getWorld())) return;
        for (Entity entity : event.getEntities()) {
            freezeMuseumEntity(entity);
        }
    }

    private void freezeMuseumEntity(Entity entity) {
        if (entity instanceof Player) return;
        try {
            entity.setInvulnerable(true);
            entity.setSilent(true);
            if (entity instanceof Mob mob) {
                mob.setAI(false);
                mob.setAware(false);
                mob.setGravity(false);
            } else if (entity instanceof ArmorStand || entity instanceof ItemFrame || entity instanceof Painting) {
                entity.setInvulnerable(true);
            }
        } catch (Throwable ignored) {}
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        if (isPastWorld(event.getLocation().getWorld())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (isPastWorld(event.getLocation().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (isPastWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHangingBreak(HangingBreakEvent event) {
        if (isPastWorld(event.getEntity().getWorld())) event.setCancelled(true);
    }
}

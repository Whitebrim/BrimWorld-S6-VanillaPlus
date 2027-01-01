package online.brimworld.vanillaplus;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automated idle-daily & on-demand server restart manager for BrimWorld S6 (PufferPanel autorestart):
 *  - Daily idle restart: once per calendar day (after minimum uptime, default 12h),
 *    automatically restarts cleanly as soon as 0 players are online for 30s — at any time of day.
 *  - 48h daytime fallback: if the server hasn't restarted for >= 48 hours (e.g. AFK farms keeping online > 0),
 *    starts a graceful 5-minute countdown during daytime (default 12:00–22:00 MSK) with player postpone button.
 *  - On-demand admin restarts (`/brimrestart 3m Обновление плагинов`, `force`, `empty`, `delay`, `cancel`, `now`, `status`).
 *  - Instant 1-player postpone (`/delay`): adds +5 min immediately; once <= 90s remain, can be extended again
 *    by +5 min up to 3 times total (+15 min max).
 *  - Ready button (`/ready` — «Можно перезагружать»): once the player(s) who postponed finish their tasks,
 *    clicking it immediately accelerates the countdown to 30s (or 15s if solo online).
 */
public final class AutoRestartFeature implements Listener, CommandExecutor, TabCompleter {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+)\\s*([hHчЧmMмМsSсС]?)");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    private static final Set<Integer> ANNOUNCE_SECONDS = Set.of(
        900, 600, 300, 180, 120, 90, 60, 30, 15, 10, 5, 4, 3, 2, 1
    );
    private static final int BOSSBAR_SHOW_SECONDS = 300; // show BossBar within last 5 min

    private final BrimVanillaPlusPlugin plugin;
    private final long startedAtMs = System.currentTimeMillis();

    // Config values
    private boolean enabled = true;
    private ZoneId zoneId = ZoneId.of("Europe/Moscow");
    private int minDailyUptimeHours = 12;
    private int forceAfterUptimeHours = 48;
    private LocalTime daytimeStart = LocalTime.of(12, 0);
    private LocalTime daytimeEnd = LocalTime.of(22, 0);
    private int emptyGraceSeconds = 30;
    private int defaultCountdownSeconds = 300;
    private int postponeMinutes = 5;
    private int maxPostpones = 3;
    private int extendWindowSeconds = 90;
    private int readyCountdownSeconds = 30;

    // Runtime state (accessed from GlobalRegionScheduler & commands)
    private volatile ScheduledTask mainTask;
    private volatile Mode mode = Mode.IDLE;
    private volatile String activeReason = "Плановая перезагрузка";
    private volatile boolean allowPostpone = true;
    private volatile boolean shuttingDown = false;

    private volatile long countdownEndMs = 0L;
    private volatile int initialCountdownSeconds = 300;
    private volatile int lastAnnouncedSec = Integer.MAX_VALUE;
    private volatile int postponesUsed = 0;

    private volatile long emptySinceMs = 0L;
    private volatile LocalDate startedDate;
    private volatile long nextForceAttemptMs = 0L;

    // Players who currently hold an active postpone and haven't clicked "Можно перезагружать" yet
    private final Map<UUID, String> postponedBy = new ConcurrentHashMap<>();
    private volatile BossBar bossBar;

    public AutoRestartFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
        loadConfig();
        this.startedDate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(startedAtMs), zoneId).toLocalDate();
        this.nextForceAttemptMs = startedAtMs + forceAfterUptimeHours * 3600_000L;
    }

    private void loadConfig() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("auto-restart");
        if (sec == null) {
            return;
        }
        this.enabled = sec.getBoolean("enabled", true);
        try {
            this.zoneId = ZoneId.of(sec.getString("timezone", "Europe/Moscow"));
        } catch (Exception ignored) {
            this.zoneId = ZoneId.of("Europe/Moscow");
        }
        this.minDailyUptimeHours = Math.max(1, sec.getInt("min-daily-uptime-hours", 12));
        this.forceAfterUptimeHours = Math.max(0, sec.getInt("force-after-uptime-hours", 48));
        try {
            this.daytimeStart = LocalTime.parse(sec.getString("daytime-start", "12:00"));
        } catch (Exception ignored) {
            this.daytimeStart = LocalTime.of(12, 0);
        }
        try {
            this.daytimeEnd = LocalTime.parse(sec.getString("daytime-end", "22:00"));
        } catch (Exception ignored) {
            this.daytimeEnd = LocalTime.of(22, 0);
        }
        this.emptyGraceSeconds = Math.max(5, sec.getInt("empty-grace-seconds", 30));
        this.defaultCountdownSeconds = Math.max(10, sec.getInt("default-countdown-seconds", 300));
        this.postponeMinutes = Math.max(1, sec.getInt("postpone-minutes", 5));
        this.maxPostpones = Math.max(0, sec.getInt("max-postpones", 3));
        this.extendWindowSeconds = Math.max(20, sec.getInt("extend-window-seconds", 90));
        this.readyCountdownSeconds = Math.max(10, sec.getInt("ready-countdown-seconds", 30));
    }

    public void start() {
        if (mainTask != null) {
            mainTask.cancel();
        }
        this.mainTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> tick(), 20L, 20L);
        if (enabled) {
            plugin.getLogger().info("AutoRestart: тихая перезагрузка 1 раз в день при 0 игроков (аптайм >= "
                + minDailyUptimeHours + "ч); дневная страховка (" + daytimeStart + "–" + daytimeEnd + " " + zoneId
                + ") после " + forceAfterUptimeHours + "ч аптайма; перенос +" + postponeMinutes + "м x" + maxPostpones + ".");
        }
    }

    public void stop() {
        if (mainTask != null) {
            mainTask.cancel();
            mainTask = null;
        }
        clearBossBar();
        postponedBy.clear();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        emptySinceMs = 0L;
        BossBar bar = this.bossBar;
        if (bar != null && mode == Mode.COUNTDOWN) {
            p.getScheduler().runDelayed(plugin, t -> {
                BossBar current = this.bossBar;
                if (p.isOnline() && current != null && mode == Mode.COUNTDOWN) {
                    p.showBossBar(current);
                }
            }, null, 5L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        postponedBy.remove(event.getPlayer().getUniqueId());
    }

    private void tick() {
        if (shuttingDown) {
            return;
        }
        long now = System.currentTimeMillis();

        // 1. Automatic idle-daily & 48h-daytime checks when IDLE
        if (enabled && mode == Mode.IDLE) {
            checkAutomaticRestart(now);
        }

        // 2. Manual/automatic waiting for server to become empty
        if (mode == Mode.WAITING_FOR_EMPTY) {
            int online = Bukkit.getOnlinePlayers().size();
            if (online == 0) {
                if (emptySinceMs == 0L) {
                    emptySinceMs = now;
                    plugin.getLogger().info("AutoRestart: сервер пуст, перезагрузка через " + emptyGraceSeconds
                        + "с (причина: " + activeReason + ").");
                } else if ((now - emptySinceMs) >= emptyGraceSeconds * 1000L) {
                    executeShutdown();
                    return;
                }
            } else if (emptySinceMs != 0L) {
                emptySinceMs = 0L;
                plugin.getLogger().info("AutoRestart: игрок зашёл во время буфера — продолжаем ждать пустого сервера.");
            }
            return;
        }

        // 3. Active countdown
        if (mode == Mode.COUNTDOWN) {
            long remMs = countdownEndMs - now;
            int remSec = (int) Math.ceil(remMs / 1000.0);
            if (remSec <= 0) {
                executeShutdown();
                return;
            }

            updateBossBar(remSec);

            if (remSec < lastAnnouncedSec && ANNOUNCE_SECONDS.contains(remSec)) {
                lastAnnouncedSec = remSec;
                broadcastCountdownStep(remSec);
            }
        }
    }

    private void checkAutomaticRestart(long now) {
        long uptimeMs = now - startedAtMs;
        ZonedDateTime nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zoneId);

        // Rule A: Once per calendar day (once uptime >= minDailyUptimeHours),
        // restart quietly at ANY hour as soon as 0 players are online for emptyGraceSeconds.
        boolean eligibleForDailyIdle = nowZdt.toLocalDate().isAfter(startedDate)
            && uptimeMs >= minDailyUptimeHours * 3600_000L;

        if (eligibleForDailyIdle) {
            if (Bukkit.getOnlinePlayers().isEmpty()) {
                if (emptySinceMs == 0L) {
                    emptySinceMs = now;
                    plugin.getLogger().info("AutoRestart: сервер пуст (новые сутки, аптайм "
                        + formatDuration((int) (uptimeMs / 1000L)) + ") — тихая перезагрузка через "
                        + emptyGraceSeconds + "с.");
                } else if ((now - emptySinceMs) >= emptyGraceSeconds * 1000L) {
                    this.activeReason = "Ежедневная плановая перезагрузка";
                    executeShutdown();
                    return;
                }
            } else if (emptySinceMs != 0L) {
                emptySinceMs = 0L;
            }
        } else {
            emptySinceMs = 0L;
        }

        // Rule B: If the server hasn't restarted for >= 48h (e.g. AFK farms keeping online > 0),
        // trigger a graceful daytime countdown (12:00-22:00 MSK) WITH postpone enabled so players can delay by hand.
        if (forceAfterUptimeHours > 0
            && now >= nextForceAttemptMs
            && uptimeMs >= forceAfterUptimeHours * 3600_000L
            && isInDaytimeWindow(nowZdt.toLocalTime())) {
            long hours = uptimeMs / 3600_000L;
            startCountdown(
                defaultCountdownSeconds,
                "Плановая перезагрузка (сервер работает без рестарта уже " + hours + " ч.)",
                true
            );
        }
    }

    private boolean isInDaytimeWindow(LocalTime t) {
        if (!daytimeEnd.isBefore(daytimeStart)) {
            return !t.isBefore(daytimeStart) && !t.isAfter(daytimeEnd);
        }
        return !t.isBefore(daytimeStart) || !t.isAfter(daytimeEnd);
    }

    public synchronized void startCountdown(int seconds, String reason, boolean postponeEnabled) {
        if (shuttingDown) {
            return;
        }
        int clamped = Math.max(5, seconds);
        long now = System.currentTimeMillis();
        this.mode = Mode.COUNTDOWN;
        this.activeReason = (reason == null || reason.isBlank()) ? "Плановая перезагрузка" : reason.trim();
        this.allowPostpone = postponeEnabled && maxPostpones > 0;
        this.countdownEndMs = now + clamped * 1000L;
        this.initialCountdownSeconds = clamped;
        this.lastAnnouncedSec = Integer.MAX_VALUE;
        this.postponesUsed = 0;
        this.postponedBy.clear();
        this.emptySinceMs = 0L;

        updateBossBar(clamped);
        broadcastFullAnnouncement(clamped);
        this.lastAnnouncedSec = clamped;

        plugin.getLogger().info("AutoRestart: запущен отсчёт " + formatDuration(clamped)
            + " (перенос=" + this.allowPostpone + ", причина: " + this.activeReason + ").");
    }

    public synchronized void startWaitForEmpty(String reason) {
        if (shuttingDown) {
            return;
        }
        clearBossBar();
        this.mode = Mode.WAITING_FOR_EMPTY;
        this.activeReason = (reason == null || reason.isBlank()) ? "Плановая перезагрузка" : reason.trim();
        this.emptySinceMs = Bukkit.getOnlinePlayers().isEmpty() ? System.currentTimeMillis() : 0L;
        this.postponedBy.clear();
        this.allowPostpone = false;

        plugin.getLogger().info("AutoRestart: режим ожидания пустого сервера активирован (онлайн="
            + Bukkit.getOnlinePlayers().size() + ", причина: " + this.activeReason + ").");
    }

    public synchronized boolean postponeByMinutes(int minutes, String actorLabel, @Nullable Player requester) {
        if (mode != Mode.COUNTDOWN || shuttingDown) {
            return false;
        }
        long now = System.currentTimeMillis();
        this.countdownEndMs += minutes * 60_000L;
        int newRemSec = Math.max(1, (int) Math.ceil((countdownEndMs - now) / 1000.0));
        if (newRemSec > this.initialCountdownSeconds) {
            this.initialCountdownSeconds = newRemSec;
        }
        this.lastAnnouncedSec = newRemSec + 1;

        if (requester != null) {
            this.postponedBy.put(requester.getUniqueId(), requester.getName());
        }

        if (newRemSec > BOSSBAR_SHOW_SECONDS) {
            clearBossBar();
        } else {
            updateBossBar(newRemSec);
        }

        int totalMaxMin = maxPostpones * postponeMinutes;
        int usedMin = postponesUsed * postponeMinutes;
        String limitNote = requester != null
            ? " <dark_gray>(" + usedMin + "/" + totalMaxMin + " мин., " + postponesUsed + "/" + maxPostpones + ")</dark_gray>"
            : "";

        Component publicMsg = MM.deserialize(
            "\n<gold>✦ ━━━━━━━━━━ <bold>BrimWorld S6</bold> ━━━━━━━━━━ ✦</gold>\n"
            + " <yellow>⏳ " + escapeMini(actorLabel) + " отложил перезагрузку на <bold>+" + minutes + " мин.</bold></yellow>" + limitNote + "\n"
            + " <gray>Новое время до перезагрузки:</gray> <white><bold>" + formatDuration(newRemSec) + "</bold></white>\n"
            + "<gold>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gold>\n"
        );

        Component readyHint = MM.deserialize(
            " <gray>Как закончишь дела, нажми:</gray> "
            + "<click:run_command:'/ready'><hover:show_text:'<green>Нажми, если дела закончены — перезагрузка ускорится до "
            + readyCountdownSeconds + " сек.</green>'>"
            + "<green><bold>[ ✔ Можно перезагружать ]</bold></green></hover></click>\n"
        );

        Bukkit.getConsoleSender().sendMessage(publicMsg);
        for (Player p : Bukkit.getOnlinePlayers()) {
            boolean isHolder = postponedBy.containsKey(p.getUniqueId());
            p.getScheduler().run(plugin, t -> {
                if (!p.isOnline()) {
                    return;
                }
                p.sendMessage(publicMsg);
                if (isHolder) {
                    p.sendMessage(readyHint);
                }
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.15f);
            }, null);
        }

        plugin.getLogger().info("AutoRestart: перезагрузка отложена на +" + minutes + " мин. (" + actorLabel + ").");
        return true;
    }

    public synchronized boolean cancelRestart(String actor) {
        if (mode == Mode.IDLE || shuttingDown) {
            return false;
        }
        Mode prev = this.mode;
        this.mode = Mode.IDLE;
        this.countdownEndMs = 0L;
        this.emptySinceMs = 0L;
        this.postponedBy.clear();
        long now = System.currentTimeMillis();
        if (forceAfterUptimeHours > 0 && (now - startedAtMs) >= forceAfterUptimeHours * 3600_000L) {
            this.nextForceAttemptMs = Math.max(this.nextForceAttemptMs, now + 2 * 3600_000L);
        }
        clearBossBar();

        if (prev == Mode.COUNTDOWN) {
            Component msg = MM.deserialize(
                "\n<gold>✦ ━━━━━━━━━━ <bold>BrimWorld S6</bold> ━━━━━━━━━━ ✦</gold>\n"
                + " <green>✔ Перезагрузка сервера <bold>отменена</bold>.</green> <gray>Можно спокойно продолжать игру!</gray>\n"
                + "<gold>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gold>\n"
            );
            Bukkit.getServer().sendMessage(msg);
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.getScheduler().run(plugin, t ->
                    p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.25f), null);
            }
        }
        plugin.getLogger().info("AutoRestart: перезагрузка отменена (" + actor + ").");
        return true;
    }

    private void executeShutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;
        mode = Mode.IDLE;
        clearBossBar();

        String safeReason = escapeMini(activeReason);
        Component kickMsg = MM.deserialize(
            "<gold><bold>✦ BrimWorld S6 перезагружается ✦</bold></gold>\n\n"
            + "<gray>Причина:</gray> <white>" + safeReason + "</white>\n"
            + "<green>Сервер автоматически вернётся онлайн через ~30–60 секунд!</green>\n"
            + "<dark_gray>brimworld.online</dark_gray>"
        );

        plugin.getLogger().info("AutoRestart: выполняю штатную перезагрузку сервера (причина: " + activeReason + ").");

        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getScheduler().run(plugin, t -> {
                if (p.isOnline()) {
                    p.kick(kickMsg);
                }
            }, null);
        }

        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> Bukkit.shutdown(), 5L);
    }

    private boolean canPlayerPostponeNow(int remSec) {
        if (!allowPostpone || remSec <= 10 || postponesUsed >= maxPostpones) {
            return false;
        }
        // 1st postpone is always available immediately; subsequent +5m extensions unlock near the end (<= 90s left)
        return postponesUsed == 0 || remSec <= extendWindowSeconds;
    }

    private void broadcastFullAnnouncement(int remSec) {
        String safeReason = escapeMini(activeReason);
        boolean canExtend = canPlayerPostponeNow(remSec);
        String extendBtn = buildExtendButton(remSec, canExtend);
        String readyBtn = "<click:run_command:'/ready'><hover:show_text:'<green>Завершить отсрочку и ускорить перезагрузку</green>'>"
            + "<green><bold>[ ✔ Можно перезагружать ]</bold></green></hover></click>";

        Component consoleMsg = MM.deserialize(
            "\n<gold>✦ ━━━━━━━━━━ <bold>BrimWorld S6</bold> ━━━━━━━━━━ ✦</gold>\n"
            + " <yellow>⟳ Перезагрузка сервера через <bold>" + formatDuration(remSec) + "</bold></yellow>\n"
            + " <gray>Причина:</gray> <white>" + safeReason + "</white>\n"
            + " <gray>Сервер автоматически поднимется через ~30–60 сек.</gray>\n"
            + "<gold>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gold>\n"
        );
        Bukkit.getConsoleSender().sendMessage(consoleMsg);

        Title title = Title.title(
            MM.deserialize("<gold><bold>⟳ Перезагрузка</bold></gold>"),
            MM.deserialize("<yellow>Через " + formatDuration(remSec) + "</yellow> <dark_gray>•</dark_gray> <gray>" + safeReason + "</gray>"),
            Title.Times.times(Duration.ofMillis(250), Duration.ofMillis(2500), Duration.ofMillis(500))
        );

        for (Player p : Bukkit.getOnlinePlayers()) {
            boolean isHolder = postponedBy.containsKey(p.getUniqueId());
            StringBuilder actions = new StringBuilder();
            if (!extendBtn.isEmpty()) {
                actions.append("\n ").append(extendBtn);
            }
            if (isHolder && remSec > readyCountdownSeconds) {
                actions.append(actions.isEmpty() ? "\n " : "  ").append(readyBtn);
            }
            Component msg = MM.deserialize(
                "\n<gold>✦ ━━━━━━━━━━ <bold>BrimWorld S6</bold> ━━━━━━━━━━ ✦</gold>\n"
                + " <yellow>⟳ Перезагрузка сервера через <bold>" + formatDuration(remSec) + "</bold></yellow>\n"
                + " <gray>Причина:</gray> <white>" + safeReason + "</white>\n"
                + " <gray>Сервер автоматически поднимется через ~30–60 сек.</gray>"
                + actions + "\n"
                + "<gold>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gold>\n"
            );
            p.getScheduler().run(plugin, t -> {
                if (!p.isOnline()) {
                    return;
                }
                p.sendMessage(msg);
                p.showTitle(title);
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.9f, 1.0f);
            }, null);
        }
    }

    private void broadcastCountdownStep(int remSec) {
        // Show full box at major intervals AND at 90s when +5m extension unlocks after a postpone
        if (remSec >= 30) {
            if (remSec == extendWindowSeconds && postponesUsed == 0) {
                return; // 90s is only needed as the "extension unlocked" prompt after an earlier postpone
            }
            broadcastFullAnnouncement(remSec);
            return;
        }

        String color = remSec <= 5 ? "red" : "yellow";
        String extendSuffix = canPlayerPostponeNow(remSec)
            ? " <dark_gray>•</dark_gray> <click:run_command:'/delay'><hover:show_text:'<yellow>Отложить перезагрузку ещё на +"
                + postponeMinutes + " мин.</yellow>'><aqua><bold>[⏳ +" + postponeMinutes + " мин.]</bold></aqua></hover></click>"
            : "";

        Bukkit.getServer().sendMessage(MM.deserialize(
            "<gold>[BrimWorld]</gold> <" + color + ">⟳ Перезагрузка через <bold>" + formatDuration(remSec) + "</bold>!</" + color + ">" + extendSuffix
        ));

        if (remSec == 15 || remSec == 10 || remSec <= 5) {
            Title title = Title.title(
                MM.deserialize("<" + color + "><bold>" + remSec + "</bold></" + color + ">"),
                MM.deserialize("<gray>Перезагрузка сервера...</gray>"),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(850), Duration.ofMillis(200))
            );
            float pitch = remSec <= 5 ? (1.0f + (5 - remSec) * 0.14f) : 0.95f;
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.getScheduler().run(plugin, t -> {
                    if (!p.isOnline()) {
                        return;
                    }
                    p.showTitle(title);
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.85f, pitch);
                }, null);
            }
        }
    }

    private String buildExtendButton(int remSec, boolean canExtend) {
        if (!canExtend) {
            return "";
        }
        String label = postponesUsed == 0
            ? "[ ⏳ Отложить на " + postponeMinutes + " мин. ]"
            : "[ ⏳ Продлить ещё на " + postponeMinutes + " мин. ]";
        int remExtensions = maxPostpones - postponesUsed;
        return "<click:run_command:'/delay'><hover:show_text:'<yellow>Нажми, чтобы сразу отложить перезагрузку на +"
            + postponeMinutes + " мин.\nОсталось продлений: " + remExtensions + " из " + maxPostpones + "</yellow>'>"
            + "<aqua><bold>" + label + "</bold></aqua></hover></click>"
            + " <dark_gray>(" + postponesUsed + "/" + maxPostpones + ")</dark_gray>";
    }

    private void updateBossBar(int remSec) {
        if (remSec > BOSSBAR_SHOW_SECONDS) {
            clearBossBar();
            return;
        }
        int denom = Math.max(1, Math.min(initialCountdownSeconds, BOSSBAR_SHOW_SECONDS));
        float progress = Math.clamp((float) remSec / (float) denom, 0.0f, 1.0f);
        BossBar.Color color = remSec <= 15 ? BossBar.Color.RED : BossBar.Color.YELLOW;
        String safeReason = escapeMini(activeReason);
        String prefix = remSec <= 15 ? "<red><bold>⚠ Перезагрузка через " : "<gold>⟳ Перезагрузка через ";
        String suffix = remSec <= 15 ? "!</bold></red>" : "</gold> <dark_gray>•</dark_gray> <gray>" + safeReason + "</gray>";
        Component name = MM.deserialize(prefix + formatShortClock(remSec) + suffix);

        BossBar bar = this.bossBar;
        if (bar == null) {
            bar = BossBar.bossBar(name, progress, color, BossBar.Overlay.PROGRESS);
            this.bossBar = bar;
            final BossBar created = bar;
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.getScheduler().run(plugin, t -> {
                    if (p.isOnline()) {
                        p.showBossBar(created);
                    }
                }, null);
            }
        } else {
            bar.name(name);
            bar.progress(progress);
            bar.color(color);
        }
    }

    private void clearBossBar() {
        BossBar bar = this.bossBar;
        this.bossBar = null;
        if (bar == null) {
            return;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getScheduler().run(plugin, t -> {
                if (p.isOnline()) {
                    p.hideBossBar(bar);
                }
            }, null);
        }
    }

    private synchronized void handlePlayerDelay(Player player) {
        if (mode != Mode.COUNTDOWN) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <gray>Сейчас перезагрузка не запланирована.</gray>"));
            return;
        }
        if (!allowPostpone) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <red>Эту срочную перезагрузку нельзя отложить.</red>"));
            return;
        }
        int remSec = (int) Math.ceil((countdownEndMs - System.currentTimeMillis()) / 1000.0);
        if (remSec <= 10) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <red>Слишком поздно — перезагрузка уже начинается!</red>"));
            return;
        }
        if (postponesUsed >= maxPostpones) {
            int maxMin = maxPostpones * postponeMinutes;
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <red>Лимит продлений исчерпан (максимум +" + maxMin + " мин.).</red>"));
            return;
        }
        if (postponesUsed > 0 && remSec > extendWindowSeconds) {
            player.sendMessage(MM.deserialize(
                "<gold>[BrimWorld]</gold> <yellow>Продлить ещё на +" + postponeMinutes
                + " мин. можно будет под конец таймера (когда останется ≤ " + formatDuration(extendWindowSeconds)
                + ", сейчас ещё " + formatDuration(remSec) + ").</yellow>"
            ));
            return;
        }

        postponesUsed++;
        postponeByMinutes(postponeMinutes, player.getName(), player);
    }

    private synchronized void handlePlayerReady(Player player) {
        if (mode != Mode.COUNTDOWN) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <gray>Сейчас перезагрузка не запланирована.</gray>"));
            return;
        }
        if (postponedBy.isEmpty()) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <gray>Перезагрузку сейчас никто не откладывал.</gray>"));
            return;
        }
        UUID uuid = player.getUniqueId();
        if (!postponedBy.containsKey(uuid) && !player.hasPermission("brimvanillaplus.admin")) {
            String holders = String.join(", ", postponedBy.values());
            player.sendMessage(MM.deserialize(
                "<gold>[BrimWorld]</gold> <yellow>Сейчас ждут завершения дел от: <white>" + escapeMini(holders) + "</white>.</yellow>"
            ));
            return;
        }

        postponedBy.remove(uuid);
        // Remove any offline entries cleanly
        postponedBy.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);

        if (!postponedBy.isEmpty()) {
            String remaining = String.join(", ", postponedBy.values());
            Bukkit.getServer().sendMessage(MM.deserialize(
                "<gold>[BrimWorld]</gold> <green>✔ " + escapeMini(player.getName())
                + " закончил дела!</green> <gray>Ждём ещё: " + escapeMini(remaining) + ".</gray>"
            ));
            return;
        }

        long now = System.currentTimeMillis();
        int curRemSec = (int) Math.ceil((countdownEndMs - now) / 1000.0);
        int targetSec = Bukkit.getOnlinePlayers().size() <= 1
            ? Math.min(15, readyCountdownSeconds)
            : readyCountdownSeconds;

        if (curRemSec <= targetSec) {
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <green>✔ Принято — до перезагрузки и так осталось " + formatDuration(curRemSec) + "!</green>"));
            return;
        }

        this.countdownEndMs = now + targetSec * 1000L;
        this.initialCountdownSeconds = targetSec;
        this.lastAnnouncedSec = targetSec;
        updateBossBar(targetSec);

        String extendBtn = buildExtendButton(targetSec, canPlayerPostponeNow(targetSec));
        String extendLine = extendBtn.isEmpty() ? "" : ("\n " + extendBtn);
        Component msg = MM.deserialize(
            "\n<gold>✦ ━━━━━━━━━━ <bold>BrimWorld S6</bold> ━━━━━━━━━━ ✦</gold>\n"
            + " <green>✔ " + escapeMini(player.getName()) + " завершил дела — <bold>можно перезагружать!</bold></green>\n"
            + " <yellow>⟳ Перезагрузка ускорена до <bold>" + formatDuration(targetSec) + "</bold></yellow>"
            + extendLine + "\n"
            + "<gold>✦ ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━ ✦</gold>\n"
        );
        Bukkit.getServer().sendMessage(msg);
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getScheduler().run(plugin, t ->
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.9f, 1.2f), null);
        }
        plugin.getLogger().info("AutoRestart: " + player.getName() + " подтвердил готовность — отсчёт сокращён до " + targetSec + "с.");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        String cmdName = command.getName().toLowerCase(Locale.ROOT);
        if (cmdName.equals("delay")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Команда /delay доступна только игрокам. Для админа используйте /brimrestart delay.");
                return true;
            }
            if (!player.hasPermission("brimvanillaplus.restart.vote")) {
                player.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
                return true;
            }
            handlePlayerDelay(player);
            return true;
        }
        if (cmdName.equals("ready")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Команда /ready доступна только игрокам. Для админа используйте /brimrestart now.");
                return true;
            }
            if (!player.hasPermission("brimvanillaplus.restart.vote")) {
                player.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
                return true;
            }
            handlePlayerReady(player);
            return true;
        }

        // /brimrestart
        if (!sender.hasPermission("brimvanillaplus.admin")) {
            sender.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("status") || args[0].equalsIgnoreCase("info")) {
            sendStatus(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("help")) {
            sendHelp(sender);
            return true;
        }
        if (sub.equals("cancel") || sub.equals("stop") || sub.equals("abort")) {
            if (!cancelRestart(sender.getName())) {
                sender.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <gray>Активной перезагрузки нет.</gray>"));
            }
            return true;
        }
        if (sub.equals("delay") || sub.equals("postpone")) {
            int mins = postponeMinutes;
            if (args.length >= 2) {
                Integer parsed = parseMinutesOrInt(args[1]);
                if (parsed == null || parsed <= 0) {
                    sender.sendMessage(MM.deserialize("<red>Укажите количество минут, например: /brimrestart delay 5</red>"));
                    return true;
                }
                mins = parsed;
            }
            if (!postponeByMinutes(mins, "Админ " + sender.getName(), null)) {
                sender.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <gray>Нет активного таймера перезагрузки.</gray>"));
            }
            return true;
        }
        if (sub.equals("now")) {
            String reason = joinArgs(args, 1);
            startCountdown(5, reason.isEmpty() ? "Срочная перезагрузка" : reason, false);
            return true;
        }
        if (sub.equals("empty") || sub.equals("whenempty") || sub.equals("idle")) {
            String reason = joinArgs(args, 1);
            startWaitForEmpty(reason.isEmpty() ? "Обновление сервера (после выхода всех игроков)" : reason);
            sender.sendMessage(MM.deserialize(
                "<gold>[BrimWorld]</gold> <green>Перезагрузка поставлена в очередь: сервер перезагрузится через "
                + emptyGraceSeconds + "с после того, как выйдут все игроки.</green>"
            ));
            return true;
        }
        if (sub.equals("force")) {
            int sec = defaultCountdownSeconds;
            int reasonStart = 1;
            if (args.length >= 2) {
                Integer parsed = parseDurationSeconds(args[1]);
                if (parsed != null && parsed > 0) {
                    sec = parsed;
                    reasonStart = 2;
                }
            }
            String reason = joinArgs(args, reasonStart);
            startCountdown(sec, reason.isEmpty() ? "Срочное обновление сервера" : reason, false);
            return true;
        }

        // Default: /brimrestart <duration> [reason...]
        Integer parsedSec = parseDurationSeconds(args[0]);
        if (parsedSec != null && parsedSec > 0) {
            String reason = joinArgs(args, 1);
            startCountdown(parsedSec, reason.isEmpty() ? "Обновление плагинов" : reason, true);
            return true;
        }

        String reason = joinArgs(args, 0);
        startCountdown(defaultCountdownSeconds, reason, true);
        return true;
    }

    private void sendStatus(CommandSender sender) {
        long now = System.currentTimeMillis();
        long uptimeSec = (now - startedAtMs) / 1000L;
        ZonedDateTime nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zoneId);
        boolean dailyReady = nowZdt.toLocalDate().isAfter(startedDate)
            && (now - startedAtMs) >= minDailyUptimeHours * 3600_000L;

        String stateText = switch (mode) {
            case IDLE -> dailyReady
                ? "<yellow>Готов к тихой перезагрузке</yellow> <gray>(перезагрузится, как только онлайн станет 0 на " + emptyGraceSeconds + "с)</gray>"
                : "<green>Штатная работа</green>";
            case WAITING_FOR_EMPTY -> "<yellow>Ожидает пустого сервера</yellow> <gray>(причина: " + escapeMini(activeReason)
                + ", онлайн: " + Bukkit.getOnlinePlayers().size() + ")</gray>";
            case COUNTDOWN -> {
                int rem = Math.max(0, (int) Math.ceil((countdownEndMs - now) / 1000.0));
                String holders = postponedBy.isEmpty() ? "нет" : String.join(", ", postponedBy.values());
                yield "<red>Идёт отсчёт: <bold>" + formatDuration(rem) + "</bold></red> <gray>(причина: "
                    + escapeMini(activeReason) + ", продлений: " + postponesUsed + "/" + maxPostpones
                    + ", ждут: " + escapeMini(holders) + ")</gray>";
            }
        };

        ZonedDateTime forceTarget = computeNextForceDaytime(now);
        String dailyInfo = !enabled
            ? "<gray>выключена</gray>"
            : (dailyReady
                ? "<yellow>активна (ждёт 0 игроков)</yellow>"
                : "<white>откроется после " + TIME_FMT.format(computeDailyReadyTime()) + "</white>");

        sender.sendMessage(MM.deserialize(
            "\n<gold><bold>✦ BrimWorld — Автоперезагрузка ✦</bold></gold>\n"
            + "<gray>Статус:</gray> " + stateText + "\n"
            + "<gray>Аптайм:</gray> <white>" + formatDuration((int) uptimeSec) + "</white>\n"
            + "<gray>Ежедневная (при 0 игроков):</gray> " + dailyInfo + "\n"
            + "<gray>Дневная страховка (" + forceAfterUptimeHours + "ч, " + daytimeStart + "–" + daytimeEnd + " МСК):</gray> <white>"
            + (forceAfterUptimeHours > 0 ? TIME_FMT.format(forceTarget) : "выключена") + "</white>\n"
            + "<dark_gray>Команды: /brimrestart <время> [причина] | force | empty | delay | cancel | now</dark_gray>\n"
        ));
    }

    private ZonedDateTime computeDailyReadyTime() {
        ZonedDateTime nextMidnight = startedDate.plusDays(1).atStartOfDay(zoneId);
        ZonedDateTime minUptimeAt = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(startedAtMs + minDailyUptimeHours * 3600_000L), zoneId
        );
        return nextMidnight.isAfter(minUptimeAt) ? nextMidnight : minUptimeAt;
    }

    private ZonedDateTime computeNextForceDaytime(long now) {
        long targetMs = Math.max(startedAtMs + forceAfterUptimeHours * 3600_000L, Math.max(nextForceAttemptMs, now));
        ZonedDateTime zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(targetMs), zoneId);
        if (isInDaytimeWindow(zdt.toLocalTime())) {
            return zdt;
        }
        ZonedDateTime sameDayStart = zdt.toLocalDate().atTime(daytimeStart).atZone(zoneId);
        return zdt.toLocalTime().isBefore(daytimeStart) ? sameDayStart : sameDayStart.plusDays(1);
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(MM.deserialize(
            "\n<gold><bold>✦ Команды /brimrestart ✦</bold></gold>\n"
            + "<yellow>/brimrestart <время> [причина]</yellow> <gray>— плавная перезагрузка с кнопкой +5 мин. (до +15 мин.)</gray>\n"
            + "<yellow>/brimrestart force <время> [причина]</yellow> <gray>— срочная перезагрузка без переноса</gray>\n"
            + "<yellow>/brimrestart empty [причина]</yellow> <gray>— перезагрузить, как только все выйдут (+30с)</gray>\n"
            + "<yellow>/brimrestart delay [мин]</yellow> <gray>— отложить активный таймер</gray>\n"
            + "<yellow>/brimrestart cancel</yellow> <gray>— отменить перезагрузку</gray>\n"
            + "<yellow>/brimrestart now [причина]</yellow> <gray>— 5-секундный отсчёт без переноса</gray>\n"
            + "<yellow>/delay</yellow> <gray>— отложить перезагрузку на +5 мин. (достаточно 1 игрока)</gray>\n"
            + "<yellow>/ready</yellow> <gray>— «Можно перезагружать» (ускорить после завершения дел)</gray>\n"
        ));
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        if (cmd.equals("delay") || cmd.equals("ready")) {
            return Collections.emptyList();
        }
        if (!sender.hasPermission("brimvanillaplus.admin")) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            List<String> opts = List.of("status", "1m", "3m", "5m", "10m", "force", "empty", "delay", "cancel", "now", "help");
            String pref = args[0].toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (String s : opts) {
                if (s.startsWith(pref)) {
                    out.add(s);
                }
            }
            return out;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("force")) {
            return List.of("30s", "1m", "3m", "5m");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("delay")) {
            return List.of("5", "10", "15");
        }
        return Collections.emptyList();
    }

    private static Integer parseDurationSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        Matcher m = DURATION_PART.matcher(s);
        int total = 0;
        int matchedLen = 0;
        while (m.find()) {
            if (m.start() != matchedLen) {
                return null;
            }
            matchedLen = m.end();
            int val;
            try {
                val = Integer.parseInt(m.group(1));
            } catch (NumberFormatException e) {
                return null;
            }
            String unit = m.group(2).toLowerCase(Locale.ROOT);
            if (unit.equals("h") || unit.equals("ч")) {
                total += val * 3600;
            } else if (unit.equals("m") || unit.equals("м")) {
                total += val * 60;
            } else {
                total += val;
            }
        }
        return (matchedLen == s.length() && total > 0) ? total : null;
    }

    private static Integer parseMinutesOrInt(String raw) {
        try {
            return Integer.parseInt(raw.replaceAll("[mMмМ]$", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String joinArgs(String[] args, int from) {
        if (from >= args.length) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            if (i > from) {
                sb.append(' ');
            }
            sb.append(args[i]);
        }
        return sb.toString().trim();
    }

    private static String formatDuration(int totalSec) {
        if (totalSec >= 3600) {
            int h = totalSec / 3600;
            int m = (totalSec % 3600) / 60;
            return m > 0 ? (h + " ч. " + m + " мин.") : (h + " ч.");
        }
        if (totalSec >= 60) {
            int m = totalSec / 60;
            int s = totalSec % 60;
            return s > 0 ? (m + " мин. " + s + " сек.") : (m + " мин.");
        }
        return totalSec + " сек.";
    }

    private static String formatShortClock(int totalSec) {
        if (totalSec >= 60) {
            int m = totalSec / 60;
            int s = totalSec % 60;
            return String.format("%d:%02d", m, s);
        }
        return totalSec + "с";
    }

    private static String escapeMini(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("<", "\\<");
    }

    private enum Mode {
        IDLE,
        WAITING_FOR_EMPTY,
        COUNTDOWN
    }
}

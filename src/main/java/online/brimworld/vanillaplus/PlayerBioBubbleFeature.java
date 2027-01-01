package online.brimworld.vanillaplus;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffectType;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shift + Right-Click on a player displays their "About me" bio from brimworld.online
 * in a native FlectonePulse chat bubble above their head (visible only to the clicking player).
 */
public final class PlayerBioBubbleFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final long CLICK_COOLDOWN_MS = 2500L;
    private static final int MAX_BUBBLE_CHARS = 82;

    private final BrimVanillaPlusPlugin plugin;
    private final String portalUrl;
    private final String token;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final Map<String, Long> cooldowns = new ConcurrentHashMap<>();

    // Cached reflection handles into FlectonePulse (resolved lazily once FlectonePulse is ready)
    private volatile boolean flectoneResolved = false;
    private volatile Method fpGetInstance;
    private volatile Method fpIsReady;
    private volatile Method fpGetService;
    private volatile Class<?> fpFPlayerServiceCls;
    private volatile Class<?> fpBubbleModuleCls;
    private volatile Method fpGetFPlayer;
    private volatile Method fpBubbleAdd;

    public PlayerBioBubbleFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
        this.portalUrl = plugin.getConfig().getString("skin-bridge.portal-url", "http://127.0.0.1:18090").replaceAll("/+$", "");
        this.token = plugin.getConfig().getString("skin-bridge.token", "");
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "BrimBio-Bubble");
            t.setDaemon(true);
            return t;
        });
    }

    public void stop() {
        executor.shutdownNow();
        cooldowns.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player viewer = event.getPlayer();
        if (!viewer.isSneaking() || viewer.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        if (!viewer.hasPermission("brimvanillaplus.biobubble")) {
            return;
        }
        if (!(event.getRightClicked() instanceof Player target)) {
            return;
        }
        if (!target.isOnline() || target.hasMetadata("NPC") || target.getUniqueId().equals(viewer.getUniqueId())) {
            return;
        }
        if (!viewer.canSee(target)
            || target.getGameMode() == GameMode.SPECTATOR
            || target.hasPotionEffect(PotionEffectType.INVISIBILITY)) {
            return;
        }
        if (token == null || token.isBlank()) {
            return;
        }

        UUID viewerUuid = viewer.getUniqueId();
        UUID targetUuid = target.getUniqueId();
        String cdKey = viewerUuid + ":" + targetUuid;
        long now = System.currentTimeMillis();
        Long last = cooldowns.get(cdKey);
        if (last != null && (now - last) < CLICK_COOLDOWN_MS) {
            return;
        }
        cooldowns.put(cdKey, now);
        if (cooldowns.size() > 512) {
            cooldowns.entrySet().removeIf(e -> (now - e.getValue()) > 30_000L);
        }

        String targetName = target.getName();
        executor.submit(() -> fetchAndShowBio(viewerUuid, targetUuid, targetName));
    }

    private void fetchAndShowBio(UUID viewerUuid, UUID targetUuid, String targetName) {
        String bio = fetchBioFromPortal(targetName);
        if (bio == null) {
            return;
        }
        String clean = bio.replaceAll("\\s+", " ").trim();

        Player viewer = Bukkit.getPlayer(viewerUuid);
        Player target = Bukkit.getPlayer(targetUuid);
        if (viewer == null || !viewer.isOnline() || target == null || !target.isOnline()) {
            return;
        }

        if (clean.isEmpty()) {
            String safeName = MM.escapeTags(targetName);
            viewer.getScheduler().run(plugin, t -> {
                if (viewer.isOnline()) {
                    viewer.sendActionBar(MM.deserialize(
                        "<gray>Игрок</gray> <yellow>" + safeName + "</yellow> <gray>пока не заполнил «О себе» на brimworld.online</gray>"
                    ));
                }
            }, null);
            return;
        }

        boolean truncated = clean.length() > MAX_BUBBLE_CHARS;
        String bubbleText = truncated ? trimForBubble(clean, MAX_BUBBLE_CHARS) : clean;

        boolean shownInBubble = showFlectoneBubble(targetUuid, viewerUuid, bubbleText);

        // If bio didn't fit cleanly in 3 bubble lines (or FlectonePulse wasn't available), also show full text in viewer's chat
        if (!shownInBubble || truncated) {
            String safeName = MM.escapeTags(targetName);
            String safeBio = MM.escapeTags(clean);
            viewer.getScheduler().run(plugin, t -> {
                if (viewer.isOnline()) {
                    viewer.sendMessage(MM.deserialize(
                        "<gold>✦ [О себе · " + safeName + "]</gold> <white>" + safeBio + "</white>"
                    ));
                }
            }, null);
        }
    }

    private String fetchBioFromPortal(String targetName) {
        try {
            String encoded = URLEncoder.encode(targetName, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(portalUrl + "/api/internal/player-bio?username=" + encoded))
                .timeout(Duration.ofSeconds(3))
                .header("X-Bridge-Token", token)
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return null;
            }
            JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (!obj.has("ok") || !obj.get("ok").getAsBoolean()) {
                return null;
            }
            return obj.has("about") && !obj.get("about").isJsonNull() ? obj.get("about").getAsString() : "";
        } catch (Exception e) {
            plugin.getLogger().fine("BioBubble: не удалось получить профиль " + targetName + " (" + e.getMessage() + ")");
            return null;
        }
    }

    private boolean ensureFlectoneResolved() {
        if (flectoneResolved) {
            return fpBubbleAdd != null;
        }
        synchronized (this) {
            if (flectoneResolved) {
                return fpBubbleAdd != null;
            }
            try {
                Plugin fpPlugin = Bukkit.getPluginManager().getPlugin("FlectonePulse");
                if (fpPlugin == null || !fpPlugin.isEnabled()) {
                    return false;
                }
                ClassLoader cl = fpPlugin.getClass().getClassLoader();
                Class<?> apiCls = Class.forName("net.flectone.pulse.FlectonePulseAPI", true, cl);
                Class<?> pulseCls = Class.forName("net.flectone.pulse.FlectonePulse", true, cl);
                Class<?> fPlayerServiceCls = Class.forName("net.flectone.pulse.service.FPlayerService", true, cl);
                Class<?> bubbleModuleCls = Class.forName("net.flectone.pulse.module.message.bubble.BubbleModule", true, cl);
                Class<?> fPlayerCls = Class.forName("net.flectone.pulse.model.entity.FPlayer", true, cl);

                this.fpGetInstance = apiCls.getMethod("getInstance");
                this.fpIsReady = pulseCls.getMethod("isReady");
                this.fpGetService = pulseCls.getMethod("get", Class.class);
                this.fpFPlayerServiceCls = fPlayerServiceCls;
                this.fpBubbleModuleCls = bubbleModuleCls;
                this.fpGetFPlayer = fPlayerServiceCls.getMethod("getFPlayer", UUID.class);
                this.fpBubbleAdd = bubbleModuleCls.getMethod("add", fPlayerCls, String.class, Set.class);
                this.flectoneResolved = true;
                plugin.getLogger().info("BioBubble: интеграция с FlectonePulse BubbleModule активна.");
                return true;
            } catch (Throwable t) {
                plugin.getLogger().warning("BioBubble: не удалось подключиться к FlectonePulse BubbleModule (" + t.getMessage() + ").");
                this.flectoneResolved = true;
                return false;
            }
        }
    }

    private boolean showFlectoneBubble(UUID targetUuid, UUID viewerUuid, String text) {
        if (!ensureFlectoneResolved()) {
            return false;
        }
        try {
            Object pulse = fpGetInstance.invoke(null);
            if (pulse == null || !(Boolean) fpIsReady.invoke(pulse)) {
                return false;
            }
            Object playerService = fpGetService.invoke(pulse, fpFPlayerServiceCls);
            Object bubbleModule = fpGetService.invoke(pulse, fpBubbleModuleCls);
            if (playerService == null || bubbleModule == null) {
                return false;
            }
            Object targetFPlayer = fpGetFPlayer.invoke(playerService, targetUuid);
            Object viewerFPlayer = fpGetFPlayer.invoke(playerService, viewerUuid);
            if (targetFPlayer == null || viewerFPlayer == null) {
                return false;
            }
            fpBubbleAdd.invoke(bubbleModule, targetFPlayer, text, Set.of(viewerFPlayer));
            return true;
        } catch (Throwable t) {
            plugin.getLogger().warning("BioBubble: ошибка показа бабла через FlectonePulse: " + t.getMessage());
            return false;
        }
    }

    private static String trimForBubble(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = text.lastIndexOf(' ', maxChars - 1);
        if (cut < maxChars / 2) {
            cut = maxChars - 1;
        }
        return text.substring(0, cut).trim() + "…";
    }
}

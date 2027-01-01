package online.brimworld.vanillaplus;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Sound;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.potion.PotionEffectType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Folia/CanvasMC-safe proximity encounter detector for the BrimWorld Collectible Player Album.
 * Runs a lightweight per-player EntityScheduler check every 3 seconds in the player's own region.
 */
public final class PlayerEncounterFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Gson GSON = new Gson();
    private static final double HORIZONTAL_RADIUS = 12.0;
    private static final double VERTICAL_RADIUS = 8.0;
    private static final long CHECK_PERIOD_TICKS = 60L; // 3 seconds

    private final BrimVanillaPlusPlugin plugin;
    private final String portalUrl;
    private final String token;
    private final String publicUrl;
    private final String seasonId;

    private final Set<String> knownPairs = ConcurrentHashMap.newKeySet();
    private final Set<String> reportedSeasonPlayers = ConcurrentHashMap.newKeySet();
    private final HttpClient httpClient;
    private final ExecutorService executor;

    public PlayerEncounterFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
        this.portalUrl = plugin.getConfig().getString("skin-bridge.portal-url", "http://127.0.0.1:18090").replaceAll("/+$", "");
        this.token = plugin.getConfig().getString("skin-bridge.token", "");
        this.publicUrl = plugin.getConfig().getString("skin-bridge.public-url", "https://brimworld.online").replaceAll("/+$", "");
        this.seasonId = plugin.getConfig().getString("skin-bridge.season-id", "S6");
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "BrimAlbum-Encounters");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        if (token == null || token.isBlank()) {
            plugin.getLogger().warning("PlayerEncounterFeature: skin-bridge.token пустой, встречи не будут синхронизироваться.");
            return;
        }
        // Preload already-known pairs from portal so we do zero HTTP traffic for repeated encounters
        executor.submit(this::loadKnownPairs);

        // Attach scheduler and report season join for players already online (e.g. after reload)
        for (Player p : Bukkit.getOnlinePlayers()) {
            attachTracker(p);
            reportSeasonJoinAsync(p.getName());
        }
    }

    public void stop() {
        executor.shutdownNow();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        attachTracker(player);
        reportSeasonJoinAsync(player.getName());
    }

    private void reportSeasonJoinAsync(String playerName) {
        if (token == null || token.isBlank() || playerName == null || playerName.isBlank()) {
            return;
        }
        String key = playerName.toLowerCase(Locale.ROOT);
        if (!reportedSeasonPlayers.add(key)) {
            return;
        }
        executor.submit(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("username", playerName);
                body.addProperty("season", seasonId);

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(portalUrl + "/api/internal/season-join"))
                    .timeout(Duration.ofSeconds(4))
                    .header("X-Bridge-Token", token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                    .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    reportedSeasonPlayers.remove(key);
                }
            } catch (Exception e) {
                // Retry on next join if portal was temporarily restarting
                reportedSeasonPlayers.remove(key);
            }
        });
    }

    private void attachTracker(Player player) {
        player.getScheduler().runAtFixedRate(plugin, task -> {
            if (!player.isOnline()) {
                task.cancel();
                return;
            }
            if (!isVisibleForEncounter(player)) {
                return;
            }
            String nameA = player.getName();
            String worldName = player.getWorld().getName();
            for (Entity entity : player.getNearbyEntities(HORIZONTAL_RADIUS, VERTICAL_RADIUS, HORIZONTAL_RADIUS)) {
                if (!(entity instanceof Player other)) {
                    continue;
                }
                if (other.getUniqueId().equals(player.getUniqueId())) {
                    continue;
                }
                if (!other.isOnline() || other.hasMetadata("NPC") || !isVisibleForEncounter(other)) {
                    continue;
                }
                String nameB = other.getName();
                String key = canonicalPair(nameA, nameB);
                if (knownPairs.add(key)) {
                    reportNewEncounterAsync(key, nameA, nameB, worldName);
                }
            }
        }, null, CHECK_PERIOD_TICKS, CHECK_PERIOD_TICKS);
    }

    private static boolean isVisibleForEncounter(Player p) {
        return p.getGameMode() != GameMode.SPECTATOR
            && !p.hasPotionEffect(PotionEffectType.INVISIBILITY);
    }

    private static String canonicalPair(String a, String b) {
        String la = a.toLowerCase(Locale.ROOT);
        String lb = b.toLowerCase(Locale.ROOT);
        return la.compareTo(lb) <= 0 ? (la + "|" + lb) : (lb + "|" + la);
    }

    private void loadKnownPairs() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(portalUrl + "/api/internal/encounters"))
                .timeout(Duration.ofSeconds(4))
                .header("X-Bridge-Token", token)
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                if (obj.has("pairs") && obj.get("pairs").isJsonArray()) {
                    JsonArray arr = obj.getAsJsonArray("pairs");
                    for (var el : arr) {
                        if (el != null && !el.isJsonNull()) {
                            knownPairs.add(el.getAsString());
                        }
                    }
                    plugin.getLogger().info("Альбом встреч: загружено " + arr.size() + " известных пар с портала.");
                }
            }
        } catch (Exception e) {
            plugin.getLogger().fine("Альбом встреч: не удалось предзагрузить пары (" + e.getMessage() + "), будут проверяться лениво.");
        }
    }

    private void reportNewEncounterAsync(String key, String nameA, String nameB, String worldName) {
        executor.submit(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("playerA", nameA);
                body.addProperty("playerB", nameB);
                body.addProperty("world", worldName);
                body.addProperty("season", seasonId);

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(portalUrl + "/api/internal/encounter"))
                    .timeout(Duration.ofSeconds(4))
                    .header("X-Bridge-Token", token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                    .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    knownPairs.remove(key);
                    return;
                }
                JsonObject res = JsonParser.parseString(resp.body()).getAsJsonObject();
                boolean isNew = res.has("isNew") && res.get("isNew").getAsBoolean();
                if (isNew) {
                    String canonA = res.has("playerA") ? res.get("playerA").getAsString() : nameA;
                    String canonB = res.has("playerB") ? res.get("playerB").getAsString() : nameB;
                    notifyPlayerMet(canonA, canonB);
                    notifyPlayerMet(canonB, canonA);
                }
            } catch (Exception e) {
                // Retry next tick when portal comes back up
                knownPairs.remove(key);
            }
        });
    }

    private void notifyPlayerMet(String recipientName, String metPlayerName) {
        Player p = Bukkit.getPlayerExact(recipientName);
        if (p == null || !p.isOnline()) {
            return;
        }
        String albumUrl = publicUrl + "/#album";
        Component actionBar = MM.deserialize(
            "<gold>✦ Новое знакомство!</gold> <yellow><bold>" + metPlayerName + "</bold></yellow> <gray>— карточка открыта в альбоме</gray>"
        );
        Component chatLine = MM.deserialize(
            "<gold>✦ [Альбом]</gold> <gray>Вы встретили игрока </gray><yellow><bold>" + metPlayerName + "</bold></yellow><gray>! </gray>"
            + "<click:open_url:'" + albumUrl + "'><hover:show_text:'<yellow>Открыть альбом игроков на сайте</yellow>'>"
            + "<green><underlined>Открыть карточку ↗</underlined></green></hover></click>"
        );
        p.getScheduler().run(plugin, task -> {
            if (!p.isOnline()) {
                return;
            }
            p.sendActionBar(actionBar);
            p.sendMessage(chatLine);
            p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.65f, 1.25f);
        }, null);
    }
}

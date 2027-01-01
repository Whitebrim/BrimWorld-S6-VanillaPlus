package online.brimworld.vanillaplus;

import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.SkinsRestorerProvider;
import net.skinsrestorer.api.event.SkinApplyEvent;
import net.skinsrestorer.api.property.SkinProperty;
import net.skinsrestorer.api.storage.PlayerStorage;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Integrates SkinsRestorer (custom skins from brimworld.online and /skin, both licensed & cracked)
 * into BlueMap's SkinProvider API so player head markers on map.brimworld.online show live custom skins.
 */
public final class BlueMapSkinSyncFeature {
    private static final String CLEARED_SENTINEL = "__CLEARED__";
    private static final Pattern ALLOWED_TEXTURE_URL = Pattern.compile(
        "^https?://textures\\.minecraft\\.net/texture/[0-9a-fA-F]{32,128}$"
    );

    private final BrimVanillaPlusPlugin plugin;
    private final HttpClient httpClient;
    private final Map<UUID, String> liveTextureUrls = new ConcurrentHashMap<>();
    private final AtomicBoolean bmListenerRegistered = new AtomicBoolean(false);
    private final AtomicBoolean srSubscribed = new AtomicBoolean(false);

    // BlueMap reflection handles (updated whenever BlueMap enables/reloads)
    private volatile Class<?> bmApiClass;
    private volatile Consumer<Object> bmEnableConsumer;
    private volatile Object bmSkinUpdater;
    private volatile Field bmSkinUpdatesField;
    private volatile Method bmUpdateSkinMethod;

    public BlueMapSkinSyncFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    public void start() {
        subscribeSkinsRestorer();
        // BrimVanillaPlus has loadbefore: [BlueMap], so BlueMap may load right after us.
        // Try immediately and retry up to 30 seconds on GlobalRegionScheduler until BlueMap is loaded.
        scheduleBlueMapAttach(0);
    }

    public void stop() {
        liveTextureUrls.clear();
        try {
            if (bmApiClass != null && bmEnableConsumer != null) {
                Method unreg = bmApiClass.getMethod("unregisterListener", Consumer.class);
                unreg.invoke(null, bmEnableConsumer);
            }
        } catch (Throwable ignored) {
        }
        bmSkinUpdater = null;
        bmSkinUpdatesField = null;
        bmUpdateSkinMethod = null;
    }

    private void subscribeSkinsRestorer() {
        if (!srSubscribed.compareAndSet(false, true)) {
            return;
        }
        try {
            SkinsRestorer sr = SkinsRestorerProvider.get();
            sr.getEventBus().subscribe(plugin, SkinApplyEvent.class, event -> {
                if (event.isCancelled()) {
                    return;
                }
                try {
                    Player p = event.getPlayer(Player.class);
                    if (p == null) {
                        return;
                    }
                    UUID uuid = p.getUniqueId();
                    SkinProperty prop = event.getProperty();
                    String url = (prop != null && prop.getValue() != null) ? extractTextureUrl(prop.getValue()) : "";
                    if (!url.isEmpty()) {
                        liveTextureUrls.put(uuid, url);
                    } else {
                        liveTextureUrls.put(uuid, CLEARED_SENTINEL);
                    }
                    refreshPlayerHead(uuid);
                } catch (Throwable t) {
                    plugin.getLogger().fine("BlueMapSkinSync SkinApplyEvent error: " + t.getMessage());
                }
            });
            plugin.getLogger().info("BlueMapSkinSync: подписка на SkinsRestorer SkinApplyEvent активна.");
        } catch (Throwable t) {
            srSubscribed.set(false);
            plugin.getLogger().warning("BlueMapSkinSync: не удалось подписаться на SkinsRestorer (" + t.getMessage() + ").");
        }
    }

    private void scheduleBlueMapAttach(int attempt) {
        if (bmListenerRegistered.get() || attempt > 30) {
            return;
        }
        if (tryRegisterBlueMapListener()) {
            return;
        }
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> scheduleBlueMapAttach(attempt + 1), 20L);
    }

    private boolean tryRegisterBlueMapListener() {
        Plugin bm = Bukkit.getPluginManager().getPlugin("BlueMap");
        if (bm == null || !bm.isEnabled()) {
            return false;
        }
        if (!bmListenerRegistered.compareAndSet(false, true)) {
            return true;
        }
        try {
            ClassLoader cl = bm.getClass().getClassLoader();
            Class<?> apiCls = Class.forName("de.bluecolored.bluemap.api.BlueMapAPI", true, cl);
            this.bmApiClass = apiCls;

            Consumer<Object> listener = api -> onBlueMapEnabled(cl, api);
            this.bmEnableConsumer = listener;

            Method onEnable = apiCls.getMethod("onEnable", Consumer.class);
            onEnable.invoke(null, listener);
            return true;
        } catch (Throwable t) {
            bmListenerRegistered.set(false);
            plugin.getLogger().warning("BlueMapSkinSync: ошибка подключения к BlueMapAPI (" + t.getMessage() + ").");
            return false;
        }
    }

    private void onBlueMapEnabled(ClassLoader cl, Object api) {
        try {
            Class<?> apiCls = Class.forName("de.bluecolored.bluemap.api.BlueMapAPI", true, cl);
            Class<?> bmPluginApiCls = Class.forName("de.bluecolored.bluemap.api.plugin.Plugin", true, cl);
            Class<?> skinProviderCls = Class.forName("de.bluecolored.bluemap.api.plugin.SkinProvider", true, cl);

            Object bmPluginApi = apiCls.getMethod("getPlugin").invoke(api);
            Object fallbackProvider = bmPluginApiCls.getMethod("getSkinProvider").invoke(bmPluginApi);
            Method fallbackLoad = skinProviderCls.getMethod("load", UUID.class);

            Object proxyProvider = Proxy.newProxyInstance(
                cl,
                new Class<?>[] { skinProviderCls },
                (proxy, method, args) -> {
                    String mName = method.getName();
                    if ("load".equals(mName) && args != null && args.length == 1 && args[0] instanceof UUID uuid) {
                        Optional<BufferedImage> custom = loadCustomSkinImage(uuid);
                        if (custom.isPresent()) {
                            return custom;
                        }
                        if (fallbackProvider != null) {
                            return fallbackLoad.invoke(fallbackProvider, uuid);
                        }
                        return Optional.empty();
                    }
                    if ("toString".equals(mName)) {
                        return "BrimVanillaPlus-SkinsRestorer-SkinProvider";
                    }
                    if ("hashCode".equals(mName)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(mName)) {
                        return proxy == (args != null && args.length > 0 ? args[0] : null);
                    }
                    return null;
                }
            );

            bmPluginApiCls.getMethod("setSkinProvider", skinProviderCls).invoke(bmPluginApi, proxyProvider);

            // Resolve internal PlayerSkinUpdater so we can force instant head regeneration on skin change
            try {
                Method commonPluginMethod = api.getClass().getMethod("plugin");
                Object commonPlugin = commonPluginMethod.invoke(api);
                Object updater = commonPlugin.getClass().getMethod("getSkinUpdater").invoke(commonPlugin);
                Field updatesField = updater.getClass().getDeclaredField("skinUpdates");
                updatesField.setAccessible(true);
                Method updateMethod = updater.getClass().getMethod("updateSkin", UUID.class);
                this.bmSkinUpdater = updater;
                this.bmSkinUpdatesField = updatesField;
                this.bmUpdateSkinMethod = updateMethod;
            } catch (Throwable t) {
                plugin.getLogger().fine("BlueMapSkinSync: PlayerSkinUpdater throttle bypass unavailable (" + t.getMessage() + ")");
            }

            plugin.getLogger().info("BlueMapSkinSync: подключён SkinsRestorer SkinProvider к BlueMap.");

            // Refresh all currently online players' heads shortly after BlueMap enables
            Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> {
                for (Player online : Bukkit.getOnlinePlayers()) {
                    refreshPlayerHead(online.getUniqueId());
                }
            }, 40L);
        } catch (Throwable t) {
            plugin.getLogger().warning("BlueMapSkinSync: не удалось зарегистрировать SkinProvider (" + t.getMessage() + ").");
        }
    }

    /**
     * Immediately triggers BlueMap to regenerate the player's head PNG across all maps,
     * bypassing BlueMap's 1-hour per-player skin refresh cooldown.
     */
    public void refreshPlayerHead(UUID uuid, String knownTextureUrl) {
        if (uuid == null) {
            return;
        }
        if (knownTextureUrl != null) {
            if (!knownTextureUrl.isBlank()) {
                liveTextureUrls.put(uuid, knownTextureUrl.trim());
            } else {
                liveTextureUrls.put(uuid, CLEARED_SENTINEL);
            }
        }
        refreshPlayerHead(uuid);
    }

    public void refreshPlayerHead(UUID uuid) {
        if (uuid == null) {
            return;
        }
        Object updater = this.bmSkinUpdater;
        Method updateMethod = this.bmUpdateSkinMethod;
        if (updater == null || updateMethod == null) {
            return;
        }
        try {
            Field mapField = this.bmSkinUpdatesField;
            if (mapField != null) {
                Object mapObj = mapField.get(updater);
                if (mapObj instanceof Map<?, ?> map) {
                    map.remove(uuid);
                }
            }
            updateMethod.invoke(updater, uuid);
        } catch (Throwable t) {
            plugin.getLogger().fine("BlueMapSkinSync refresh error for " + uuid + ": " + t.getMessage());
        }
    }

    private Optional<BufferedImage> loadCustomSkinImage(UUID uuid) {
        String textureUrl = resolveSkinTextureUrl(uuid);
        if (textureUrl.isEmpty() || !ALLOWED_TEXTURE_URL.matcher(textureUrl).matches()) {
            return Optional.empty();
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(textureUrl))
                .timeout(Duration.ofSeconds(6))
                .header("User-Agent", "BrimWorld-BlueMapSkinSync/1.0")
                .GET()
                .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().length == 0) {
                return Optional.empty();
            }
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(resp.body()));
            if (img == null || img.getWidth() < 64 || img.getHeight() < 32) {
                return Optional.empty();
            }
            return Optional.of(img);
        } catch (Exception e) {
            plugin.getLogger().fine("BlueMapSkinSync: не удалось скачать скин для " + uuid + " (" + e.getMessage() + ")");
            return Optional.empty();
        }
    }

    private String resolveSkinTextureUrl(UUID uuid) {
        // 1. Freshly applied skin URL from SkinApplyEvent / brimworld.online portal upload
        String cached = liveTextureUrls.get(uuid);
        boolean wasCleared = CLEARED_SENTINEL.equals(cached);
        if (cached != null && !cached.isBlank() && !wasCleared) {
            return cached;
        }

        // 2. SkinsRestorer persistent storage (works for custom skins of both licensed & cracked players)
        String username = resolvePlayerName(uuid);
        try {
            SkinsRestorer sr = SkinsRestorerProvider.get();
            PlayerStorage ps = sr.getPlayerStorage();
            Optional<SkinProperty> custom = ps.getSkinOfPlayer(uuid);
            if (custom.isPresent()) {
                String url = extractTextureUrl(custom.get().getValue());
                if (!url.isEmpty()) {
                    return url;
                }
            }
            if (!username.isBlank()) {
                Optional<SkinProperty> forPlayer = ps.getSkinForPlayer(uuid, username, false);
                if (forPlayer.isPresent()) {
                    String url = extractTextureUrl(forPlayer.get().getValue());
                    if (!url.isEmpty()) {
                        return url;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // If skin was just explicitly cleared, skip PlayerProfile (it may still hold the pre-clear texture)
        // and let BlueMap fall back to MojangSkinProvider (or remove the stale head PNG for cracked accounts).
        if (wasCleared) {
            return "";
        }

        // 3. Live in-game PlayerProfile textures (covers licensed accounts & already-applied skins)
        Player online = Bukkit.getPlayer(uuid);
        if (online != null && online.isOnline()) {
            try {
                for (ProfileProperty prop : online.getPlayerProfile().getProperties()) {
                    if ("textures".equals(prop.getName()) && prop.getValue() != null && !prop.getValue().isBlank()) {
                        String url = extractTextureUrl(prop.getValue());
                        if (!url.isEmpty()) {
                            return url;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static String resolvePlayerName(UUID uuid) {
        Player online = Bukkit.getPlayer(uuid);
        if (online != null && online.getName() != null) {
            return online.getName();
        }
        try {
            OfflinePlayer off = Bukkit.getOfflinePlayer(uuid);
            if (off.getName() != null) {
                return off.getName();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String extractTextureUrl(String base64Value) {
        if (base64Value == null || base64Value.isBlank()) {
            return "";
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(base64Value), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(decoded).getAsJsonObject();
            if (!root.has("textures") || !root.get("textures").isJsonObject()) {
                return "";
            }
            JsonObject textures = root.getAsJsonObject("textures");
            if (textures.has("SKIN") && textures.get("SKIN").isJsonObject()) {
                JsonObject skin = textures.getAsJsonObject("SKIN");
                if (skin.has("url") && !skin.get("url").isJsonNull()) {
                    return skin.get("url").getAsString().trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }
}

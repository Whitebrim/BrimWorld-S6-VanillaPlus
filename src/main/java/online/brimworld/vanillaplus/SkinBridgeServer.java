package online.brimworld.vanillaplus;

import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.skinsrestorer.api.PropertyUtils;
import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.SkinsRestorerProvider;
import net.skinsrestorer.api.connections.model.MineSkinResponse;
import net.skinsrestorer.api.property.InputDataResult;
import net.skinsrestorer.api.property.MojangSkinDataResult;
import net.skinsrestorer.api.property.SkinIdentifier;
import net.skinsrestorer.api.property.SkinProperty;
import net.skinsrestorer.api.property.SkinVariant;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class SkinBridgeServer {
    private static final Gson GSON = new Gson();
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final SecureRandom RNG = new SecureRandom();
    private static final int MAX_PNG_BYTES = 128 * 1024;
    private static final Pattern MC_NAME_RE = Pattern.compile("^[A-Za-z0-9_]{3,16}$");

    private final BrimVanillaPlusPlugin plugin;
    private final BlueMapSkinSyncFeature blueMapSkinSync;
    private final String bindHost;
    private final int port;
    private final String token;
    private final String publicUrl;
    private final long codeTtlMillis;
    private final String serverName;

    private final Map<String, AuthCode> codes = new ConcurrentHashMap<>();
    private HttpServer server;
    private ExecutorService executor;

    public SkinBridgeServer(BrimVanillaPlusPlugin plugin, BlueMapSkinSyncFeature blueMapSkinSync) {
        this.plugin = plugin;
        this.blueMapSkinSync = blueMapSkinSync;
        this.bindHost = plugin.getConfig().getString("skin-bridge.bind", "127.0.0.1");
        this.port = plugin.getConfig().getInt("skin-bridge.port", 25590);
        this.token = plugin.getConfig().getString("skin-bridge.token", "");
        this.publicUrl = plugin.getConfig().getString("skin-bridge.public-url", "https://brimworld.online").replaceAll("/+$", "");
        this.codeTtlMillis = plugin.getConfig().getLong("skin-bridge.code-ttl-seconds", 600L) * 1000L;
        this.serverName = plugin.getConfig().getString("skin-bridge.server-name", "BrimWorld S6");
    }

    public void start() {
        if (!plugin.getConfig().getBoolean("skin-bridge.enabled", true)) {
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
            executor = Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "BrimSkinBridge-HTTP");
                t.setDaemon(true);
                return t;
            });
            server.setExecutor(executor);
            server.createContext("/api/status", this::handleStatus);
            server.createContext("/api/verify-code", this::handleVerifyCode);
            server.createContext("/api/skin", this::handleGetSkin);
            server.createContext("/api/skin/upload", this::handleUploadSkin);
            server.createContext("/api/skin/nick", this::handleNickSkin);
            server.createContext("/api/skin/reset", this::handleResetSkin);
            server.createContext("/api/whitelist/sync", this::handleWhitelistSync);
            server.createContext("/api/whitelist/add", this::handleWhitelistAdd);
            server.createContext("/api/whitelist/remove", this::handleWhitelistRemove);
            server.start();
            plugin.getLogger().info("SkinBridge HTTP запущен на " + bindHost + ":" + port);
        } catch (IOException e) {
            plugin.getLogger().severe("Не удалось запустить SkinBridge HTTP на " + bindHost + ":" + port + ": " + e.getMessage());
        }
    }

    public void stop() {
        if (server != null) {
            server.stop(1);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public String issueCode(Player player) {
        purgeExpired();
        // Remove previous active codes for this player
        codes.entrySet().removeIf(e -> e.getValue().uuid.equals(player.getUniqueId()));
        String code;
        do {
            code = String.format("%06d", RNG.nextInt(1_000_000));
        } while (codes.containsKey(code));
        codes.put(code, new AuthCode(player.getUniqueId(), player.getName(), System.currentTimeMillis() + codeTtlMillis));
        return code;
    }

    public String getPublicUrl() {
        return publicUrl;
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        codes.entrySet().removeIf(e -> e.getValue().expiresAt < now);
    }

    private boolean isAuthorized(HttpExchange ex) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String provided = ex.getRequestHeaders().getFirst("X-Bridge-Token");
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
            token.getBytes(StandardCharsets.UTF_8),
            provided.getBytes(StandardCharsets.UTF_8)
        );
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("serverName", serverName);
        res.addProperty("version", Bukkit.getMinecraftVersion());
        res.addProperty("maxPlayers", Bukkit.getMaxPlayers());
        JsonArray list = new JsonArray();
        for (Player p : Bukkit.getOnlinePlayers()) {
            list.add(p.getName());
        }
        res.addProperty("online", list.size());
        res.add("players", list);
        sendJson(ex, 200, res);
    }

    private void handleVerifyCode(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String code = body.has("code") ? body.get("code").getAsString().trim() : "";
            purgeExpired();
            AuthCode entry = codes.remove(code);
            if (entry == null || entry.expiresAt < System.currentTimeMillis()) {
                sendJson(ex, 404, err("invalid_or_expired_code"));
                return;
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("username", entry.username);
            res.addProperty("uuid", entry.uuid.toString());
            sendJson(ex, 200, res);
        } catch (Exception e) {
            sendJson(ex, 400, err("bad_request: " + e.getMessage()));
        }
    }

    private void handleGetSkin(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            String username = q.getOrDefault("username", "").trim();
            UUID uuid = resolvePlayerUuid(q.getOrDefault("uuid", ""), username);
            if (uuid == null) {
                sendJson(ex, 400, err("missing_uuid_or_username"));
                return;
            }
            SkinsRestorer sr = SkinsRestorerProvider.get();

            Optional<SkinIdentifier> customId = sr.getPlayerStorage().getSkinIdOfPlayer(uuid);
            ResolvedTexture resolved = resolveCurrentPlayerSkin(sr, uuid, username, true);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("uuid", uuid.toString());
            res.addProperty("hasCustomSkin", customId.isPresent());
            res.addProperty("textureUrl", resolved.textureUrl);
            res.addProperty("variant", resolved.variant);
            res.addProperty("capeUrl", resolved.capeUrl);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            sendJson(ex, 500, err("skin_lookup_failed: " + e.getMessage()));
        }
    }

    private void handleUploadSkin(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String username = body.has("username") && !body.get("username").isJsonNull() ? body.get("username").getAsString().trim() : "";
            String rawUuid = body.has("uuid") && !body.get("uuid").isJsonNull() ? body.get("uuid").getAsString().trim() : "";
            UUID uuid = resolvePlayerUuid(rawUuid, username);
            if (uuid == null) {
                sendJson(ex, 400, err("Не указан игрок"));
                return;
            }
            String variantStr = body.has("variant") ? body.get("variant").getAsString() : "CLASSIC";
            String pngB64 = body.get("pngBase64").getAsString();

            byte[] pngBytes = Base64.getDecoder().decode(pngB64);
            if (pngBytes.length == 0 || pngBytes.length > MAX_PNG_BYTES) {
                sendJson(ex, 400, err("Файл слишком большой (максимум 128 КБ)"));
                return;
            }
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
            if (img == null || img.getWidth() != 64 || (img.getHeight() != 64 && img.getHeight() != 32)) {
                sendJson(ex, 400, err("Скин должен быть PNG размером 64x64 или 64x32 пикселей"));
                return;
            }

            SkinVariant variant = "SLIM".equalsIgnoreCase(variantStr) ? SkinVariant.SLIM : SkinVariant.CLASSIC;
            SkinsRestorer sr = SkinsRestorerProvider.get();
            MineSkinResponse response = sr.getMineSkinAPI().genSkin(pngBytes, variant);
            SkinProperty prop = response.getProperty();

            String customName = "bw_" + uuid.toString().replace("-", "").substring(0, 16);
            sr.getSkinStorage().setCustomSkinData(customName, prop);
            sr.getPlayerStorage().setSkinIdOfPlayer(uuid, SkinIdentifier.ofCustom(customName));
            applyIfOnline(sr, uuid, prop, "<gold>[BrimWorld]</gold> <green>Скин успешно обновлён через сайт!</green>");

            ResolvedTexture resolved = extractFromBase64Value(prop.getValue(), variant.name());
            if (blueMapSkinSync != null) {
                blueMapSkinSync.refreshPlayerHead(uuid, resolved.textureUrl);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("uuid", uuid.toString());
            res.addProperty("textureUrl", resolved.textureUrl);
            res.addProperty("variant", resolved.variant);
            res.addProperty("capeUrl", resolved.capeUrl);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            plugin.getLogger().warning("Skin upload error: " + e.getMessage());
            sendJson(ex, 500, err("Не удалось подписать скин через MineSkin: " + e.getMessage()));
        }
    }

    private void handleNickSkin(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String username = body.has("username") && !body.get("username").isJsonNull() ? body.get("username").getAsString().trim() : "";
            String rawUuid = body.has("uuid") && !body.get("uuid").isJsonNull() ? body.get("uuid").getAsString().trim() : "";
            UUID uuid = resolvePlayerUuid(rawUuid, username);
            if (uuid == null) {
                sendJson(ex, 400, err("Не указан игрок"));
                return;
            }
            String skinName = body.get("skinName").getAsString().trim();
            if (skinName.isEmpty() || skinName.length() > 256) {
                sendJson(ex, 400, err("Некорректный ник или ссылка на скин"));
                return;
            }
            SkinVariant variant = null;
            if (body.has("variant") && !body.get("variant").isJsonNull()) {
                String vs = body.get("variant").getAsString();
                if ("SLIM".equalsIgnoreCase(vs)) {
                    variant = SkinVariant.SLIM;
                } else if ("CLASSIC".equalsIgnoreCase(vs)) {
                    variant = SkinVariant.CLASSIC;
                }
            }

            SkinsRestorer sr = SkinsRestorerProvider.get();
            Optional<InputDataResult> found = sr.getSkinStorage().findOrCreateSkinData(skinName, variant);
            if (found.isEmpty()) {
                sendJson(ex, 404, err("Скин с таким ником не найден"));
                return;
            }
            InputDataResult data = found.get();
            sr.getPlayerStorage().setSkinIdOfPlayer(uuid, data.getIdentifier());
            applyIfOnline(sr, uuid, data.getProperty(), "<gold>[BrimWorld]</gold> <green>Скин «" + skinName + "» применён через сайт!</green>");

            ResolvedTexture resolved = extractFromBase64Value(data.getProperty().getValue(), "CLASSIC");
            if (blueMapSkinSync != null) {
                blueMapSkinSync.refreshPlayerHead(uuid, resolved.textureUrl);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("uuid", uuid.toString());
            res.addProperty("textureUrl", resolved.textureUrl);
            res.addProperty("variant", resolved.variant);
            res.addProperty("capeUrl", resolved.capeUrl);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            plugin.getLogger().warning("Skin nick error: " + e.getMessage());
            sendJson(ex, 500, err("Ошибка установки скина: " + e.getMessage()));
        }
    }

    private void handleResetSkin(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String username = body.has("username") && !body.get("username").isJsonNull() ? body.get("username").getAsString().trim() : "";
            String rawUuid = body.has("uuid") && !body.get("uuid").isJsonNull() ? body.get("uuid").getAsString().trim() : "";
            UUID uuid = resolvePlayerUuid(rawUuid, username);
            if (uuid == null) {
                sendJson(ex, 400, err("Не указан игрок"));
                return;
            }
            SkinsRestorer sr = SkinsRestorerProvider.get();
            sr.getPlayerStorage().removeSkinIdOfPlayer(uuid);

            // Resolve natural skin (Mojang skin for licensed/matching nick, or empty for unique cracked nick)
            Optional<SkinProperty> naturalProp = Optional.empty();
            try {
                naturalProp = sr.getPlayerStorage().getSkinForPlayer(uuid, username, false);
            } catch (Exception ignored) {
            }
            if (naturalProp.isEmpty() && !username.isBlank()) {
                try {
                    naturalProp = sr.getSkinStorage().getPlayerSkin(username, false).map(MojangSkinDataResult::getSkinProperty);
                } catch (Exception ignored) {
                }
            }

            final SkinProperty targetApply = naturalProp.orElse(PropertyUtils.EMPTY_SKIN);
            Player online = Bukkit.getPlayer(uuid);
            if (online != null && online.isOnline()) {
                online.getScheduler().run(plugin, task -> {
                    try {
                        sr.getSkinApplier(Player.class).applySkin(online, targetApply);
                    } catch (Exception ignored) {
                    }
                    online.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <yellow>Кастомный скин сброшен через сайт.</yellow>"));
                }, null);
            }

            ResolvedTexture resolved = naturalProp
                .map(p -> extractFromBase64Value(p.getValue(), "CLASSIC"))
                .orElse(ResolvedTexture.EMPTY);
            if (blueMapSkinSync != null) {
                blueMapSkinSync.refreshPlayerHead(uuid, resolved.textureUrl);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("uuid", uuid.toString());
            res.addProperty("textureUrl", resolved.textureUrl);
            res.addProperty("variant", resolved.variant);
            res.addProperty("capeUrl", resolved.capeUrl);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            sendJson(ex, 500, err("Ошибка сброса скина: " + e.getMessage()));
        }
    }

    private void handleWhitelistSync(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            JsonArray arr = body.has("players") && body.get("players").isJsonArray()
                ? body.getAsJsonArray("players")
                : new JsonArray();
            Set<String> cleaned = new LinkedHashSet<>();
            Set<String> lowerSet = new LinkedHashSet<>();
            for (var el : arr) {
                if (el == null || el.isJsonNull()) continue;
                String name = el.getAsString().trim();
                if (MC_NAME_RE.matcher(name).matches() && lowerSet.add(name.toLowerCase())) {
                    cleaned.add(name);
                }
            }
            boolean kickNotAllowed = body.has("kickNotAllowed") && body.get("kickNotAllowed").getAsBoolean();
            String kickReason = body.has("kickReason") && !body.get("kickReason").isJsonNull()
                ? body.get("kickReason").getAsString()
                : "Доступ на сервер обновлён в личном кабинете brimworld.online";

            Path swDir = plugin.getDataFolder().getParentFile().toPath().resolve("SimpleWhitelist");
            Files.createDirectories(swDir);
            Path target = swDir.resolve("whitelist.txt");
            Path tmp = swDir.resolve("whitelist.txt.tmp");
            String content = String.join("\n", cleaned) + (cleaned.isEmpty() ? "" : "\n");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

            Bukkit.getGlobalRegionScheduler().run(plugin, task -> {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "simplewhitelist reload");
            });

            List<String> kicked = new ArrayList<>();
            if (kickNotAllowed) {
                for (Player online : Bukkit.getOnlinePlayers()) {
                    if (!lowerSet.contains(online.getName().toLowerCase()) && !online.isOp()) {
                        kicked.add(online.getName());
                        online.getScheduler().run(plugin, task ->
                            online.kick(MM.deserialize("<red>" + kickReason + "</red>")), null);
                    }
                }
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("count", cleaned.size());
            res.addProperty("kicked", kicked.size());
            sendJson(ex, 200, res);
        } catch (Exception e) {
            plugin.getLogger().warning("Whitelist sync error: " + e.getMessage());
            sendJson(ex, 500, err("whitelist_sync_failed: " + e.getMessage()));
        }
    }

    private void handleWhitelistAdd(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String username = body.has("username") ? body.get("username").getAsString().trim() : "";
            if (!MC_NAME_RE.matcher(username).matches()) {
                sendJson(ex, 400, err("invalid_username"));
                return;
            }
            Bukkit.getGlobalRegionScheduler().run(plugin, task ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "simplewhitelist add " + username));
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("username", username);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            sendJson(ex, 500, err("whitelist_add_failed: " + e.getMessage()));
        }
    }

    private void handleWhitelistRemove(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, err("method_not_allowed"));
            return;
        }
        if (!isAuthorized(ex)) {
            sendJson(ex, 401, err("unauthorized"));
            return;
        }
        try {
            JsonObject body = readJsonBody(ex);
            String username = body.has("username") ? body.get("username").getAsString().trim() : "";
            if (!MC_NAME_RE.matcher(username).matches()) {
                sendJson(ex, 400, err("invalid_username"));
                return;
            }
            boolean kick = !body.has("kick") || body.get("kick").getAsBoolean();
            String reason = body.has("reason") && !body.get("reason").isJsonNull()
                ? body.get("reason").getAsString()
                : "Вы удалены из вайтлиста BrimWorld.";

            Bukkit.getGlobalRegionScheduler().run(plugin, task ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "simplewhitelist remove " + username));

            if (kick) {
                Player online = Bukkit.getPlayerExact(username);
                if (online != null && online.isOnline()) {
                    online.getScheduler().run(plugin, task ->
                        online.kick(MM.deserialize("<red>" + reason + "</red>")), null);
                }
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("username", username);
            sendJson(ex, 200, res);
        } catch (Exception e) {
            sendJson(ex, 500, err("whitelist_remove_failed: " + e.getMessage()));
        }
    }

    private UUID resolvePlayerUuid(String rawUuid, String username) {
        if (rawUuid != null && !rawUuid.isBlank()) {
            try {
                return UUID.fromString(rawUuid.trim());
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (username != null && !username.isBlank()) {
            Player online = Bukkit.getPlayerExact(username);
            if (online != null) {
                return online.getUniqueId();
            }
            var cached = Bukkit.getOfflinePlayerIfCached(username);
            if (cached != null) {
                return cached.getUniqueId();
            }
            return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }

    private void applyIfOnline(SkinsRestorer sr, UUID uuid, SkinProperty prop, String message) {
        Player online = Bukkit.getPlayer(uuid);
        if (online != null && online.isOnline()) {
            online.getScheduler().run(plugin, task -> {
                sr.getSkinApplier(Player.class).applySkin(online, prop);
                online.sendMessage(MM.deserialize(message));
            }, null);
        }
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readAllBytes();
        String s = new String(raw, StandardCharsets.UTF_8);
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isBlank()) {
            return map;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static JsonObject err(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", msg);
        return o;
    }

    private static void sendJson(HttpExchange ex, int status, JsonObject obj) throws IOException {
        byte[] bytes = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private ResolvedTexture resolveCurrentPlayerSkin(SkinsRestorer sr, UUID uuid, String username, boolean preferLiveProfile) {
        // 1. Live in-game PlayerProfile (works for both online licensed accounts with native skin/cape and cracked accounts with applied skin)
        if (preferLiveProfile) {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null && online.isOnline()) {
                try {
                    for (ProfileProperty prop : online.getPlayerProfile().getProperties()) {
                        if ("textures".equals(prop.getName()) && prop.getValue() != null && !prop.getValue().isBlank()) {
                            ResolvedTexture live = extractFromBase64Value(prop.getValue(), "CLASSIC");
                            if (!live.textureUrl.isEmpty()) {
                                return live;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // 2. SkinsRestorer storage (isOnlineMode=false so it checks custom skin AND falls back to Mojang skin by username)
        try {
            Optional<SkinProperty> propOpt = sr.getPlayerStorage().getSkinForPlayer(uuid, username, false);
            if (propOpt.isPresent()) {
                ResolvedTexture fromSr = extractFromBase64Value(propOpt.get().getValue(), "CLASSIC");
                if (!fromSr.textureUrl.isEmpty()) {
                    return fromSr;
                }
            }
        } catch (Exception ignored) {
        }

        // 3. Direct SkinsRestorer Mojang lookup by username (offline licensed player without SR custom override)
        if (username != null && !username.isBlank()) {
            try {
                Optional<MojangSkinDataResult> mojang = sr.getSkinStorage().getPlayerSkin(username, false);
                if (mojang.isPresent()) {
                    ResolvedTexture fromMojang = extractFromBase64Value(mojang.get().getSkinProperty().getValue(), "CLASSIC");
                    if (!fromMojang.textureUrl.isEmpty()) {
                        return fromMojang;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return ResolvedTexture.EMPTY;
    }

    private static ResolvedTexture extractFromBase64Value(String base64Value, String fallbackVariant) {
        if (base64Value == null || base64Value.isBlank()) {
            return ResolvedTexture.EMPTY;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(base64Value), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(decoded).getAsJsonObject();
            if (!root.has("textures") || !root.get("textures").isJsonObject()) {
                return ResolvedTexture.EMPTY;
            }
            JsonObject textures = root.getAsJsonObject("textures");
            String skinUrl = "";
            String variant = fallbackVariant != null ? fallbackVariant : "CLASSIC";
            String capeUrl = "";

            if (textures.has("SKIN") && textures.get("SKIN").isJsonObject()) {
                JsonObject skinObj = textures.getAsJsonObject("SKIN");
                if (skinObj.has("url") && !skinObj.get("url").isJsonNull()) {
                    skinUrl = skinObj.get("url").getAsString();
                }
                if (skinObj.has("metadata") && skinObj.get("metadata").isJsonObject()) {
                    JsonObject meta = skinObj.getAsJsonObject("metadata");
                    if (meta.has("model") && "slim".equalsIgnoreCase(meta.get("model").getAsString())) {
                        variant = "SLIM";
                    } else {
                        variant = "CLASSIC";
                    }
                }
            }
            if (textures.has("CAPE") && textures.get("CAPE").isJsonObject()) {
                JsonObject capeObj = textures.getAsJsonObject("CAPE");
                if (capeObj.has("url") && !capeObj.get("url").isJsonNull()) {
                    capeUrl = capeObj.get("url").getAsString();
                }
            }
            return new ResolvedTexture(skinUrl, variant, capeUrl);
        } catch (Exception e) {
            return ResolvedTexture.EMPTY;
        }
    }

    private record ResolvedTexture(String textureUrl, String variant, String capeUrl) {
        static final ResolvedTexture EMPTY = new ResolvedTexture("", "CLASSIC", "");
    }

    private record AuthCode(UUID uuid, String username, long expiresAt) {}
}

package online.brimworld.vanillaplus;

import net.coreprotect.CoreProtect;
import net.coreprotect.CoreProtectAPI;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.Plugin;

public final class CoreProtectHook {
    private Object api;

    public void init(BrimVanillaPlusPlugin plugin) {
        try {
            CoreProtectAPI candidate = resolve();
            if (candidate != null) {
                this.api = candidate;
                plugin.getLogger().info("CoreProtect API v" + candidate.APIVersion() + " подключён для логирования палочки отладки и урожая.");
                return;
            }
            plugin.getLogger().warning("CoreProtect не найден или отключён — логирование действий в CoreProtect временно неактивно.");
        } catch (Throwable t) {
            plugin.getLogger().warning("Не удалось подключить CoreProtect API: " + t.getMessage());
        }
    }

    private CoreProtectAPI resolve() {
        if (api instanceof CoreProtectAPI existing && existing.isEnabled()) {
            return existing;
        }
        Plugin cp = Bukkit.getPluginManager().getPlugin("CoreProtect");
        if (cp != null && cp.isEnabled() && cp instanceof CoreProtect coreProtect) {
            CoreProtectAPI candidate = coreProtect.getAPI();
            if (candidate != null && candidate.isEnabled()) {
                this.api = candidate;
                return candidate;
            }
        }
        return null;
    }

    public void logBlockStateChange(String playerName, Location location, BlockData oldData, BlockData newData) {
        try {
            CoreProtectAPI active = resolve();
            if (active == null) {
                return;
            }
            active.logRemoval(playerName, location, oldData.getMaterial(), oldData);
            active.logPlacement(playerName, location, newData.getMaterial(), newData);
        } catch (Throwable ignored) {
            // Never interrupt block interaction if logger throws unexpectedly
        }
    }

    public void logRemoval(String playerName, Location location, BlockData oldData) {
        try {
            CoreProtectAPI active = resolve();
            if (active == null || oldData == null) {
                return;
            }
            active.logRemoval(playerName, location, oldData.getMaterial(), oldData);
        } catch (Throwable ignored) {
        }
    }

    public void logPlacement(String playerName, Location location, BlockData newData) {
        try {
            CoreProtectAPI active = resolve();
            if (active == null || newData == null) {
                return;
            }
            active.logPlacement(playerName, location, newData.getMaterial(), newData);
        } catch (Throwable ignored) {
        }
    }
}

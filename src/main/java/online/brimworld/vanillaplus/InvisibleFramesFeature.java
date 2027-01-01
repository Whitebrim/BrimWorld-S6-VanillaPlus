package online.brimworld.vanillaplus;

import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.concurrent.ThreadLocalRandom;

public final class InvisibleFramesFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onShearFrame(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player player = event.getPlayer();
        if (!player.isSneaking() || !player.hasPermission("brimvanillaplus.invisframe")) {
            return;
        }
        Entity clicked = event.getRightClicked();
        if (!(clicked instanceof ItemFrame frame)) {
            return;
        }
        ItemStack tool = player.getInventory().getItemInMainHand();
        if (tool.getType() != Material.SHEARS) {
            return;
        }

        event.setCancelled(true);
        boolean nextVisible = !frame.isVisible();
        frame.setVisible(nextVisible);
        player.swingMainHand();

        if (!nextVisible && player.getGameMode() != GameMode.CREATIVE) {
            damageShears(player, tool);
        }

        frame.getWorld().playSound(frame.getLocation(), Sound.ENTITY_SHEEP_SHEAR, 0.7f, nextVisible ? 0.9f : 1.2f);
        frame.getWorld().spawnParticle(Particle.END_ROD, frame.getLocation(), 5, 0.15, 0.15, 0.15, 0.01);
        player.sendActionBar(MM.deserialize(nextVisible
            ? "<gold>Рамка</gold> <gray>снова</gray> <green>видимая</green>"
            : "<gold>Рамка</gold> <gray>стала</gray> <aqua>невидимой</aqua>"));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFrameItemPopped(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof ItemFrame frame && !frame.isVisible()) {
            // Make frame visible again when the item inside is popped out so players don't lose empty invisible frames
            if (!frame.getItem().getType().isAir()) {
                frame.setVisible(true);
            }
        }
    }

    private static void damageShears(Player player, ItemStack tool) {
        ItemMeta meta = tool.getItemMeta();
        if (!(meta instanceof Damageable damageable) || meta.isUnbreakable()) {
            return;
        }
        int unbreaking = tool.getEnchantmentLevel(Enchantment.UNBREAKING);
        if (unbreaking > 0 && ThreadLocalRandom.current().nextInt(unbreaking + 1) != 0) {
            return;
        }
        int nextDamage = damageable.getDamage() + 1;
        if (nextDamage >= tool.getType().getMaxDurability()) {
            player.getInventory().setItemInMainHand(null);
            player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.8f, 1.0f);
        } else {
            damageable.setDamage(nextDamage);
            tool.setItemMeta(meta);
        }
    }
}

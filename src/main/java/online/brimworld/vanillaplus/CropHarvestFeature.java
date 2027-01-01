package online.brimworld.vanillaplus;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.Map;

public final class CropHarvestFeature implements Listener {
    // Strictly farmland vegetables/crops only (as requested)
    private static final Map<Material, Material> FARMLAND_CROPS = Map.of(
        Material.WHEAT, Material.WHEAT_SEEDS,
        Material.CARROTS, Material.CARROT,
        Material.POTATOES, Material.POTATO,
        Material.BEETROOTS, Material.BEETROOT_SEEDS
    );

    private final CoreProtectHook coreProtect;

    public CropHarvestFeature(CoreProtectHook coreProtect) {
        this.coreProtect = coreProtect;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onRightClickCrop(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isSneaking() || !player.hasPermission("brimvanillaplus.harvest")) {
            return;
        }
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }
        Material replantSeed = FARMLAND_CROPS.get(block.getType());
        if (replantSeed == null) {
            return;
        }
        if (block.getRelative(BlockFace.DOWN).getType() != Material.FARMLAND) {
            return;
        }
        BlockData data = block.getBlockData();
        if (!(data instanceof Ageable ageable) || ageable.getAge() < ageable.getMaximumAge()) {
            return;
        }

        event.setCancelled(true);
        ItemStack tool = player.getInventory().getItemInMainHand();
        Collection<ItemStack> drops = block.getDrops(tool, player);

        // Consume 1 seed/vegetable from drops for automatic replanting
        boolean replanted = false;
        for (ItemStack drop : drops) {
            if (!replanted && drop.getType() == replantSeed && drop.getAmount() > 0) {
                drop.setAmount(drop.getAmount() - 1);
                replanted = true;
                break;
            }
        }
        if (!replanted) {
            return;
        }

        BlockData oldData = data.clone();
        Ageable fresh = (Ageable) data.clone();
        fresh.setAge(0);

        Location loc = block.getLocation();
        block.setBlockData(fresh, true);
        coreProtect.logBlockStateChange(player.getName(), loc, oldData, fresh);

        Location dropLoc = loc.clone().add(0.5, 0.35, 0.5);
        for (ItemStack drop : drops) {
            if (drop != null && !drop.getType().isAir() && drop.getAmount() > 0) {
                block.getWorld().dropItemNaturally(dropLoc, drop);
            }
        }

        player.swingMainHand();
        block.getWorld().playSound(dropLoc, Sound.BLOCK_CROP_BREAK, 0.75f, 1.0f);
    }
}

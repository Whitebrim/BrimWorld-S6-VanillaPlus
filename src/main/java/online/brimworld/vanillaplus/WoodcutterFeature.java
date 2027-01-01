package online.brimworld.vanillaplus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.StonecuttingRecipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bidirectional, mathematically dupe-free woodcutting recipes in the Stonecutter
 * for all 13 Minecraft 26.4.1 wood families (including Poplar, Pale Oak, Bamboo,
 * Crimson, Warped, and 26.4 Shelves), plus 2-slab-to-plank crafting reverse recipes.
 *
 * <p>Conservation law (value in plank-equivalents P):
 * <ul>
 *   <li>Standard wood log-tier ({@code LOG/WOOD/STRIPPED_LOG/STRIPPED_WOOD/SHELF}) = {@code 4P};
 *       mutually interchangeable {@code 1:1}, and cuttable into {@code 4x} plank-tier or {@code 8x} half-plank-tier.</li>
 *   <li>Bamboo block-tier ({@code BAMBOO_BLOCK/STRIPPED_BAMBOO_BLOCK/BAMBOO_SHELF}) = {@code 2P};
 *       mutually interchangeable {@code 1:1}, and cuttable into {@code 2x} plank-tier or {@code 4x} half-plank-tier.</li>
 *   <li>Plank-tier ({@code PLANKS, STAIRS, FENCE, FENCE_GATE, TRAPDOOR, DOOR, PRESSURE_PLATE, BUTTON, SIGN},
 *       plus {@code BAMBOO_MOSAIC, BAMBOO_MOSAIC_STAIRS}) = {@code 1P};
 *       all mutually interchangeable {@code 1:1}, and cuttable into {@code 2x} slabs or {@code 2x} sticks.</li>
 *   <li>Half-plank-tier ({@code SLAB}, {@code BAMBOO_MOSAIC_SLAB}) = {@code 0.5P};
 *       cuttable into {@code 1x STICK} (and Bamboo slabs mutually {@code 1:1}),
 *       and reversible via 2 vertical slabs -> {@code 1 PLANKS} in the crafting grid
 *       (for Bamboo, vanilla already crafts 2 Bamboo Slabs -> 1 Bamboo Mosaic -> 1 Bamboo Planks in stonecutter;
 *       we add 2 Bamboo Mosaic Slabs -> 1 Bamboo Planks).</li>
 *   <li>Boats (5P, Fisherman emerald trade) and Hanging Signs (iron chains) are intentionally excluded.</li>
 * </ul>
 */
public final class WoodcutterFeature implements Listener {
    private final BrimVanillaPlusPlugin plugin;
    private final boolean enabled;
    private final List<NamespacedKey> registeredRecipeKeys = new ArrayList<>();
    private final List<NamespacedKey> discoverableCraftingKeys = new ArrayList<>();

    public WoodcutterFeature(BrimVanillaPlusPlugin plugin) {
        this.plugin = plugin;
        this.enabled = plugin.getConfig().getBoolean("woodcutter.enabled", true);
    }

    public void registerRecipes() {
        unregisterRecipes();
        if (!enabled) {
            return;
        }

        List<WoodFamily> families = List.of(
            standard("oak", Material.OAK_LOG, Material.OAK_WOOD, Material.STRIPPED_OAK_LOG, Material.STRIPPED_OAK_WOOD, Material.OAK_SHELF,
                Material.OAK_PLANKS, Material.OAK_STAIRS, Material.OAK_SLAB, Material.OAK_FENCE, Material.OAK_FENCE_GATE,
                Material.OAK_TRAPDOOR, Material.OAK_DOOR, Material.OAK_PRESSURE_PLATE, Material.OAK_BUTTON, Material.OAK_SIGN),
            standard("spruce", Material.SPRUCE_LOG, Material.SPRUCE_WOOD, Material.STRIPPED_SPRUCE_LOG, Material.STRIPPED_SPRUCE_WOOD, Material.SPRUCE_SHELF,
                Material.SPRUCE_PLANKS, Material.SPRUCE_STAIRS, Material.SPRUCE_SLAB, Material.SPRUCE_FENCE, Material.SPRUCE_FENCE_GATE,
                Material.SPRUCE_TRAPDOOR, Material.SPRUCE_DOOR, Material.SPRUCE_PRESSURE_PLATE, Material.SPRUCE_BUTTON, Material.SPRUCE_SIGN),
            standard("birch", Material.BIRCH_LOG, Material.BIRCH_WOOD, Material.STRIPPED_BIRCH_LOG, Material.STRIPPED_BIRCH_WOOD, Material.BIRCH_SHELF,
                Material.BIRCH_PLANKS, Material.BIRCH_STAIRS, Material.BIRCH_SLAB, Material.BIRCH_FENCE, Material.BIRCH_FENCE_GATE,
                Material.BIRCH_TRAPDOOR, Material.BIRCH_DOOR, Material.BIRCH_PRESSURE_PLATE, Material.BIRCH_BUTTON, Material.BIRCH_SIGN),
            standard("jungle", Material.JUNGLE_LOG, Material.JUNGLE_WOOD, Material.STRIPPED_JUNGLE_LOG, Material.STRIPPED_JUNGLE_WOOD, Material.JUNGLE_SHELF,
                Material.JUNGLE_PLANKS, Material.JUNGLE_STAIRS, Material.JUNGLE_SLAB, Material.JUNGLE_FENCE, Material.JUNGLE_FENCE_GATE,
                Material.JUNGLE_TRAPDOOR, Material.JUNGLE_DOOR, Material.JUNGLE_PRESSURE_PLATE, Material.JUNGLE_BUTTON, Material.JUNGLE_SIGN),
            standard("acacia", Material.ACACIA_LOG, Material.ACACIA_WOOD, Material.STRIPPED_ACACIA_LOG, Material.STRIPPED_ACACIA_WOOD, Material.ACACIA_SHELF,
                Material.ACACIA_PLANKS, Material.ACACIA_STAIRS, Material.ACACIA_SLAB, Material.ACACIA_FENCE, Material.ACACIA_FENCE_GATE,
                Material.ACACIA_TRAPDOOR, Material.ACACIA_DOOR, Material.ACACIA_PRESSURE_PLATE, Material.ACACIA_BUTTON, Material.ACACIA_SIGN),
            standard("dark_oak", Material.DARK_OAK_LOG, Material.DARK_OAK_WOOD, Material.STRIPPED_DARK_OAK_LOG, Material.STRIPPED_DARK_OAK_WOOD, Material.DARK_OAK_SHELF,
                Material.DARK_OAK_PLANKS, Material.DARK_OAK_STAIRS, Material.DARK_OAK_SLAB, Material.DARK_OAK_FENCE, Material.DARK_OAK_FENCE_GATE,
                Material.DARK_OAK_TRAPDOOR, Material.DARK_OAK_DOOR, Material.DARK_OAK_PRESSURE_PLATE, Material.DARK_OAK_BUTTON, Material.DARK_OAK_SIGN),
            standard("mangrove", Material.MANGROVE_LOG, Material.MANGROVE_WOOD, Material.STRIPPED_MANGROVE_LOG, Material.STRIPPED_MANGROVE_WOOD, Material.MANGROVE_SHELF,
                Material.MANGROVE_PLANKS, Material.MANGROVE_STAIRS, Material.MANGROVE_SLAB, Material.MANGROVE_FENCE, Material.MANGROVE_FENCE_GATE,
                Material.MANGROVE_TRAPDOOR, Material.MANGROVE_DOOR, Material.MANGROVE_PRESSURE_PLATE, Material.MANGROVE_BUTTON, Material.MANGROVE_SIGN),
            standard("cherry", Material.CHERRY_LOG, Material.CHERRY_WOOD, Material.STRIPPED_CHERRY_LOG, Material.STRIPPED_CHERRY_WOOD, Material.CHERRY_SHELF,
                Material.CHERRY_PLANKS, Material.CHERRY_STAIRS, Material.CHERRY_SLAB, Material.CHERRY_FENCE, Material.CHERRY_FENCE_GATE,
                Material.CHERRY_TRAPDOOR, Material.CHERRY_DOOR, Material.CHERRY_PRESSURE_PLATE, Material.CHERRY_BUTTON, Material.CHERRY_SIGN),
            standard("pale_oak", Material.PALE_OAK_LOG, Material.PALE_OAK_WOOD, Material.STRIPPED_PALE_OAK_LOG, Material.STRIPPED_PALE_OAK_WOOD, Material.PALE_OAK_SHELF,
                Material.PALE_OAK_PLANKS, Material.PALE_OAK_STAIRS, Material.PALE_OAK_SLAB, Material.PALE_OAK_FENCE, Material.PALE_OAK_FENCE_GATE,
                Material.PALE_OAK_TRAPDOOR, Material.PALE_OAK_DOOR, Material.PALE_OAK_PRESSURE_PLATE, Material.PALE_OAK_BUTTON, Material.PALE_OAK_SIGN),
            standard("poplar", Material.POPLAR_LOG, Material.POPLAR_WOOD, Material.STRIPPED_POPLAR_LOG, Material.STRIPPED_POPLAR_WOOD, Material.POPLAR_SHELF,
                Material.POPLAR_PLANKS, Material.POPLAR_STAIRS, Material.POPLAR_SLAB, Material.POPLAR_FENCE, Material.POPLAR_FENCE_GATE,
                Material.POPLAR_TRAPDOOR, Material.POPLAR_DOOR, Material.POPLAR_PRESSURE_PLATE, Material.POPLAR_BUTTON, Material.POPLAR_SIGN),
            standard("crimson", Material.CRIMSON_STEM, Material.CRIMSON_HYPHAE, Material.STRIPPED_CRIMSON_STEM, Material.STRIPPED_CRIMSON_HYPHAE, Material.CRIMSON_SHELF,
                Material.CRIMSON_PLANKS, Material.CRIMSON_STAIRS, Material.CRIMSON_SLAB, Material.CRIMSON_FENCE, Material.CRIMSON_FENCE_GATE,
                Material.CRIMSON_TRAPDOOR, Material.CRIMSON_DOOR, Material.CRIMSON_PRESSURE_PLATE, Material.CRIMSON_BUTTON, Material.CRIMSON_SIGN),
            standard("warped", Material.WARPED_STEM, Material.WARPED_HYPHAE, Material.STRIPPED_WARPED_STEM, Material.STRIPPED_WARPED_HYPHAE, Material.WARPED_SHELF,
                Material.WARPED_PLANKS, Material.WARPED_STAIRS, Material.WARPED_SLAB, Material.WARPED_FENCE, Material.WARPED_FENCE_GATE,
                Material.WARPED_TRAPDOOR, Material.WARPED_DOOR, Material.WARPED_PRESSURE_PLATE, Material.WARPED_BUTTON, Material.WARPED_SIGN),
            bamboo()
        );

        for (WoodFamily fam : families) {
            registerFamily(fam);
        }

        plugin.getLogger().info("Woodcutter: зарегистрировано " + registeredRecipeKeys.size()
            + " рецептов камнереза и верстака для " + families.size() + " пород дерева.");
    }

    public void unregisterRecipes() {
        for (NamespacedKey key : registeredRecipeKeys) {
            Bukkit.removeRecipe(key);
        }
        registeredRecipeKeys.clear();
        discoverableCraftingKeys.clear();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!discoverableCraftingKeys.isEmpty()) {
            event.getPlayer().discoverRecipes(discoverableCraftingKeys);
        }
    }

    private void registerFamily(WoodFamily fam) {
        int logRatio = fam.planksPerLog;

        // 1) Log-tier <-> Log-tier (1:1 bidirectional, no self-recipes)
        for (Material target : fam.logTier) {
            List<Material> others = excluding(fam.logTier, target);
            if (!others.isEmpty()) {
                addStonecutting(fam.id + "_log_to_" + shortName(target), others, target, 1);
            }
        }

        // 2) Log-tier -> Plank-tier (x4 for standard woods, x2 for Bamboo)
        for (Material target : fam.plankTier) {
            addStonecutting(fam.id + "_log_to_" + shortName(target), fam.logTier, target, logRatio);
        }

        // 3) Log-tier -> Half-plank-tier (slabs x8 / Bamboo x4) + Sticks (x8 / Bamboo x4)
        for (Material slab : fam.slabTier) {
            addStonecutting(fam.id + "_log_to_" + shortName(slab), fam.logTier, slab, logRatio * 2);
        }
        addStonecutting(fam.id + "_log_to_stick", fam.logTier, Material.STICK, logRatio * 2);

        // 4) Plank-tier <-> Plank-tier (1:1 bidirectional, no self-recipes)
        for (Material target : fam.plankTier) {
            List<Material> others = excluding(fam.plankTier, target);
            if (!others.isEmpty()) {
                addStonecutting(fam.id + "_plank_to_" + shortName(target), others, target, 1);
            }
        }

        // 5) Plank-tier -> Slabs (x2) and Sticks (x2)
        for (Material slab : fam.slabTier) {
            addStonecutting(fam.id + "_plank_to_" + shortName(slab), fam.plankTier, slab, 2);
        }
        addStonecutting(fam.id + "_plank_to_stick", fam.plankTier, Material.STICK, 2);

        // 6) Half-plank-tier <-> Half-plank-tier (for Bamboo: slab <-> mosaic slab 1:1) & -> Stick (1:1)
        if (fam.slabTier.size() > 1) {
            for (Material target : fam.slabTier) {
                List<Material> others = excluding(fam.slabTier, target);
                if (!others.isEmpty()) {
                    addStonecutting(fam.id + "_slab_to_" + shortName(target), others, target, 1);
                }
            }
        }
        addStonecutting(fam.id + "_slab_to_stick", fam.slabTier, Material.STICK, 1);

        // 7) Reverse crafting: 2 vertical slabs -> 1 plank (skip BAMBOO_SLAB which already crafts BAMBOO_MOSAIC in vanilla)
        for (Material slab : fam.slabTier) {
            if (slab == Material.BAMBOO_SLAB) {
                continue;
            }
            addTwoSlabsToPlank(fam.id + "_" + shortName(slab) + "_to_planks", slab, fam.planks);
        }
    }

    private void addStonecutting(String keyName, List<Material> inputs, Material output, int amount) {
        NamespacedKey key = new NamespacedKey(plugin, "wc_" + keyName);
        Bukkit.removeRecipe(key);
        RecipeChoice choice = new RecipeChoice.MaterialChoice(inputs);
        StonecuttingRecipe recipe = new StonecuttingRecipe(key, new ItemStack(output, amount), choice);
        recipe.setGroup("brim_woodcutter");
        if (Bukkit.addRecipe(recipe)) {
            registeredRecipeKeys.add(key);
        }
    }

    private void addTwoSlabsToPlank(String keyName, Material slab, Material planks) {
        NamespacedKey key = new NamespacedKey(plugin, "wc_" + keyName);
        Bukkit.removeRecipe(key);
        ShapedRecipe recipe = new ShapedRecipe(key, new ItemStack(planks, 1));
        recipe.shape("S", "S");
        recipe.setIngredient('S', slab);
        recipe.setGroup("brim_slabs_to_planks");
        if (Bukkit.addRecipe(recipe)) {
            registeredRecipeKeys.add(key);
            discoverableCraftingKeys.add(key);
        }
    }

    private static List<Material> excluding(List<Material> source, Material excluded) {
        List<Material> out = new ArrayList<>(source.size());
        for (Material m : source) {
            if (m != excluded) {
                out.add(m);
            }
        }
        return out;
    }

    private static String shortName(Material material) {
        return material.name().toLowerCase(Locale.ROOT);
    }

    private static WoodFamily standard(
        String id,
        Material log, Material wood, Material strippedLog, Material strippedWood, Material shelf,
        Material planks, Material stairs, Material slab, Material fence, Material fenceGate,
        Material trapdoor, Material door, Material pressurePlate, Material button, Material sign
    ) {
        return new WoodFamily(
            id,
            4,
            planks,
            List.of(log, wood, strippedLog, strippedWood, shelf),
            List.of(planks, stairs, fence, fenceGate, trapdoor, door, pressurePlate, button, sign),
            List.of(slab)
        );
    }

    private static WoodFamily bamboo() {
        return new WoodFamily(
            "bamboo",
            2,
            Material.BAMBOO_PLANKS,
            List.of(Material.BAMBOO_BLOCK, Material.STRIPPED_BAMBOO_BLOCK, Material.BAMBOO_SHELF),
            List.of(
                Material.BAMBOO_PLANKS,
                Material.BAMBOO_MOSAIC,
                Material.BAMBOO_STAIRS,
                Material.BAMBOO_MOSAIC_STAIRS,
                Material.BAMBOO_FENCE,
                Material.BAMBOO_FENCE_GATE,
                Material.BAMBOO_TRAPDOOR,
                Material.BAMBOO_DOOR,
                Material.BAMBOO_PRESSURE_PLATE,
                Material.BAMBOO_BUTTON,
                Material.BAMBOO_SIGN
            ),
            List.of(Material.BAMBOO_SLAB, Material.BAMBOO_MOSAIC_SLAB)
        );
    }

    private record WoodFamily(
        String id,
        int planksPerLog,
        Material planks,
        List<Material> logTier,
        List<Material> plankTier,
        List<Material> slabTier
    ) {}
}

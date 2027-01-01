package online.brimworld.vanillaplus;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.AnaloguePowerable;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.FaceAttachable;
import org.bukkit.block.data.Hatchable;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.Openable;
import org.bukkit.block.data.Orientable;
import org.bukkit.block.data.Powerable;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Rotatable;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Beehive;
import org.bukkit.block.data.type.Bell;
import org.bukkit.block.data.type.Cake;
import org.bukkit.block.data.type.Campfire;
import org.bukkit.block.data.type.Candle;
import org.bukkit.block.data.type.Chest;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.EndPortalFrame;
import org.bukkit.block.data.type.Fence;
import org.bukkit.block.data.type.Gate;
import org.bukkit.block.data.type.Lantern;
import org.bukkit.block.data.type.Piston;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.block.data.type.SeaPickle;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Snow;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TechnicalPiston;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.block.data.type.TurtleEgg;
import org.bukkit.block.data.type.Wall;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class DebugStickFeature implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final BlockFace[] CARDINAL_FACES = {
        BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST
    };

    private static final Set<Material> BLOCKED_MATERIALS = EnumSet.of(
        Material.NETHER_PORTAL,
        Material.END_PORTAL,
        Material.END_PORTAL_FRAME,
        Material.SPAWNER,
        Material.TRIAL_SPAWNER,
        Material.VAULT,
        Material.COMMAND_BLOCK,
        Material.CHAIN_COMMAND_BLOCK,
        Material.REPEATING_COMMAND_BLOCK,
        Material.STRUCTURE_BLOCK,
        Material.JIGSAW,
        Material.BARRIER,
        Material.BEDROCK,
        Material.TNT,
        Material.DRAGON_EGG,
        Material.FARMLAND,
        Material.SCULK_SHRIEKER,
        Material.SCULK_CATALYST,
        Material.SCULK_SENSOR,
        Material.CALIBRATED_SCULK_SENSOR,
        Material.DECORATED_POT,
        Material.SUSPICIOUS_SAND,
        Material.SUSPICIOUS_GRAVEL,
        Material.JUKEBOX,
        Material.LECTERN,
        Material.OBSERVER,
        Material.REPEATER,
        Material.COMPARATOR,
        Material.REDSTONE_WIRE,
        Material.DAYLIGHT_DETECTOR,
        Material.TRIPWIRE,
        Material.TRIPWIRE_HOOK,
        Material.RESPAWN_ANCHOR
    );

    private final BrimVanillaPlusPlugin plugin;
    private final CoreProtectHook coreProtect;
    private final NamespacedKey stickKey;
    private final NamespacedKey recipeKey;
    private final Map<UUID, Map<Material, String>> selectedProperty = new ConcurrentHashMap<>();
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();

    public DebugStickFeature(BrimVanillaPlusPlugin plugin, CoreProtectHook coreProtect) {
        this.plugin = plugin;
        this.coreProtect = coreProtect;
        this.stickKey = new NamespacedKey(plugin, "survival_debug_stick");
        this.recipeKey = new NamespacedKey(plugin, "survival_debug_stick_recipe");
    }

    public void registerRecipe() {
        Bukkit.removeRecipe(recipeKey);
        ShapedRecipe recipe = new ShapedRecipe(recipeKey, createStickItem());
        recipe.shape("  A", " C ", "S  ");
        recipe.setIngredient('A', Material.AMETHYST_SHARD);
        recipe.setIngredient('C', Material.COPPER_INGOT);
        recipe.setIngredient('S', Material.STICK);
        Bukkit.addRecipe(recipe);
    }

    public ItemStack createStickItem() {
        ItemStack item = new ItemStack(Material.STICK, 1);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(MM.deserialize("<!italic><gradient:#FFD54F:#FF9800><bold>Палочка отладки</bold></gradient>"));
        meta.lore(List.of(
            MM.deserialize("<!italic><gray>Декоративный инструмент для строителей</gray>"),
            MM.deserialize("<!italic><dark_gray>────────────────────────</dark_gray>"),
            MM.deserialize("<!italic><yellow>ЛКМ</yellow> <gray>— выбрать свойство блока</gray>"),
            MM.deserialize("<!italic><yellow>ПКМ</yellow> <gray>— изменить (Shift — назад)</gray>"),
            MM.deserialize("<!italic><dark_gray>Все изменения логируются в CoreProtect</dark_gray>")
        ));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(stickKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public boolean isSurvivalDebugStick(ItemStack item) {
        if (item == null || item.getType() != Material.STICK || !item.hasItemMeta()) {
            return false;
        }
        Byte marker = item.getItemMeta().getPersistentDataContainer().get(stickKey, PersistentDataType.BYTE);
        return marker != null && marker == (byte) 1;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        event.getPlayer().discoverRecipe(recipeKey);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Action action = event.getAction();
        if (action != Action.LEFT_CLICK_BLOCK && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        ItemStack item = event.getItem();
        if (!isSurvivalDebugStick(item)) {
            return;
        }
        Player player = event.getPlayer();
        if (!player.hasPermission("brimvanillaplus.debugstick")) {
            return;
        }
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }

        // Always cancel vanilla block break / right-click open while using the stick
        event.setCancelled(true);

        long now = System.currentTimeMillis();
        Long last = cooldowns.get(player.getUniqueId());
        if (last != null && now - last < 80L) {
            return;
        }
        cooldowns.put(player.getUniqueId(), now);

        BlockData data = block.getBlockData();
        if (!isBlockAllowed(block, data)) {
            sendActionBar(player, "<red>Этот блок нельзя изменять палочкой отладки</red>");
            return;
        }

        List<EditableProp> props = getEditableProperties(block.getType(), data);
        if (props.isEmpty()) {
            sendActionBar(player, "<gray>У этого блока нет декоративных свойств</gray>");
            return;
        }

        Map<Material, String> playerMap = selectedProperty.computeIfAbsent(player.getUniqueId(), k -> new ConcurrentHashMap<>());
        String currentKey = playerMap.get(block.getType());
        int idx = 0;
        if (currentKey != null) {
            for (int i = 0; i < props.size(); i++) {
                if (props.get(i).id.equals(currentKey)) {
                    idx = i;
                    break;
                }
            }
        }

        if (action == Action.LEFT_CLICK_BLOCK) {
            if (currentKey != null && props.size() > 1) {
                idx = (idx + 1) % props.size();
            }
            EditableProp chosen = props.get(idx);
            playerMap.put(block.getType(), chosen.id);
            sendActionBar(player, "<gold>Палочка отладки</gold> <dark_gray>• </dark_gray><gray>Выбрано:</gray> <yellow>"
                + chosen.ruName + "</yellow> <dark_gray>(</dark_gray><white>" + chosen.describe(data) + "</white><dark_gray>)</dark_gray>");
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.45f, 1.35f);
            return;
        }

        // RIGHT_CLICK_BLOCK: apply property change
        EditableProp chosen = props.get(idx);
        playerMap.put(block.getType(), chosen.id);

        BlockData oldData = data.clone();
        BlockData newData = data.clone();
        boolean reverse = player.isSneaking();
        boolean changed = chosen.cycle(newData, reverse);
        if (!changed || newData.equals(oldData)) {
            sendActionBar(player, "<gray>Нет других вариантов для свойства</gray> <yellow>" + chosen.ruName + "</yellow>");
            return;
        }

        Location loc = block.getLocation();
        block.setBlockData(newData, false);
        coreProtect.logBlockStateChange(player.getName(), loc, oldData, newData);

        player.swingMainHand();
        player.playSound(loc, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.55f, reverse ? 0.9f : 1.15f);
        sendActionBar(player, "<gold>Палочка отладки</gold> <dark_gray>• </dark_gray><yellow>"
            + chosen.ruName + "</yellow><gray>:</gray> <green>" + chosen.describe(newData) + "</green>");
    }

    private boolean isBlockAllowed(Block block, BlockData data) {
        Material mat = block.getType();
        if (BLOCKED_MATERIALS.contains(mat)) {
            return false;
        }
        String name = mat.name();
        if (name.endsWith("_BED") || name.endsWith("_DOOR") || name.contains("SHULKER")
            || name.contains("CHEST") || name.contains("PISTON") || name.contains("BUTTON")
            || name.contains("PRESSURE_PLATE") || name.contains("COMMAND") || name.contains("PORTAL")
            || name.contains("FURNACE") || name.contains("CAMPFIRE") || name.contains("CAULDRON")
            || name.contains("BEEHIVE") || name.contains("BEE_NEST") || name.contains("HOPPER")
            || name.contains("DISPENSER") || name.contains("DROPPER") || name.contains("RAIL") && mat != Material.RAIL) {
            return false;
        }
        if (data instanceof Bed || data instanceof Door || data instanceof Chest
            || data instanceof Piston || data instanceof TechnicalPiston || data instanceof EndPortalFrame
            || data instanceof AnaloguePowerable || data instanceof Ageable || data instanceof Levelled
            || data instanceof Hatchable || data instanceof TurtleEgg || data instanceof SeaPickle
            || data instanceof Candle || data instanceof Snow || data instanceof Cake
            || data instanceof Campfire || data instanceof RespawnAnchor || data instanceof Beehive) {
            return false;
        }
        if (data instanceof Powerable && !(data instanceof TrapDoor) && !(data instanceof Gate)) {
            return false;
        }
        BlockState state = block.getState();
        if (state instanceof InventoryHolder) {
            return false;
        }
        return true;
    }

    private List<EditableProp> getEditableProperties(Material mat, BlockData data) {
        List<EditableProp> list = new ArrayList<>();

        if (data instanceof Directional dir && dir.getFaces().size() > 1) {
            list.add(new EditableProp("facing", "Направление",
                d -> ruFace(((Directional) d).getFacing()),
                (d, rev) -> {
                    Directional dd = (Directional) d;
                    List<BlockFace> faces = new ArrayList<>(dd.getFaces());
                    faces.sort(Comparator.comparingInt(Enum::ordinal));
                    BlockFace next = cycleList(faces, dd.getFacing(), rev);
                    dd.setFacing(next);
                    return true;
                }));
        }

        if (data instanceof Orientable ori && ori.getAxes().size() > 1) {
            list.add(new EditableProp("axis", "Ось",
                d -> ((Orientable) d).getAxis().name(),
                (d, rev) -> {
                    Orientable oo = (Orientable) d;
                    List<org.bukkit.Axis> axes = new ArrayList<>(oo.getAxes());
                    axes.sort(Comparator.comparingInt(Enum::ordinal));
                    oo.setAxis(cycleList(axes, oo.getAxis(), rev));
                    return true;
                }));
        }

        if (data instanceof Rotatable) {
            List<BlockFace> rotFaces = List.of(
                BlockFace.SOUTH, BlockFace.SOUTH_SOUTH_WEST, BlockFace.SOUTH_WEST, BlockFace.WEST_SOUTH_WEST,
                BlockFace.WEST, BlockFace.WEST_NORTH_WEST, BlockFace.NORTH_WEST, BlockFace.NORTH_NORTH_WEST,
                BlockFace.NORTH, BlockFace.NORTH_NORTH_EAST, BlockFace.NORTH_EAST, BlockFace.EAST_NORTH_EAST,
                BlockFace.EAST, BlockFace.EAST_SOUTH_EAST, BlockFace.SOUTH_EAST, BlockFace.SOUTH_SOUTH_EAST
            );
            list.add(new EditableProp("rotation", "Поворот",
                d -> ruFace(((Rotatable) d).getRotation()),
                (d, rev) -> {
                    Rotatable rr = (Rotatable) d;
                    rr.setRotation(cycleList(rotFaces, rr.getRotation(), rev));
                    return true;
                }));
        }

        if (data instanceof Stairs) {
            List<Stairs.Shape> shapes = List.of(Stairs.Shape.values());
            list.add(new EditableProp("shape", "Форма ступеньки",
                d -> ruStairsShape(((Stairs) d).getShape()),
                (d, rev) -> {
                    Stairs s = (Stairs) d;
                    s.setShape(cycleList(shapes, s.getShape(), rev));
                    return true;
                }));
            list.add(new EditableProp("half", "Половина",
                d -> ((Stairs) d).getHalf() == Bisected.Half.TOP ? "Верх" : "Низ",
                (d, rev) -> {
                    Stairs s = (Stairs) d;
                    s.setHalf(s.getHalf() == Bisected.Half.TOP ? Bisected.Half.BOTTOM : Bisected.Half.TOP);
                    return true;
                }));
        }

        // Slabs: strictly TOP <-> BOTTOM, NEVER DOUBLE!
        if (data instanceof Slab slab && slab.getType() != Slab.Type.DOUBLE) {
            list.add(new EditableProp("slab_type", "Положение плиты",
                d -> ((Slab) d).getType() == Slab.Type.TOP ? "Верх" : "Низ",
                (d, rev) -> {
                    Slab s = (Slab) d;
                    if (s.getType() == Slab.Type.DOUBLE) {
                        return false;
                    }
                    s.setType(s.getType() == Slab.Type.TOP ? Slab.Type.BOTTOM : Slab.Type.TOP);
                    return true;
                }));
        }

        if (data instanceof TrapDoor) {
            list.add(new EditableProp("half", "Половина",
                d -> ((TrapDoor) d).getHalf() == Bisected.Half.TOP ? "Верх" : "Низ",
                (d, rev) -> {
                    TrapDoor t = (TrapDoor) d;
                    t.setHalf(t.getHalf() == Bisected.Half.TOP ? Bisected.Half.BOTTOM : Bisected.Half.TOP);
                    return true;
                }));
            list.add(new EditableProp("open", "Открыт",
                d -> ((Openable) d).isOpen() ? "Да" : "Нет",
                (d, rev) -> {
                    Openable o = (Openable) d;
                    o.setOpen(!o.isOpen());
                    return true;
                }));
        }

        if (data instanceof Gate) {
            list.add(new EditableProp("in_wall", "В стене",
                d -> ((Gate) d).isInWall() ? "Да" : "Нет",
                (d, rev) -> {
                    Gate g = (Gate) d;
                    g.setInWall(!g.isInWall());
                    return true;
                }));
        }

        if (data instanceof Wall) {
            List<Wall.Height> heights = List.of(Wall.Height.NONE, Wall.Height.LOW, Wall.Height.TALL);
            list.add(new EditableProp("wall_up", "Столб в центре",
                d -> ((Wall) d).isUp() ? "Да" : "Нет",
                (d, rev) -> {
                    Wall w = (Wall) d;
                    w.setUp(!w.isUp());
                    return true;
                }));
            for (BlockFace face : CARDINAL_FACES) {
                list.add(new EditableProp("wall_" + face.name().toLowerCase(), "Стена (" + ruFace(face) + ")",
                    d -> ruWallHeight(((Wall) d).getHeight(face)),
                    (d, rev) -> {
                        Wall w = (Wall) d;
                        w.setHeight(face, cycleList(heights, w.getHeight(face), rev));
                        return true;
                    }));
            }
        }

        // Only decorative fences, glass panes, and iron bars for MultipleFacing
        if (data instanceof MultipleFacing && isSafeMultipleFacing(mat, data)) {
            for (BlockFace face : CARDINAL_FACES) {
                list.add(new EditableProp("conn_" + face.name().toLowerCase(), "Соединение (" + ruFace(face) + ")",
                    d -> ((MultipleFacing) d).hasFace(face) ? "Да" : "Нет",
                    (d, rev) -> {
                        MultipleFacing mf = (MultipleFacing) d;
                        if (!mf.getAllowedFaces().contains(face)) {
                            return false;
                        }
                        mf.setFace(face, !mf.hasFace(face));
                        return true;
                    }));
            }
        }

        if (data instanceof Rail rail && mat == Material.RAIL) {
            List<Rail.Shape> shapes = new ArrayList<>(rail.getShapes());
            shapes.sort(Comparator.comparingInt(Enum::ordinal));
            list.add(new EditableProp("rail_shape", "Форма рельс",
                d -> ruRailShape(((Rail) d).getShape()),
                (d, rev) -> {
                    Rail r = (Rail) d;
                    r.setShape(cycleList(shapes, r.getShape(), rev));
                    return true;
                }));
        }

        if (data instanceof Lantern) {
            list.add(new EditableProp("hanging", "Подвешен",
                d -> ((Lantern) d).isHanging() ? "Да" : "Нет",
                (d, rev) -> {
                    Lantern l = (Lantern) d;
                    l.setHanging(!l.isHanging());
                    return true;
                }));
        }

        if (data instanceof Bell) {
            List<Bell.Attachment> atts = List.of(Bell.Attachment.values());
            list.add(new EditableProp("attachment", "Крепление",
                d -> ruBellAttachment(((Bell) d).getAttachment()),
                (d, rev) -> {
                    Bell b = (Bell) d;
                    b.setAttachment(cycleList(atts, b.getAttachment(), rev));
                    return true;
                }));
        }

        if (data instanceof FaceAttachable) {
            List<FaceAttachable.AttachedFace> faces = List.of(FaceAttachable.AttachedFace.values());
            list.add(new EditableProp("attached_face", "Плоскость",
                d -> ruAttachedFace(((FaceAttachable) d).getAttachedFace()),
                (d, rev) -> {
                    FaceAttachable fa = (FaceAttachable) d;
                    fa.setAttachedFace(cycleList(faces, fa.getAttachedFace(), rev));
                    return true;
                }));
        }

        return list;
    }

    private boolean isSafeMultipleFacing(Material mat, BlockData data) {
        if (data instanceof Fence) {
            return true;
        }
        String name = mat.name();
        return name.endsWith("_PANE") || mat == Material.GLASS_PANE || mat == Material.IRON_BARS;
    }

    private static <T> T cycleList(List<T> list, T current, boolean reverse) {
        int i = list.indexOf(current);
        if (i < 0) {
            return list.get(0);
        }
        int next = reverse ? (i - 1 + list.size()) % list.size() : (i + 1) % list.size();
        return list.get(next);
    }

    private static void sendActionBar(Player player, String miniMessage) {
        Component comp = MM.deserialize(miniMessage);
        player.sendActionBar(comp);
    }

    private static String ruFace(BlockFace f) {
        return switch (f) {
            case NORTH -> "Север";
            case SOUTH -> "Юг";
            case EAST -> "Восток";
            case WEST -> "Запад";
            case UP -> "Вверх";
            case DOWN -> "Вниз";
            case NORTH_EAST -> "СВ";
            case NORTH_WEST -> "СЗ";
            case SOUTH_EAST -> "ЮВ";
            case SOUTH_WEST -> "ЮЗ";
            default -> f.name();
        };
    }

    private static String ruStairsShape(Stairs.Shape s) {
        return switch (s) {
            case STRAIGHT -> "Прямая";
            case INNER_LEFT -> "Внутренний угол (лев.)";
            case INNER_RIGHT -> "Внутренний угол (прав.)";
            case OUTER_LEFT -> "Внешний угол (лев.)";
            case OUTER_RIGHT -> "Внешний угол (прав.)";
        };
    }

    private static String ruWallHeight(Wall.Height h) {
        return switch (h) {
            case NONE -> "Нет";
            case LOW -> "Низкая";
            case TALL -> "Высокая";
        };
    }

    private static String ruRailShape(Rail.Shape s) {
        return switch (s) {
            case NORTH_SOUTH -> "Север–Юг";
            case EAST_WEST -> "Восток–Запад";
            case ASCENDING_EAST -> "Подъём на восток";
            case ASCENDING_WEST -> "Подъём на запад";
            case ASCENDING_NORTH -> "Подъём на север";
            case ASCENDING_SOUTH -> "Подъём на юг";
            case SOUTH_EAST -> "Поворот Ю–В";
            case SOUTH_WEST -> "Поворот Ю–З";
            case NORTH_WEST -> "Поворот С–З";
            case NORTH_EAST -> "Поворот С–В";
        };
    }

    private static String ruBellAttachment(Bell.Attachment a) {
        return switch (a) {
            case FLOOR -> "Пол";
            case CEILING -> "Потолок";
            case SINGLE_WALL -> "Одна стена";
            case DOUBLE_WALL -> "Две стены";
        };
    }

    private static String ruAttachedFace(FaceAttachable.AttachedFace f) {
        return switch (f) {
            case FLOOR -> "Пол";
            case WALL -> "Стена";
            case CEILING -> "Потолок";
        };
    }

    @FunctionalInterface
    private interface PropDescriber {
        String describe(BlockData data);
    }

    @FunctionalInterface
    private interface PropCycler {
        boolean cycle(BlockData data, boolean reverse);
    }

    private static final class EditableProp {
        final String id;
        final String ruName;
        final PropDescriber describer;
        final PropCycler cycler;

        EditableProp(String id, String ruName, PropDescriber describer, PropCycler cycler) {
            this.id = id;
            this.ruName = ruName;
            this.describer = describer;
            this.cycler = cycler;
        }

        String describe(BlockData d) {
            return describer.describe(d);
        }

        boolean cycle(BlockData d, boolean reverse) {
            return cycler.cycle(d, reverse);
        }
    }
}

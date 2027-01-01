package online.brimworld.vanillaplus;

import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

public final class BrimVanillaPlusPlugin extends JavaPlugin implements CommandExecutor {
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private CoreProtectHook coreProtect;
    private DebugStickFeature debugStickFeature;
    private LightBlockFeature lightBlockFeature;
    private TreeCapitatorFeature treeCapitatorFeature;
    private GraveGuardFeature graveGuardFeature;
    private JoinProtectionFeature joinProtectionFeature;
    private AutoRestartFeature autoRestartFeature;
    private PersonalLootFeature personalLootFeature;
    private QuietVillagersFeature quietVillagersFeature;
    private WoodcutterFeature woodcutterFeature;
    private SkinBridgeServer skinBridge;
    private BlueMapSkinSyncFeature blueMapSkinSync;
    private PlayerEncounterFeature encounterFeature;
    private PlayerBioBubbleFeature bioBubbleFeature;
    private PastPortalFeature pastPortal;
    private DimensionLockFeature dimensionLock;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.coreProtect = new CoreProtectHook();
        this.coreProtect.init(this);

        this.debugStickFeature = new DebugStickFeature(this, coreProtect);
        this.debugStickFeature.registerRecipe();

        this.lightBlockFeature = new LightBlockFeature(this, coreProtect);
        this.lightBlockFeature.registerRecipe();

        this.treeCapitatorFeature = new TreeCapitatorFeature(this, coreProtect);
        this.graveGuardFeature = new GraveGuardFeature(this);
        this.joinProtectionFeature = new JoinProtectionFeature(this);
        this.autoRestartFeature = new AutoRestartFeature(this);

        this.pastPortal = new PastPortalFeature(this);
        this.pastPortal.init();

        this.personalLootFeature = new PersonalLootFeature(this, pastPortal);
        this.quietVillagersFeature = new QuietVillagersFeature(this, pastPortal);
        this.woodcutterFeature = new WoodcutterFeature(this);
        this.woodcutterFeature.registerRecipes();
        this.dimensionLock = new DimensionLockFeature(this);

        getServer().getPluginManager().registerEvents(debugStickFeature, this);
        getServer().getPluginManager().registerEvents(lightBlockFeature, this);
        getServer().getPluginManager().registerEvents(treeCapitatorFeature, this);
        getServer().getPluginManager().registerEvents(graveGuardFeature, this);
        getServer().getPluginManager().registerEvents(joinProtectionFeature, this);
        getServer().getPluginManager().registerEvents(autoRestartFeature, this);
        getServer().getPluginManager().registerEvents(personalLootFeature, this);
        getServer().getPluginManager().registerEvents(quietVillagersFeature, this);
        getServer().getPluginManager().registerEvents(woodcutterFeature, this);
        getServer().getPluginManager().registerEvents(new InvisibleFramesFeature(), this);
        getServer().getPluginManager().registerEvents(new CropHarvestFeature(coreProtect), this);
        getServer().getPluginManager().registerEvents(pastPortal, this);
        getServer().getPluginManager().registerEvents(dimensionLock, this);

        this.lightBlockFeature.start();
        this.treeCapitatorFeature.start();
        this.graveGuardFeature.start();
        this.autoRestartFeature.start();
        this.dimensionLock.start();

        this.blueMapSkinSync = new BlueMapSkinSyncFeature(this);
        this.blueMapSkinSync.start();

        this.skinBridge = new SkinBridgeServer(this, blueMapSkinSync);
        this.skinBridge.start();

        this.encounterFeature = new PlayerEncounterFeature(this);
        getServer().getPluginManager().registerEvents(encounterFeature, this);
        this.encounterFeature.start();

        this.bioBubbleFeature = new PlayerBioBubbleFeature(this);
        getServer().getPluginManager().registerEvents(bioBubbleFeature, this);

        if (getCommand("skinweb") != null) {
            getCommand("skinweb").setExecutor(this);
        }
        if (getCommand("brimstick") != null) {
            getCommand("brimstick").setExecutor(this);
        }
        if (getCommand("brimlight") != null) {
            getCommand("brimlight").setExecutor(this);
        }
        PluginCommand pastCmd = getCommand("past");
        if (pastCmd != null) {
            pastCmd.setExecutor(pastPortal);
            pastCmd.setTabCompleter(pastPortal);
        }
        PluginCommand dimLockCmd = getCommand("dimlock");
        if (dimLockCmd != null) {
            dimLockCmd.setExecutor(dimensionLock);
            dimLockCmd.setTabCompleter(dimensionLock);
        }
        PluginCommand restartCmd = getCommand("brimrestart");
        if (restartCmd != null) {
            restartCmd.setExecutor(autoRestartFeature);
            restartCmd.setTabCompleter(autoRestartFeature);
        }
        PluginCommand delayCmd = getCommand("delay");
        if (delayCmd != null) {
            delayCmd.setExecutor(autoRestartFeature);
            delayCmd.setTabCompleter(autoRestartFeature);
        }
        PluginCommand readyCmd = getCommand("ready");
        if (readyCmd != null) {
            readyCmd.setExecutor(autoRestartFeature);
            readyCmd.setTabCompleter(autoRestartFeature);
        }

        getLogger().info("BrimVanillaPlus успешно запущен (Палочка отладки + CoreProtect, Невидимый свет, Умный TreeCapitator, Личный лут данжей, Тихие торговцы, Деревообработка в камнерезе, Невидимые рамки, Грядные овощи, SkinBridge + BlueMap-скины, Альбом встреч, Био-баблы FlectonePulse, Портал в прошлое S1, DimensionLock).");
    }

    @Override
    public void onDisable() {
        if (personalLootFeature != null) {
            personalLootFeature.stop();
        }
        if (quietVillagersFeature != null) {
            quietVillagersFeature.stop();
        }
        if (treeCapitatorFeature != null) {
            treeCapitatorFeature.stop();
        }
        if (graveGuardFeature != null) {
            graveGuardFeature.stop();
        }
        if (joinProtectionFeature != null) {
            joinProtectionFeature.stop();
        }
        if (autoRestartFeature != null) {
            autoRestartFeature.stop();
        }
        if (lightBlockFeature != null) {
            lightBlockFeature.stop();
        }
        if (dimensionLock != null) {
            dimensionLock.stop();
        }
        if (pastPortal != null) {
            pastPortal.shutdown();
        }
        if (bioBubbleFeature != null) {
            bioBubbleFeature.stop();
        }
        if (encounterFeature != null) {
            encounterFeature.stop();
        }
        if (skinBridge != null) {
            skinBridge.stop();
        }
        if (blueMapSkinSync != null) {
            blueMapSkinSync.stop();
        }
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Эту команду может использовать только игрок.");
            return true;
        }
        if (command.getName().equalsIgnoreCase("brimstick")) {
            if (!player.hasPermission("brimvanillaplus.admin")) {
                player.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
                return true;
            }
            player.getInventory().addItem(debugStickFeature.createStickItem());
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <green>Выдана палочка отладки выживания.</green>"));
            return true;
        }
        if (command.getName().equalsIgnoreCase("brimlight")) {
            if (!player.hasPermission("brimvanillaplus.admin")) {
                player.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
                return true;
            }
            int amount = 1;
            if (args.length >= 1) {
                try {
                    amount = Math.clamp(Integer.parseInt(args[0]), 1, 64);
                } catch (NumberFormatException ignored) {
                    amount = 1;
                }
            }
            player.getInventory().addItem(lightBlockFeature.createLightItem(amount));
            player.sendMessage(MM.deserialize("<gold>[BrimWorld]</gold> <green>Выдан невидимый свет x" + amount + ".</green>"));
            return true;
        }
        if (command.getName().equalsIgnoreCase("skinweb")) {
            if (!player.hasPermission("brimvanillaplus.skinweb")) {
                player.sendMessage(MM.deserialize("<red>Недостаточно прав.</red>"));
                return true;
            }
            String code = skinBridge.issueCode(player);
            String url = skinBridge.getPublicUrl() + "/?code=" + code;
            player.sendMessage(MM.deserialize(
                "\n<gold><bold>✦ BrimWorld — Смена скина на сайте ✦</bold></gold>\n"
                + "<gray>Код авторизации (действует 10 мин): </gray>"
                + "<click:copy_to_clipboard:'" + code + "'><hover:show_text:'<yellow>Нажмите, чтобы скопировать код</yellow>'><aqua><bold>" + code + "</bold></aqua></hover></click>\n"
                + "<gray>Быстрый вход: </gray>"
                + "<click:open_url:'" + url + "'><hover:show_text:'<green>Открыть сайт смены скинов</green>'><underlined><yellow>" + url + "</yellow></underlined></hover></click>\n"
            ));
            return true;
        }
        return false;
    }
}

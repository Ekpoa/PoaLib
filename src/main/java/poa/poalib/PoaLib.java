package poa.poalib;

import lombok.Getter;
import net.luckperms.api.LuckPerms;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.permission.Permission;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import poa.poalib.commands.ReloadPoaLibCommand;
import poa.poalib.commands.TestCommand;
import poa.poalib.packetutil.persistentfakeblock.PersistentFakeBlockEvents;
import poa.poalib.placeholders.ActualPlaceholder;
import poa.poalib.worldguard.WorldGuardMain;
import poa.poalib.worldguard.events.PlayerMoveListener;
import poa.poalib.wurstsupport.*;
import poa.poalib.PoaItemEditorSupport.PoaItemEditorSupport;
import java.util.List;

import java.util.logging.Level;

@Getter
public final class PoaLib extends JavaPlugin {

    public static PoaLib LIB_INSTANCE;

    public static LuckPerms lpAPI;
    public static Economy economy;
    public static Permission perms;
    private static boolean worldGuardReady;

    private PoaItemEditorSupport poaItemEditorSupport;
    private SpectatorHeads spectatorHeads;
    private NoClipManager noClipManager;
    private PoaJumpManager poaJumpManager;
    private PoaReachManager poaReachManager;
    private PoaAttackManager poaAttackManager;
    private PoaInvManager poaInvManager;
    private PoaInvAuditLog poaInvAuditLog;
    private PoaConsoleManager poaConsoleManager;

    private PoaEnchantManager poaEnchantManager;
    private PoaGamemodeManager poaGamemodeManager;
    private PoaGiveManager poaGiveManager;
    private PoaThruManager poaThruManager;

    private PoaDupeManager poaDupeManager;
    private PoaStatisticManager poaStatisticManager;
    private PoaSummonManager poaSummonManager;
    private PoaVillagerConvertManager poaVillagerConvertManager;

    @Override
    public void onEnable() {
        LIB_INSTANCE = this;
        saveDefaultConfig();
        if (!getConfig().contains(PoaItemEditorSupport.CONFIG_KEY, true)) {
            getConfig().set(PoaItemEditorSupport.CONFIG_KEY, List.of());
            saveConfig();
        }

        setupEconomy();
        setupPermissions();
        setupLuckPerms();

        PluginManager pm = getServer().getPluginManager();
        pm.registerEvents(new PersistentFakeBlockEvents(), this);

        setupWorldGuard(pm);
        registerPlaceholderExpansion();
        registerCommands();

        isLoaded();



        noClipManager = new NoClipManager();
        poaJumpManager = new PoaJumpManager();
        poaAttackManager = new PoaAttackManager();
        poaReachManager = new PoaReachManager(this);
        poaInvAuditLog = new PoaInvAuditLog(this);
        poaInvManager = new PoaInvManager(poaInvAuditLog);
        poaConsoleManager = new PoaConsoleManager();

        poaEnchantManager = new PoaEnchantManager();
        poaGamemodeManager = new PoaGamemodeManager();
        poaGiveManager = new PoaGiveManager();
        poaThruManager = new PoaThruManager();

        poaDupeManager = new PoaDupeManager();
        poaStatisticManager = new PoaStatisticManager();
        poaSummonManager = new PoaSummonManager();

        poaVillagerConvertManager = new PoaVillagerConvertManager();

        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                NoClipManager.CHANNEL,
                noClipManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaJumpManager.CHANNEL,
                poaJumpManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaReachManager.CHANNEL,
                poaReachManager
        );

        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaAttackManager.CHANNEL,
                poaAttackManager
        );

        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaInvManager.CHANNEL,
                poaInvManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaConsoleManager.CHANNEL,
                poaConsoleManager
        );

        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaEnchantManager.CHANNEL,
                poaEnchantManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaGamemodeManager.CHANNEL,
                poaGamemodeManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaGiveManager.CHANNEL,
                poaGiveManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaThruManager.CHANNEL,
                poaThruManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaSummonManager.CHANNEL,
                poaSummonManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaStatisticManager.CHANNEL,
                poaStatisticManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaDupeManager.CHANNEL,
                poaDupeManager
        );
        getServer().getMessenger().registerIncomingPluginChannel(
                this,
                PoaVillagerConvertManager.CHANNEL,
                poaVillagerConvertManager
        );


        getServer().getPluginManager().registerEvents(noClipManager, this);
        getServer().getPluginManager().registerEvents(poaReachManager, this);
        pm.registerEvents(poaInvManager, this);
        pm.registerEvents(poaInvAuditLog, this);

        poaItemEditorSupport = new PoaItemEditorSupport(this);
        poaItemEditorSupport.enable();
        spectatorHeads = new SpectatorHeads(this);

    }

    public static void isLoaded() {
        LIB_INSTANCE.getLogger().log(Level.INFO, "PoaLib Loaded");
    }

    public static boolean hasLuckPerms() {
        return lpAPI != null;
    }

    public static boolean hasVaultEconomy() {
        return economy != null;
    }

    public static boolean hasVaultPermissions() {
        return perms != null;
    }

    public static boolean hasWorldGuard() {
        return worldGuardReady && isPluginEnabled("WorldGuard");
    }

    public static boolean hasPlaceholderAPI() {
        return isPluginEnabled("PlaceholderAPI");
    }

    public static boolean hasEconomyShopGUI() {
        return isPluginEnabled("EconomyShopGUI") || isPluginEnabled("EconomyShopGUI-Premium");
    }

    public static boolean isPluginEnabled(String pluginName) {
        if (LIB_INSTANCE == null || pluginName == null) {
            return false;
        }

        Plugin plugin = LIB_INSTANCE.getServer().getPluginManager().getPlugin(pluginName);
        return plugin != null && plugin.isEnabled();
    }

    private boolean setupEconomy() {
        if (!isPluginEnabled("Vault")) {
            getLogger().log(Level.INFO, "Vault not found. Economy support disabled.");
            return false;
        }

        try {
            RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
            if (rsp == null) {
                getLogger().log(Level.INFO, "Vault found, but no economy provider was registered. Economy support disabled.");
                return false;
            }

            economy = rsp.getProvider();
            return economy != null;
        } catch (Exception | LinkageError e) {
            economy = null;
            getLogger().log(Level.WARNING, "Vault economy hook failed. Economy support disabled.", e);
            return false;
        }
    }

    private boolean setupPermissions() {
        if (!isPluginEnabled("Vault")) {
            getLogger().log(Level.INFO, "Vault not found. Vault permission support disabled.");
            return false;
        }

        try {
            RegisteredServiceProvider<Permission> rsp = getServer().getServicesManager().getRegistration(Permission.class);
            if (rsp == null) {
                getLogger().log(Level.INFO, "Vault found, but no permission provider was registered. Vault permission support disabled.");
                return false;
            }

            perms = rsp.getProvider();
            return perms != null;
        } catch (Exception | LinkageError e) {
            perms = null;
            getLogger().log(Level.WARNING, "Vault permission hook failed. Vault permission support disabled.", e);
            return false;
        }
    }

    private boolean setupLuckPerms() {
        if (!isPluginEnabled("LuckPerms")) {
            getLogger().log(Level.INFO, "LuckPerms not found. LuckPerms support disabled.");
            return false;
        }

        try {
            RegisteredServiceProvider<LuckPerms> provider = Bukkit.getServicesManager().getRegistration(LuckPerms.class);
            if (provider == null) {
                getLogger().log(Level.INFO, "LuckPerms found, but no service provider was registered. LuckPerms support disabled.");
                return false;
            }

            lpAPI = provider.getProvider();
            return lpAPI != null;
        } catch (Exception | LinkageError e) {
            lpAPI = null;
            getLogger().log(Level.WARNING, "LuckPerms hook failed. LuckPerms support disabled.", e);
            return false;
        }
    }

    private void setupWorldGuard(PluginManager pm) {
        if (!isPluginEnabled("WorldGuard")) {
            getLogger().log(Level.INFO, "WorldGuard not found. WorldGuard support disabled.");
            return;
        }

        try {
            WorldGuardMain.worldGuardVarSetup();
            worldGuardReady = true;
            pm.registerEvents(new PlayerMoveListener(), this);
        } catch (Exception | LinkageError e) {
            worldGuardReady = false;
            getLogger().log(Level.WARNING, "WorldGuard hook failed. WorldGuard support disabled.", e);
        }
    }

    private void registerPlaceholderExpansion() {
        if (!isPluginEnabled("PlaceholderAPI")) {
            getLogger().log(Level.INFO, "PlaceholderAPI not found. Placeholder expansion support disabled.");
            return;
        }

        try {
            new ActualPlaceholder().register();
        } catch (Exception | LinkageError e) {
            getLogger().log(Level.WARNING, "PlaceholderAPI expansion registration failed.", e);
        }
    }

    private void registerCommands() {
        PluginCommand command = getCommand("poalibtestcommand");
        if (command != null) {
            command.setExecutor(new TestCommand());
        }

        PluginCommand reloadCommand = getCommand("reloadpoalib");
        if (reloadCommand != null) {
            reloadCommand.setExecutor(new ReloadPoaLibCommand(this));
        }
    }

    @Override
    public void onDisable() {
        if (poaItemEditorSupport != null) poaItemEditorSupport.disable();
        if (spectatorHeads != null) spectatorHeads.disable();

        getServer().getMessenger().unregisterIncomingPluginChannel(this, NoClipManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaJumpManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaReachManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaAttackManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaInvManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaConsoleManager.CHANNEL);

        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaEnchantManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaGamemodeManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaGiveManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaThruManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaDupeManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaStatisticManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaSummonManager.CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, PoaVillagerConvertManager.CHANNEL);

        if (poaInvAuditLog != null)
            poaInvAuditLog.shutdown();

        if (noClipManager != null)
            noClipManager.clear();

        if (poaReachManager != null)
            poaReachManager.clear();
    }
}

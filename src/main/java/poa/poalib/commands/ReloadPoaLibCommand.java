package poa.poalib.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.NotNull;
import poa.poalib.PoaLib;
import poa.poalib.PoaItemEditorSupport.PoaItemEditorSupport;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;

public final class ReloadPoaLibCommand implements CommandExecutor {

    private static final String WURST_SUPPORT_KEY = "PoaWurstSupport";

    private final PoaLib plugin;

    public ReloadPoaLibCommand(PoaLib plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length != 0) {
            return false;
        }

        YamlConfiguration diskConfig = new YamlConfiguration();
        try {
            diskConfig.load(new File(plugin.getDataFolder(), "config.yml"));
        } catch (IOException | InvalidConfigurationException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not reload the support UUID lists.", exception);
            sender.sendMessage("Could not reload support UUID lists. Check the server log for details.");
            return true;
        }

        if (!diskConfig.isList(WURST_SUPPORT_KEY)) {
            sender.sendMessage("PoaWurstSupport must be a YAML list in config.yml. Use [] to clear it.");
            return true;
        }

        String editorKey = PoaItemEditorSupport.CONFIG_KEY;
        if (diskConfig.contains(editorKey) && !diskConfig.isList(editorKey)) {
            sender.sendMessage(editorKey + " must be a YAML list in config.yml. Use [] to clear it.");
            return true;
        }

        plugin.getConfig().set(editorKey, diskConfig.getStringList(editorKey));
        plugin.getConfig().set(WURST_SUPPORT_KEY, diskConfig.getStringList(WURST_SUPPORT_KEY));
        sender.sendMessage("Reloaded PoaWurstSupport and PoaItemEditorSupport UUID lists.");
        return true;
    }
}

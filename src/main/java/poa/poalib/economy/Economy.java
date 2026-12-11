package poa.poalib.economy;

import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import poa.poalib.PoaLib;

import java.util.OptionalDouble;

public class Economy {

    private static net.milkbowl.vault.economy.Economy requireEconomy() {
        if (PoaLib.economy == null) {
            throw new IllegalStateException("Vault economy is not available.");
        }

        return PoaLib.economy;
    }

    public static boolean isAvailable() {
        return PoaLib.isPluginEnabled("Vault") && PoaLib.economy != null;
    }

    public static double getBalance(OfflinePlayer player) {
        return requireEconomy().getBalance(player);
    }

    public static void setBalance(OfflinePlayer player, double balance) {
        net.milkbowl.vault.economy.Economy economy = requireEconomy();
        economy.withdrawPlayer(player, getBalance(player));
        economy.depositPlayer(player, balance);
    }

    public static void depositPlayer(OfflinePlayer player, double balance) {
        requireEconomy().depositPlayer(player, balance);
    }

    public static void withdrawPlayer(OfflinePlayer player, double balance) {
        requireEconomy().withdrawPlayer(player, balance);
    }

    public static OptionalDouble withdrawPlayerChecked(OfflinePlayer player, double amount) {
        final EconomyResponse response = requireEconomy().withdrawPlayer(player, amount);
        if (response == null || !response.transactionSuccess())
            return OptionalDouble.empty();

        return OptionalDouble.of(response.amount);
    }

    public static boolean depositPlayerChecked(OfflinePlayer player, double amount) {
        final EconomyResponse response = requireEconomy().depositPlayer(player, amount);
        return response != null && response.transactionSuccess();
    }

    public static boolean hasAccount(OfflinePlayer player) {
        return requireEconomy().hasAccount(player);
    }
}

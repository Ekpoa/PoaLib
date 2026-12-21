package poa.poalib.PoaItemEditorSupport;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Plan the entire grant against the same inventory before changing a single slot. */
final class BatchInventory {
    private BatchInventory() {}

    static void give(ServerPlayer player, List<ItemStack> items) {
        if (player.containerMenu != player.inventoryMenu)
            throw new IllegalStateException("Close the other inventory first");
        if (items.isEmpty() || items.size() > 4)
            throw new IllegalArgumentException("Choose between one and four items");
        Map<Integer, ItemStack> changes = new LinkedHashMap<>();
        for (ItemStack item : items) {
            if (item.isEmpty()) throw new IllegalArgumentException("Cannot give an empty item");
            ItemStack.validateStrict(item).getOrThrow();
            if (!item.isItemEnabled(player.level().enabledFeatures()))
                throw new IllegalArgumentException("An item is disabled in this world");
            int remaining = item.getCount();
            for (int pass = 0; pass < 2 && remaining > 0; pass++) {
                for (int slot = 9; slot <= 44 && remaining > 0; slot++) {
                    ItemStack current = changes.getOrDefault(slot,
                            player.inventoryMenu.getSlot(slot).getItem());
                    boolean empty = current.isEmpty();
                    if (pass == 0 && (empty || !ItemStack.isSameItemSameComponents(current, item)))
                        continue;
                    if (pass == 1 && !empty) continue;
                    int count = empty ? 0 : current.getCount();
                    int add = Math.min(remaining, item.getMaxStackSize() - count);
                    if (add > 0) {
                        changes.put(slot, item.copyWithCount(count + add));
                        remaining -= add;
                    }
                }
            }
            if (remaining != 0)
                throw new IllegalStateException("Not enough inventory space for the entire armor set. Nothing was given.");
        }
        Map<Integer, ItemStack> previous = new LinkedHashMap<>();
        changes.keySet().forEach(slot ->
                previous.put(slot, player.inventoryMenu.getSlot(slot).getItem().copy()));
        try {
            changes.forEach((slot, stack) -> player.inventoryMenu.getSlot(slot).set(stack.copy()));
            player.getInventory().setChanged();
            player.inventoryMenu.broadcastChanges();
        } catch (RuntimeException error) {
            previous.forEach((slot, stack) -> player.inventoryMenu.getSlot(slot).set(stack));
            player.getInventory().setChanged();
            player.inventoryMenu.broadcastChanges();
            throw error;
        }
    }
}

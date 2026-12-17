package poa.poalib.wurstsupport.holders;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Equippable;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

public final class PlayerInvHolder implements InventoryHolder {

    private static final int STORAGE_SIZE = 36;
    private static final int MENU_SIZE = 45;
    private static final EquipmentSlot[] EQUIPMENT = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
            EquipmentSlot.FEET, EquipmentSlot.OFF_HAND
    };
    private static final int USED_SLOTS = STORAGE_SIZE + EQUIPMENT.length;

    private final Player viewer;
    private final Player target;
    private final PlayerInventory targetInventory;
    private final Inventory menu;

    public PlayerInvHolder(Player viewer, Player target) {
        this.viewer = viewer;
        this.target = target;
        this.targetInventory = target.getInventory();
        this.menu = Bukkit.createInventory(this, MENU_SIZE, Component.text(target.getName() + "'s Inventory"));
        refresh();
    }

    @Override
    public @NotNull Inventory getInventory() {
        return menu;
    }

    public void startRefreshing(Plugin plugin) {
        new BukkitRunnable() {
            @Override
            public void run() {
                if (!isViewing()) {
                    cancel();
                    return;
                }

                if (!isTargetAvailable()) {
                    cancel();
                    viewer.closeInventory();
                    return;
                }

                refresh();
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    public boolean handlesClick(InventoryClickEvent event) {
        int rawSlot = event.getRawSlot();
        return isTopSlot(rawSlot)
                || event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY
                || event.getAction() == InventoryAction.COLLECT_TO_CURSOR;
    }

    public boolean handleClick(InventoryClickEvent event) {
        event.setCancelled(true);

        int rawSlot = event.getRawSlot();
        if (!canEdit(event.getWhoClicked()) || (isTopSlot(rawSlot) && rawSlot >= USED_SLOTS)
                || !confirmDisplayedItems()) {
            return false;
        }

        ItemStack slotItem = emptyAsNull(event.getCurrentItem());
        ItemStack cursor = emptyAsNull(event.getCursor());

        boolean changed = switch (event.getAction()) {
            case MOVE_TO_OTHER_INVENTORY -> moveBetweenInventories(event, slotItem);
            case COLLECT_TO_CURSOR -> collectToCursor(event.getView(), cursor);
            case PICKUP_ALL, PICKUP_SOME, PICKUP_HALF, PICKUP_ONE ->
                    takeToCursor(event, slotItem, cursor);
            case PLACE_ALL, PLACE_SOME, PLACE_ONE -> placeFromCursor(event, slotItem, cursor);
            case SWAP_WITH_CURSOR -> exchangeWithCursor(event, slotItem, cursor);
            case HOTBAR_SWAP -> exchangeWithHotbar(event, slotItem);
            case CLONE_STACK -> cloneToCursor(event, slotItem, cursor);
            default -> false;
        };

        if (changed) {
            viewer.updateInventory();
        }

        return changed;
    }

    public boolean touchesTarget(InventoryDragEvent event) {
        return event.getRawSlots().stream().anyMatch(PlayerInvHolder::isTopSlot);
    }

    public boolean canApplyDrag(InventoryDragEvent event) {
        return canEdit(event.getWhoClicked()) && confirmDisplayedItems()
                && event.getNewItems().entrySet().stream()
                .filter(entry -> isTopSlot(entry.getKey()))
                .allMatch(entry -> entry.getKey() < USED_SLOTS && fits(entry.getKey(), entry.getValue()));
    }

    public void applyDrag(InventoryDragEvent event) {
        // Bukkit applies the same items to the displayed slots and updates the cursor after the event.
        event.getNewItems().forEach((rawSlot, item) -> {
            if (isTopSlot(rawSlot)) {
                writeTarget(rawSlot, item);
            }
        });
    }

    public static EquipmentSlot equipmentSlot(int rawSlot) {
        return rawSlot >= STORAGE_SIZE && rawSlot < USED_SLOTS ? EQUIPMENT[rawSlot - STORAGE_SIZE] : null;
    }

    private boolean isViewing() {
        return viewer.isOnline() && viewer.getOpenInventory().getTopInventory().getHolder(false) == this;
    }

    private boolean isTargetAvailable() {
        return target.isOnline() && target.isValid() && !target.isDead();
    }

    private boolean canEdit(HumanEntity actor) {
        return actor.getUniqueId().equals(viewer.getUniqueId()) && isViewing()
                && isTargetAvailable() && viewer.getGameMode() != GameMode.SPECTATOR;
    }

    private boolean confirmDisplayedItems() {
        for (int slot = 0; slot < USED_SLOTS; slot++) {
            if (!Objects.equals(readTarget(slot), emptyAsNull(menu.getItem(slot)))) {
                refresh();
                return false;
            }
        }

        return true;
    }

    private void refresh() {
        for (int slot = 0; slot < USED_SLOTS; slot++) {
            ItemStack item = readTarget(slot);
            if (!Objects.equals(item, emptyAsNull(menu.getItem(slot)))) {
                menu.setItem(slot, item == null ? null : item.clone());
            }
        }
    }

    private ItemStack readTarget(int rawSlot) {
        EquipmentSlot equipment = equipmentSlot(rawSlot);
        return emptyAsNull(equipment == null ? targetInventory.getItem(rawSlot) : targetInventory.getItem(equipment));
    }

    private void writeTarget(int rawSlot, ItemStack item) {
        EquipmentSlot equipment = equipmentSlot(rawSlot);
        ItemStack copy = item == null ? null : item.clone();

        if (equipment == null) {
            targetInventory.setItem(rawSlot, copy);
        } else {
            targetInventory.setItem(equipment, copy);
        }
    }

    private void setSlot(int rawSlot, ItemStack item) {
        writeTarget(rawSlot, item);
        menu.setItem(rawSlot, item == null ? null : item.clone());
    }

    private boolean takeToCursor(InventoryClickEvent event, ItemStack item, ItemStack cursor) {
        if (item == null || (cursor != null && !cursor.isSimilar(item))) {
            return false;
        }

        int cursorAmount = amount(cursor);
        int requested = switch (event.getAction()) {
            case PICKUP_HALF -> (item.getAmount() + 1) / 2;
            case PICKUP_ONE -> 1;
            default -> item.getAmount();
        };
        int pickedUp = Math.min(requested, item.getMaxStackSize() - cursorAmount);
        if (pickedUp <= 0) {
            return false;
        }

        setSlot(event.getRawSlot(), withAmount(item, item.getAmount() - pickedUp));
        event.getView().setCursor(item.asQuantity(cursorAmount + pickedUp));
        return true;
    }

    private boolean placeFromCursor(InventoryClickEvent event, ItemStack item, ItemStack cursor) {
        if (cursor == null || (item != null && !item.isSimilar(cursor))) {
            return false;
        }

        int rawSlot = event.getRawSlot();
        int slotAmount = amount(item);
        int requested = event.getAction() == InventoryAction.PLACE_ONE ? 1 : cursor.getAmount();
        int placed = Math.min(requested, slotLimit(rawSlot, cursor) - slotAmount);
        if (placed <= 0) {
            return false;
        }

        setSlot(rawSlot, cursor.asQuantity(slotAmount + placed));
        event.getView().setCursor(withAmount(cursor, cursor.getAmount() - placed));
        return true;
    }

    private boolean exchangeWithCursor(InventoryClickEvent event, ItemStack item, ItemStack cursor) {
        if (!fits(event.getRawSlot(), cursor)) {
            return false;
        }

        setSlot(event.getRawSlot(), cursor);
        event.getView().setCursor(item == null ? null : item.clone());
        return true;
    }

    private boolean exchangeWithHotbar(InventoryClickEvent event, ItemStack item) {
        PlayerInventory viewerInventory = viewer.getInventory();
        int hotbarSlot = event.getHotbarButton();
        boolean offhand = event.getClick() == ClickType.SWAP_OFFHAND;
        if (!offhand && hotbarSlot < 0) {
            return false;
        }

        ItemStack replacement = emptyAsNull(offhand
                ? viewerInventory.getItemInOffHand() : viewerInventory.getItem(hotbarSlot));
        if (!fits(event.getRawSlot(), replacement)) {
            return false;
        }

        ItemStack outgoing = item == null ? null : item.clone();
        setSlot(event.getRawSlot(), replacement);
        if (offhand) {
            viewerInventory.setItemInOffHand(outgoing);
        } else {
            viewerInventory.setItem(hotbarSlot, outgoing);
        }

        return true;
    }

    private boolean cloneToCursor(InventoryClickEvent event, ItemStack item, ItemStack cursor) {
        if (viewer.getGameMode() != GameMode.CREATIVE || item == null || cursor != null) {
            return false;
        }

        event.getView().setCursor(item.asQuantity(item.getMaxStackSize()));
        return true;
    }

    private boolean moveBetweenInventories(InventoryClickEvent event, ItemStack item) {
        if (item == null) {
            return false;
        }

        int rawSlot = event.getRawSlot();
        boolean fromTarget = isTopSlot(rawSlot);
        PlayerInventory destination = fromTarget ? viewer.getInventory() : targetInventory;
        int remaining = moveToStorage(destination, item);
        if (remaining == item.getAmount()) {
            return false;
        }

        ItemStack remainder = withAmount(item, remaining);
        if (fromTarget) {
            setSlot(rawSlot, remainder);
        } else {
            event.getView().setItem(rawSlot, remainder);
            refresh();
        }

        return true;
    }

    private static int moveToStorage(PlayerInventory destination, ItemStack item) {
        int remaining = item.getAmount();
        int limit = Math.min(item.getMaxStackSize(), destination.getMaxStackSize());

        // Fill matching stacks before using empty storage slots.
        for (boolean emptySlots : new boolean[]{false, true}) {
            for (int slot = 0; slot < STORAGE_SIZE && remaining > 0; slot++) {
                ItemStack existing = emptyAsNull(destination.getItem(slot));
                if (emptySlots ? existing != null : existing == null || !existing.isSimilar(item)) {
                    continue;
                }

                int added = Math.min(remaining, limit - amount(existing));
                if (added > 0) {
                    destination.setItem(slot, item.asQuantity(amount(existing) + added));
                    remaining -= added;
                }
            }
        }

        return remaining;
    }

    private boolean collectToCursor(InventoryView view, ItemStack cursor) {
        if (cursor == null) {
            return false;
        }

        int total = cursor.getAmount();
        for (boolean includeFullStacks : new boolean[]{false, true}) {
            for (int slot = 0; slot < MENU_SIZE + STORAGE_SIZE && total < cursor.getMaxStackSize(); slot++) {
                ItemStack item = emptyAsNull(view.getItem(slot));
                if (item == null || !item.isSimilar(cursor)
                        || (!includeFullStacks && item.getAmount() >= item.getMaxStackSize())) {
                    continue;
                }

                int taken = Math.min(item.getAmount(), cursor.getMaxStackSize() - total);
                ItemStack remainder = withAmount(item, item.getAmount() - taken);
                if (isTopSlot(slot)) {
                    if (slot >= USED_SLOTS) {
                        continue;
                    }
                    setSlot(slot, remainder);
                } else {
                    view.setItem(slot, remainder);
                }

                total += taken;
            }
        }

        if (total == cursor.getAmount()) {
            return false;
        }

        view.setCursor(cursor.asQuantity(total));
        return true;
    }

    private boolean fits(int slot, ItemStack item) {
        return item == null || item.getAmount() <= slotLimit(slot, item);
    }

    private int slotLimit(int slot, ItemStack item) {
        EquipmentSlot equipment = equipmentSlot(slot);
        if (equipment == null || equipment == EquipmentSlot.OFF_HAND) {
            return Math.min(item.getMaxStackSize(), targetInventory.getMaxStackSize());
        }

        Equippable equippable = item.getData(DataComponentTypes.EQUIPPABLE);
        return equippable != null && equippable.slot() == equipment ? 1 : 0;
    }

    private static boolean isTopSlot(int rawSlot) {
        return rawSlot >= 0 && rawSlot < MENU_SIZE;
    }

    private static ItemStack emptyAsNull(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0 ? null : item;
    }

    private static ItemStack withAmount(ItemStack item, int amount) {
        return amount <= 0 ? null : item.asQuantity(amount);
    }

    private static int amount(ItemStack item) {
        return item == null ? 0 : item.getAmount();
    }
}

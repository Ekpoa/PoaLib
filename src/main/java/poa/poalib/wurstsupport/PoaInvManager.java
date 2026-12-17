package poa.poalib.wurstsupport;

import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.util.BlockIterator;
import org.jetbrains.annotations.NotNull;
import poa.poalib.PoaLib;
import poa.poalib.wurstsupport.holders.EntityInvHolder;
import poa.poalib.wurstsupport.holders.ItemFrameInvHolder;
import poa.poalib.wurstsupport.holders.PlayerInvHolder;

public class PoaInvManager implements PluginMessageListener, Listener {

    public static final String CHANNEL = "poa:inv";

    private final PoaInvAuditLog auditLog;

    public PoaInvManager(PoaInvAuditLog auditLog) {
        this.auditLog = auditLog;
    }

    @Override
    public void onPluginMessageReceived(@NotNull String channel, @NotNull Player player, byte @NotNull [] message) {
        if (!CHANNEL.equals(channel) || !PoaLib.LIB_INSTANCE.getConfig().getStringList("PoaWurstSupport")
                .contains(player.getUniqueId().toString())) {
            return;
        }

        Entity targetEntity = player.getTargetEntity(120, true);
        for (BlockIterator iterator = new BlockIterator(player, 100); iterator.hasNext(); ) {
            Block block = iterator.next();
            if (!block.getType().isAir() && block.getState(false) instanceof Container container) {
                player.openInventory(container.getInventory());
                return;
            }
        }

        if (targetEntity instanceof Player target) {
            if (!target.getUniqueId().equals(player.getUniqueId())
                    && target.isOnline() && target.isValid() && !target.isDead()) {
                PlayerInvHolder holder = new PlayerInvHolder(player, target);
                auditLog.openInventory(player, target, holder.getInventory());
                holder.startRefreshing(PoaLib.LIB_INSTANCE);
            }
        } else if (targetEntity instanceof LivingEntity livingEntity) {
            openEntityInventory(player, livingEntity);
        } else if (targetEntity instanceof ItemFrame frame) {
            Inventory inventory = Bukkit.createInventory(new ItemFrameInvHolder(frame), InventoryType.HOPPER);
            inventory.setItem(2, frame.getItem());
            auditLog.openInventory(player, frame, inventory);
        }
    }

    private void openEntityInventory(Player player, LivingEntity target) {
        EntityEquipment equipment = target.getEquipment();
        if (equipment == null) {
            return;
        }

        Inventory inventory = Bukkit.createInventory(new EntityInvHolder(target), 9);
        inventory.setItem(0, equipment.getHelmet());
        inventory.setItem(1, equipment.getChestplate());
        inventory.setItem(2, equipment.getLeggings());
        inventory.setItem(3, equipment.getBoots());
        inventory.setItem(4, equipment.getItemInMainHand());
        inventory.setItem(5, equipment.getItemInOffHand());

        auditLog.openInventory(player, target, inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void playerInvClick(InventoryClickEvent event) {
        if (event.getInventory().getHolder(false) instanceof PlayerInvHolder holder && holder.handlesClick(event)) {
            auditLog.handlePlayerClick(event, holder);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void validatePlayerInvDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof PlayerInvHolder holder
                && holder.touchesTarget(event) && !holder.canApplyDrag(event)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void playerInvDrag(InventoryDragEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof PlayerInvHolder holder)) {
            return;
        }

        if (!event.isCancelled() && holder.touchesTarget(event)) {
            if (holder.canApplyDrag(event)) {
                holder.applyDrag(event);
            } else {
                event.setCancelled(true);
            }
        }

        auditLog.recordDrag(event);
    }

    @EventHandler
    public void entityInvClick(InventoryClickEvent event) {
        Inventory inventory = event.getInventory();
        if (!(inventory.getHolder(false) instanceof EntityInvHolder holder)) {
            return;
        }

        LivingEntity entity = holder.getEntity();
        EntityEquipment equipment = entity.getEquipment();
        if (!entity.isValid() || equipment == null) {
            return;
        }

        Bukkit.getScheduler().runTaskLater(PoaLib.LIB_INSTANCE, () -> {
            if (!entity.isValid()) {
                return;
            }

            equipment.setHelmet(inventory.getItem(0));
            equipment.setChestplate(inventory.getItem(1));
            equipment.setLeggings(inventory.getItem(2));
            equipment.setBoots(inventory.getItem(3));
            equipment.setItemInMainHand(inventory.getItem(4));
            equipment.setItemInOffHand(inventory.getItem(5));
        }, 1L);
    }

    @EventHandler
    public void frameInvClick(InventoryClickEvent event) {
        Inventory inventory = event.getInventory();
        if (!(inventory.getHolder(false) instanceof ItemFrameInvHolder holder)) {
            return;
        }

        ItemFrame frame = holder.getFrame();
        if (!frame.isValid()) {
            return;
        }

        Bukkit.getScheduler().runTaskLater(PoaLib.LIB_INSTANCE, () -> {
            if (!frame.isValid()) {
                return;
            }

            frame.setItem(inventory.getItem(0));
            frame.setItem(inventory.getItem(1));
            frame.setItem(inventory.getItem(2));
            frame.setItem(inventory.getItem(3));
            frame.setItem(inventory.getItem(4));
        }, 1L);
    }
}

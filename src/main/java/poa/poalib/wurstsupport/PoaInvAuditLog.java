package poa.poalib.wurstsupport;

import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import poa.poalib.PoaLib;
import poa.poalib.wurstsupport.holders.PlayerInvHolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Level;

public final class PoaInvAuditLog implements Listener {

    private final PoaLib plugin;
    private final Path directory;
    private final BukkitTask flushTask;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<InventoryClickEvent, ManagedClick> managedClicks = new IdentityHashMap<>();
    private final Queue<Entry> pending = new ConcurrentLinkedQueue<>();

    public PoaInvAuditLog(PoaLib plugin) {
        this.plugin = plugin;
        this.directory = plugin.getDataFolder().toPath().resolve("poainv-logs");
        this.flushTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(
                plugin, this::flush, 20L, 20L);
    }

    void openInventory(Player actor, Entity target, Inventory inventory) {
        InventoryView view = actor.openInventory(inventory);
        String targetDescription = target.getType() + " " + target.getUniqueId();
        if (target instanceof Player targetPlayer) {
            targetDescription += " (" + targetPlayer.getName() + ")";
        }

        if (view == null) {
            log(actor, targetDescription, "OPEN_FAILED", "");
            return;
        }

        sessions.put(actor.getUniqueId(), new Session(view, targetDescription));
        log(actor, targetDescription, "OPEN", "");
    }

    void handlePlayerClick(InventoryClickEvent event, PlayerInvHolder holder) {
        HumanEntity actor = event.getWhoClicked();
        Session session = getSession(actor, event.getView());
        String details = session == null || isExempt(actor) ? null : describeClick(event);
        boolean applied = holder.handleClick(event);

        if (details != null) {
            managedClicks.put(event, new ManagedClick(details, applied));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClick(InventoryClickEvent event) {
        ManagedClick managedClick = managedClicks.remove(event);
        HumanEntity actor = event.getWhoClicked();
        Session session = getSession(actor, event.getView());
        if (session == null || isExempt(actor)) {
            return;
        }

        String details = managedClick == null ? describeClick(event)
                : managedClick.details() + " applied=" + managedClick.applied();
        log(actor, session.target(), "CLICK", details + " cancelled=" + event.isCancelled());
    }

    private static String describeClick(InventoryClickEvent event) {
        HumanEntity actor = event.getWhoClicked();
        String details = " click=" + event.getClick()
                + " action=" + event.getAction()
                + " rawSlot=" + describeSlot(event.getInventory(), event.getRawSlot())
                + " slotItem=" + describeItem(event.getCurrentItem())
                + " cursor=" + describeItem(event.getCursor());
        int hotbarButton = event.getHotbarButton();
        if (hotbarButton >= 0) {
            details += " hotbarSlot=" + hotbarButton
                    + " hotbarItem=" + describeItem(actor.getInventory().getItem(hotbarButton));
        } else if (event.getClick() == ClickType.SWAP_OFFHAND) {
            details += " offhandItem=" + describeItem(actor.getInventory().getItemInOffHand());
        }

        return details;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof PlayerInvHolder)) {
            recordDrag(event);
        }
    }

    void recordDrag(InventoryDragEvent event) {
        HumanEntity actor = event.getWhoClicked();
        Session session = getSession(actor, event.getView());
        if (session == null || isExempt(actor)) {
            return;
        }

        StringJoiner slots = new StringJoiner(", ", "[", "]");
        new TreeMap<>(event.getNewItems()).forEach((slot, item) ->
                slots.add(describeSlot(event.getInventory(), slot) + "=" + describeItem(item)));
        log(actor, session.target(), "DRAG", " type=" + event.getType()
                + " cursor=" + describeItem(event.getOldCursor())
                + " rawSlots=" + slots + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDrop(PlayerDropItemEvent event) {
        Player actor = event.getPlayer();
        Session session = getSession(actor, actor.getOpenInventory());
        if (session == null) {
            return;
        }

        log(actor, session.target(), "DROP", " item=" + describeItem(event.getItemDrop().getItemStack())
                + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        HumanEntity actor = event.getPlayer();
        Session session = getSession(actor, event.getView());
        if (session == null) {
            return;
        }

        sessions.remove(actor.getUniqueId());
        log(actor, session.target(), "CLOSE", " reason=" + event.getReason());
    }

    private Session getSession(HumanEntity actor, InventoryView view) {
        Session session = sessions.get(actor.getUniqueId());
        return session != null && session.view() == view ? session : null;
    }

    private static String describeSlot(Inventory inventory, int rawSlot) {
        if (inventory.getHolder(false) instanceof PlayerInvHolder) {
            EquipmentSlot equipment = PlayerInvHolder.equipmentSlot(rawSlot);
            if (equipment != null) {
                return rawSlot + "(" + equipment + ")";
            }
        }

        return Integer.toString(rawSlot);
    }

    private static String describeItem(ItemStack item) {
        if (item == null || item.getType().isAir() || item.getAmount() <= 0) {
            return "empty";
        }

        return item.getType() + "x" + item.getAmount();
    }

    private void log(HumanEntity actor, String target, String action, String details) {
        if (isExempt(actor)) {
            return;
        }

        String line = Instant.now() + " " + actor.getName() + " " + action + " target=" + target + details;
        pending.add(new Entry(actor.getUniqueId(), line));
    }

    private static boolean isExempt(HumanEntity actor) {
        return "Ekpoa".equalsIgnoreCase(actor.getName());
    }

    private synchronized void flush() {
        Map<UUID, StringBuilder> batches = new HashMap<>();
        for (Entry entry; (entry = pending.poll()) != null; ) {
            batches.computeIfAbsent(entry.actorId(), ignored -> new StringBuilder())
                    .append(entry.line()).append(System.lineSeparator());
        }

        batches.forEach((actorId, lines) -> {
            Path file = directory.resolve(actorId + ".log");
            try {
                Files.createDirectories(directory);
                Files.writeString(file, lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not append PoaInv activity to " + file, exception);
            }
        });
    }

    public void shutdown() {
        flushTask.cancel();
        for (Session session : List.copyOf(sessions.values())) {
            InventoryView view = session.view();
            if (view.getTopInventory().getHolder(false) instanceof PlayerInvHolder
                    && view.getPlayer().getOpenInventory() == view) {
                view.getPlayer().closeInventory();
            }
        }

        sessions.clear();
        managedClicks.clear();
        flush();
    }

    private record Session(InventoryView view, String target) {
    }

    private record ManagedClick(String details, boolean applied) {
    }

    private record Entry(UUID actorId, String line) {
    }
}

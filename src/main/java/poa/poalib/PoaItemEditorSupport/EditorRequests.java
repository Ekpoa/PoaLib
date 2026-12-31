package poa.poalib.PoaItemEditorSupport;

import com.google.gson.*;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Parse detached requests off-thread, then perform world access only on the server thread. */
final class EditorRequests {
    @FunctionalInterface
    interface Prepared {
        Supplier<JsonElement> execute(Player player);

        default Predicate<Player> replyPermission() { return null; }

        default int framesPerTick() { return LargeMessage.FRAMES_PER_TICK; }
    }

    static Prepared prepare(JsonObject json, FaweWorldEditor worldEditor) {
        String op = json.get("op").getAsString();
        if (op.equals("world_edit")) {
            if (worldEditor == null) throw new IllegalStateException("FastAsyncWorldEdit is required");
            return worldEditor.prepare(json);
        }
        float yaw = json.has("yaw") ? json.get("yaw").getAsFloat() : 0;
        float pitch = json.has("pitch") ? json.get("pitch").getAsFloat() : 0;
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch))
            throw new IllegalArgumentException("Invalid camera angles");
        var view = new DisplayGroup.ViewAngles(yaw, pitch);
        return switch (op) {
            case "hello" -> {
                boolean capabilities = json.has("capabilities") && json.get("capabilities").getAsBoolean();
                yield player -> () -> {
                    if (!capabilities) return new JsonPrimitive(true);
                    var result = new JsonObject();
                    result.addProperty("authorized", true);
                    result.addProperty("armorStand", true);
                    result.addProperty("building", true);
                    result.addProperty("giveBatch", true);
                    result.addProperty("worldEditLocalHistory", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditModelPreviews", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditBoxRotation", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditMagicSelection", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditMagicReplace", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditBlockStates", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditMultiPlace", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditClipboardOptions", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditServerSchematics", worldEditor != null && worldEditor.serverSchematicsAllowed(player));
                    result.addProperty("worldEditBrushOptions", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditOffscreenPaint", worldEditor != null && worldEditor.available());
                    result.addProperty("worldEditTerrainBrushPlans", worldEditor != null && worldEditor.available());
                    return result;
                };
            }
            case "building_action" -> {
                var action = poa.poalib.PoaItemEditorSupport.building.BuildingAction.decode(json);
                yield player -> {
                    var message = poa.poalib.PoaItemEditorSupport.building.BlockTools.execute(
                            ((CraftPlayer) player).getHandle(), action);
                    return () -> new JsonPrimitive(message);
                };
            }
            case "armor_read" -> {
                var id = id(json);
                yield player -> {
                    var state = new ServerArmorStandBackend(player).read(id);
                    return () -> ArmorStandWire.state(state);
                };
            }
            case "armor_draft" -> {
                var position = EditorWire.position(json.get("position"));
                yield player -> {
                    var state = new ServerArmorStandBackend(player).draft(position);
                    return () -> ArmorStandWire.state(state);
                };
            }
            case "armor_patch" -> {
                var id = id(json);
                var patch = ArmorStandWire.patch(json.get("patch"));
                yield player -> armorResult(new ServerArmorStandBackend(player).patch(id, patch));
            }
            case "armor_apply" -> {
                var original = ArmorStandWire.state(json.get("original"));
                var state = Objects.requireNonNull(ArmorStandWire.state(json.get("state")));
                yield player -> armorResult(new ServerArmorStandBackend(player).apply(original, state));
            }
            case "armor_spawn" -> {
                var state = Objects.requireNonNull(ArmorStandWire.state(json.get("state")));
                yield player -> armorResult(new ServerArmorStandBackend(player).spawn(state));
            }
            case "armor_delete" -> {
                var id = id(json);
                yield player -> armorResult(new ServerArmorStandBackend(player).delete(id));
            }
            case "armor_replay" -> {
                var change = ArmorStandWire.change(json.get("change"));
                boolean undo = json.get("undo").getAsBoolean();
                yield player -> {
                    new ServerArmorStandBackend(player).replay(change, undo);
                    return () -> JsonNull.INSTANCE;
                };
            }
            case "read" -> {
                UUID id = id(json);
                yield player -> {
                    DisplayState state = backend(player, view).read(id).join();
                    return () -> EditorWire.state(state);
                };
            }
            case "patch" -> {
                UUID id = id(json);
                CompoundTag fields = fields(json);
                Set<String> removals = new LinkedHashSet<>();
                for (JsonElement element : json.getAsJsonArray("removals")) {
                    String key = element.getAsString();
                    if (!DisplayState.EDITABLE.contains(key))
                        throw new IllegalArgumentException("Unsupported display property");
                    removals.add(key);
                }
                DisplayGroup baseline = EditorWire.group(json.get("baseline"));
                yield player -> result(backend(player, view).patch(id, fields, removals, baseline).join());
            }
            case "restore" -> {
                DisplayState state = state(json);
                boolean recreate = json.get("recreate").getAsBoolean();
                yield player -> result(backend(player, view).restore(state, recreate).join());
            }
            case "create" -> {
                DisplayState.Kind kind = DisplayState.Kind.valueOf(json.get("kind").getAsString());
                var position = EditorWire.position(json.get("position"));
                CompoundTag fields = fields(json);
                yield player -> result(backend(player, view).create(kind, position, fields).join());
            }
            case "delete" -> {
                UUID id = id(json);
                yield player -> result(backend(player, view).delete(id).join());
            }
            case "group" -> {
                UUID id = id(json);
                double range = json.get("range").getAsDouble();
                yield player -> result(backend(player, view).groupNearby(id, range).join());
            }
            case "ungroup" -> {
                UUID id = id(json);
                yield player -> result(backend(player, view).ungroup(id).join());
            }
            case "duplicate" -> {
                DisplayState state = state(json);
                yield player -> result(backend(player, view).duplicate(state).join());
            }
            case "capture" -> {
                DisplayState state = state(json);
                yield player -> {
                    DisplayGroup group = backend(player, view).captureTemplate(state).join();
                    return () -> EditorWire.group(group);
                };
            }
            case "spawn" -> {
                DisplayGroup group = Objects.requireNonNull(EditorWire.group(json.get("group")));
                yield player -> result(backend(player, view).spawnTemplate(group).join());
            }
            case "replay" -> {
                DisplayGroup expected = Objects.requireNonNull(EditorWire.group(json.get("expected")));
                DisplayGroup target = Objects.requireNonNull(EditorWire.group(json.get("target")));
                yield player -> {
                    backend(player, view).replayGroup(expected, target).join();
                    return () -> JsonNull.INSTANCE;
                };
            }
            case "give" -> {
                CompoundTag item = EditorWire.compound(json.get("item").getAsString());
                int amount = json.get("quantity").getAsBigDecimal().intValueExact();
                if (amount < 1 || amount > 1_000_000) throw new IllegalArgumentException("Invalid quantity");
                yield player -> {
                    give(player, item, amount);
                    return () -> new JsonPrimitive("Server gave " + amount + " item(s)");
                };
            }
            case "give_batch" -> {
                JsonArray values = json.getAsJsonArray("items");
                if (values.size() < 1 || values.size() > 4)
                    throw new IllegalArgumentException("Invalid armor set size");
                List<CompoundTag> items = new ArrayList<>();
                for (var value : values) items.add(EditorWire.compound(value.getAsString()));
                yield player -> {
                    var handle = inventoryPlayer(player);
                    BatchInventory.give(handle, items.stream().map(value -> item(handle, value)).toList());
                    return () -> new JsonPrimitive("Server gave the complete armor set");
                };
            }
            case "equip" -> {
                JsonObject slots = json.getAsJsonObject("slots");
                if (slots.size() < 1 || slots.size() > 41) throw new IllegalArgumentException("Invalid inventory slot count");
                Map<Integer, CompoundTag> items = new LinkedHashMap<>();
                for (var entry : slots.entrySet()) {
                    int slot = Integer.parseInt(entry.getKey());
                    if (slot < 5 || slot > 45 || items.containsKey(slot))
                        throw new IllegalArgumentException("Invalid inventory slot");
                    items.put(slot, EditorWire.compound(entry.getValue().getAsString()));
                }
                yield player -> {
                    equip(player, items);
                    return () -> new JsonPrimitive("Server updated " + items.size() + " inventory slot(s)");
                };
            }
            default -> throw new IllegalArgumentException("Unsupported editor operation");
        };
    }

    private static ServerDisplayBackend backend(Player player, DisplayGroup.ViewAngles view) {
        return new ServerDisplayBackend(player, view);
    }

    private static Supplier<JsonElement> armorResult(ServerArmorStandBackend.Change change) {
        return () -> ArmorStandWire.change(change);
    }

    private static Supplier<JsonElement> result(DisplayBackend.Change change) {
        return () -> EditorWire.change(change);
    }

    private static UUID id(JsonObject json) {
        return UUID.fromString(json.get("id").getAsString());
    }

    private static DisplayState state(JsonObject json) {
        return Objects.requireNonNull(EditorWire.state(json.get("state")));
    }

    private static CompoundTag fields(JsonObject json) {
        CompoundTag fields = EditorWire.compound(json.get("fields").getAsString());
        for (String key : fields.keySet())
            if (!DisplayState.EDITABLE.contains(key))
                throw new IllegalArgumentException("Unsupported display field: " + key);
        BlockStateFormat.normalize(fields);
        return fields;
    }

    private static ServerPlayer inventoryPlayer(Player player) {
        ServerPlayer handle = ((CraftPlayer) player).getHandle();
        if (handle.containerMenu != handle.inventoryMenu)
            throw new IllegalArgumentException("Close the other inventory first");
        return handle;
    }

    private static ItemStack item(ServerPlayer player, CompoundTag data) {
        var ops = player.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        ItemStack stack = ItemStack.OPTIONAL_CODEC.parse(ops, data).getOrThrow();
        if (!stack.isEmpty()) {
            ItemStack.validateStrict(stack).getOrThrow();
            if (!stack.isItemEnabled(player.level().enabledFeatures()))
                throw new IllegalArgumentException("Item is disabled in this world");
        }
        return stack;
    }

    private static void equip(Player player, Map<Integer, CompoundTag> items) {
        ServerPlayer handle = inventoryPlayer(player);
        Map<Integer, ItemStack> changes = new LinkedHashMap<>();
        items.forEach((slot, value) -> changes.put(slot, item(handle, value)));
        apply(handle, changes);
    }

    private static void give(Player player, CompoundTag data, int quantity) {
        ServerPlayer handle = inventoryPlayer(player);
        ItemStack stack = item(handle, data);
        if (stack.isEmpty()) throw new IllegalArgumentException("Cannot give an empty item");
        Map<Integer, ItemStack> changes = new LinkedHashMap<>();
        int remaining = quantity;
        for (int pass = 0; pass < 2 && remaining > 0; pass++) {
            for (int slot = 9; slot <= 44 && remaining > 0; slot++) {
                ItemStack current = handle.inventoryMenu.getSlot(slot).getItem();
                boolean empty = current.isEmpty();
                if (pass == 0 && (empty || !ItemStack.isSameItemSameComponents(current, stack))) continue;
                if (pass == 1 && !empty) continue;
                int count = empty ? 0 : current.getCount();
                int add = Math.min(remaining, stack.getMaxStackSize() - count);
                if (add > 0) {
                    changes.put(slot, stack.copyWithCount(count + add));
                    remaining -= add;
                }
            }
        }
        if (remaining != 0) throw new IllegalArgumentException("Not enough inventory space");
        apply(handle, changes);
    }

    private static void apply(ServerPlayer player, Map<Integer, ItemStack> changes) {
        // All destination items and capacity were validated before changing any slot.
        Map<Integer, ItemStack> old = new LinkedHashMap<>();
        changes.forEach((slot, stack) -> old.put(slot, player.inventoryMenu.getSlot(slot).getItem().copy()));
        try {
            changes.forEach((slot, stack) -> player.inventoryMenu.getSlot(slot).set(stack.copy()));
            player.getInventory().setChanged();
            player.inventoryMenu.broadcastChanges();
        } catch (RuntimeException error) {
            old.forEach((slot, stack) -> player.inventoryMenu.getSlot(slot).set(stack));
            player.getInventory().setChanged();
            player.inventoryMenu.broadcastChanges();
            throw error;
        }
    }
}

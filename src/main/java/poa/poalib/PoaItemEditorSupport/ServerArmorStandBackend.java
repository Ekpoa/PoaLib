package poa.poalib.PoaItemEditorSupport;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.craftbukkit.CraftWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/** Server-authoritative armor stand editing. Invoked only on the primary server thread. */
final class ServerArmorStandBackend {
    record Change(ArmorStandState before, ArmorStandState after) {}
    record Patch(Vec3 position, Float yaw, Double scale, ArmorStandState.Joint joint, Vec3 angles) {}

    private static final double MAX_DISTANCE = 256;
    private final Player player;
    private final ServerLevel level;

    ServerArmorStandBackend(Player player) {
        if (!Bukkit.isPrimaryThread() || !player.isOnline() || player.getGameMode() != GameMode.CREATIVE)
            throw new IllegalStateException("Creative mode on the server thread is required");
        this.player = player;
        this.level = ((CraftWorld) player.getWorld()).getHandle();
    }

    private void requireNear(Vec3 position) {
        var location = player.getLocation();
        double dx = location.getX() - position.x, dy = location.getY() - position.y, dz = location.getZ() - position.z;
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)
                || dx * dx + dy * dy + dz * dz > MAX_DISTANCE * MAX_DISTANCE)
            throw new IllegalArgumentException("Armor stand is outside the 256-block edit range");
    }

    private ArmorStand find(ServerLevel level, UUID id) {
        if (!(level.getEntity(id) instanceof ArmorStand stand) || stand.isRemoved())
            throw new IllegalStateException("Armor stand is no longer loaded");
        if (stand.isPassenger() || stand.isVehicle())
            throw new IllegalStateException("Detach passengers before editing this armor stand");
        requireNear(stand.position());
        return stand;
    }

    ArmorStandState read(UUID id) {
        return ArmorStandState.capture(find(level, id));
    }

    ArmorStandState draft(Vec3 position) {
        requirePosition(level, position);
        ArmorStand stand = newStand(level);
        stand.setPos(position.x, position.y, position.z);
        return ArmorStandState.capture(stand);
    }

    Change patch(UUID id, Patch patch) {
        ArmorStand stand = find(level, id);
        ArmorStandState before = patchSnapshot(stand, patch);
        if (patch.position != null) requirePosition(level, patch.position);
        if (patch.yaw != null && !Float.isFinite(patch.yaw)) throw new IllegalArgumentException("Invalid rotation");
        if (patch.scale != null) validateScale(patch.scale);
        if (patch.angles != null) {
            validateAngles(patch.angles);
            if (patch.joint == null || patch.joint == ArmorStandState.Joint.BASE)
                throw new IllegalArgumentException("Invalid joint");
        } else if (patch.joint != null) throw new IllegalArgumentException("Missing joint angles");

        if (patch.position != null) {
            stand.teleportTo(patch.position.x, patch.position.y, patch.position.z);
            stand.setDeltaMovement(Vec3.ZERO);
        }
        if (patch.yaw != null) setYaw(stand, patch.yaw);
        if (patch.scale != null) setScale(stand, patch.scale);
        if (patch.angles != null) Objects.requireNonNull(patch.joint).write(stand, patch.angles);
        return new Change(before, patchSnapshot(stand, patch));
    }

    /** Drag acknowledgements include only the changed transform, never the equipment payload. */
    private ArmorStandState patchSnapshot(ArmorStand stand, Patch patch) {
        var data = new CompoundTag();
        if (patch.position != null) data.put("Pos", DisplayState.positionTag(stand.position()));
        if (patch.yaw != null) data.put("Rotation", ArmorStandState.rotationTag(stand.getYRot()));
        if (patch.joint != null && patch.joint != ArmorStandState.Joint.BASE && patch.angles != null) {
            var pose = new CompoundTag();
            pose.put(patch.joint.key, ArmorStandState.anglesTag(patch.joint.read(stand)));
            data.put("Pose", pose);
        }
        var attribute = stand.getAttribute(Attributes.SCALE);
        double scale = patch.scale != null && attribute != null ? attribute.getBaseValue() : 1;
        return new ArmorStandState(stand.getUUID(), data, scale);
    }

    Change apply(ArmorStandState original, ArmorStandState draft) {
        if (original == null) return spawn(level, draft);
        if (!original.id().equals(draft.id())) throw new IllegalArgumentException("Armor stand identity mismatch");
        ArmorStand stand = find(level, original.id());
        ArmorStandState before = ArmorStandState.capture(stand);
        if (original.data().equals(draft.data()) && original.scale() == draft.scale())
            return ArmorStandWire.difference(before, before);
        install(level, stand, merge(before, original, draft));
        return ArmorStandWire.difference(before, ArmorStandState.capture(stand));
    }

    Change spawn(ArmorStandState state) {
        return spawn(level, state);
    }

    private Change spawn(ServerLevel level, ArmorStandState state) {
        if (Bukkit.getEntity(state.id()) != null || level.getEntity(state.id()) != null) throw new IllegalStateException("Armor stand identity conflict");
        ArmorStand stand = newStand(level);
        stand.setUUID(state.id());
        install(level, stand, state);
        if (!level.addFreshEntity(stand)) throw new IllegalStateException("Could not spawn armor stand");
        return new Change(null, ArmorStandState.capture(stand));
    }

    Change delete(UUID id) {
        var stand = find(level, id);
        var before = ArmorStandState.capture(stand);
        stand.discard();
        return new Change(before, null);
    }

    void replay(Change change, boolean undo) {
        ArmorStandState expected = undo ? change.after : change.before;
        ArmorStandState target = undo ? change.before : change.after;
        if (expected == null && target == null) throw new IllegalArgumentException("Empty armor stand history");
        if (expected != null && target != null && !expected.id().equals(target.id()))
            throw new IllegalArgumentException("Armor stand history identity mismatch");
        if (target == null) find(level, expected.id()).discard();
        else if (expected == null) spawn(level, target);
        else {
            ArmorStand stand = find(level, expected.id());
            install(level, stand, merge(ArmorStandState.capture(stand), expected, target));
        }
    }

    private ArmorStandState merge(ArmorStandState current, ArmorStandState original, ArmorStandState edited) {
        CompoundTag result = current.data();
        CompoundTag initial = original.data();
        CompoundTag desired = edited.data();
        for (String key : ArmorStandState.EDITABLE) {
            if (Objects.equals(initial.get(key), desired.get(key))) continue;
            if (key.equals("Pose") || key.equals("equipment")) {
                var before = initial.getCompoundOrEmpty(key);
                var after = desired.getCompoundOrEmpty(key);
                var present = result.getCompoundOrEmpty(key).copy();
                Set<String> entries = new HashSet<>(before.keySet());
                entries.addAll(after.keySet());
                for (String entry : entries) {
                    if (Objects.equals(before.get(entry), after.get(entry))) continue;
                    if (after.contains(entry)) present.put(entry, after.get(entry).copy());
                    else present.remove(entry);
                }
                result.put(key, present);
            } else if (desired.contains(key)) result.put(key, desired.get(key).copy());
            else result.remove(key);
        }
        double scale = original.scale() == edited.scale() ? current.scale() : edited.scale();
        return new ArmorStandState(current.id(), result, scale);
    }

    private ArmorStand newStand(ServerLevel level) {
        ArmorStand stand = EntityType.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
        if (stand == null) throw new IllegalStateException("Could not create an armor stand");
        return stand;
    }

    private void install(ServerLevel level, ArmorStand stand, ArmorStandState state) {
        Vec3 position = state.position();
        requirePosition(level, position);
        validateScale(state.scale());
        if (!Float.isFinite(state.yaw())) throw new IllegalArgumentException("Invalid armor stand yaw");
        for (var joint : ArmorStandState.Joint.values())
            if (joint != ArmorStandState.Joint.BASE) validateAngles(state.angles(joint));
        var data = state.data();
        if (data.contains("equipment") && !(data.get("equipment") instanceof CompoundTag))
            throw new IllegalArgumentException("Invalid armor stand equipment");
        var equipment = data.getCompoundOrEmpty("equipment");
        if (!Set.of("head", "chest", "legs", "feet", "mainhand", "offhand", "body", "saddle").containsAll(equipment.keySet()))
            throw new IllegalArgumentException("Invalid equipment slot");
        var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        for (String slot : equipment.keySet()) {
            var stack = ItemStack.OPTIONAL_CODEC.parse(ops, equipment.get(slot)).getOrThrow();
            if (!stack.isEmpty()) {
                ItemStack.validateStrict(stack).getOrThrow();
                if (!stack.isItemEnabled(level.enabledFeatures())) throw new IllegalArgumentException("Equipment item is disabled");
            }
        }
        if (data.contains("CustomName")) ComponentSerialization.CODEC.parse(ops, data.get("CustomName")).getOrThrow();
        // Preserve server-owned NBT (including plugin data and attributes). Only the
        // explicit editor fields may be replaced by the wire snapshot.
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, stand.registryAccess());
        stand.saveWithoutId(output);
        CompoundTag nativeData = output.buildResult();
        for (String key : ArmorStandState.EDITABLE) {
            if (data.contains(key)) nativeData.put(key, data.get(key).copy());
            else nativeData.remove(key);
        }
        nativeData.remove("Passengers");
        UUID id = stand.getUUID();
        boolean moving = !stand.position().equals(position);
        if (moving) nativeData.put("Motion", DisplayState.positionTag(Vec3.ZERO));
        stand.load(TagValueInput.create(ProblemReporter.DISCARDING, stand.registryAccess(), nativeData));
        stand.setUUID(id);
        setScale(stand, state.scale());
        setYaw(stand, state.yaw());
        for (var joint : ArmorStandState.Joint.values())
            if (joint != ArmorStandState.Joint.BASE) joint.write(stand, state.angles(joint));
        if (level.getEntity(id) == stand) {
            if (moving) stand.teleportTo(position.x, position.y, position.z);
        } else stand.setPos(position.x, position.y, position.z);
    }

    private static void setYaw(ArmorStand stand, float yaw) {
        stand.setYRot(yaw);
        stand.setYBodyRot(yaw);
        stand.setYHeadRot(yaw);
    }

    private static void setScale(ArmorStand stand, double scale) {
        var attribute = stand.getAttribute(Attributes.SCALE);
        if (attribute == null) throw new IllegalStateException("Armor stand has no scale attribute");
        attribute.setBaseValue(scale);
    }

    static void validateScale(double scale) {
        if (!Double.isFinite(scale) || scale < ArmorStandState.MIN_SCALE || scale > ArmorStandState.MAX_SCALE)
            throw new IllegalArgumentException("Scale must be between 0.0625 and 16");
    }

    static void validateAngles(Vec3 value) {
        if (!Double.isFinite(value.x) || !Double.isFinite(value.y) || !Double.isFinite(value.z)
                || Math.abs(value.x) > 360_000 || Math.abs(value.y) > 360_000 || Math.abs(value.z) > 360_000)
            throw new IllegalArgumentException("Invalid joint angles");
    }

    private void requirePosition(ServerLevel level, Vec3 p) {
        if (!Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)
                || Math.abs(p.x) > 29_999_984 || Math.abs(p.z) > 29_999_984 || Math.abs(p.y) > 20_000_000
                || !level.hasChunkAt(BlockPos.containing(p)))
            throw new IllegalArgumentException("The armor stand destination must be within a loaded chunk");
        requireNear(p);
    }
}

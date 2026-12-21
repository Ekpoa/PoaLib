package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NumericTag;
import java.util.Set;
import java.util.UUID;
import java.util.HashSet;
import java.util.Objects;

/** Detached armor stand snapshots, limited to editor-owned fields and the scale base value. */
final class ArmorStandWire {
    private ArmorStandWire() {}

    static JsonObject state(ArmorStandState state) {
        if (state == null) return null;
        var data = new CompoundTag();
        var source = state.data();
        for (String key : ArmorStandState.EDITABLE)
            if (source.contains(key)) data.put(key, source.get(key).copy());
        var json = new JsonObject();
        json.addProperty("id", state.id().toString());
        json.addProperty("scale", state.scale());
        json.addProperty("data", data.toString());
        return json;
    }

    static ArmorStandState state(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        var json = element.getAsJsonObject();
        var data = EditorWire.compound(json.get("data").getAsString());
        for (String key : data.keySet())
            if (!ArmorStandState.EDITABLE.contains(key))
                throw new IllegalArgumentException("Unsupported armor stand field: " + key);
        validateFields(data);
        double scale = json.get("scale").getAsDouble();
        ServerArmorStandBackend.validateScale(scale);
        return new ArmorStandState(UUID.fromString(json.get("id").getAsString()), data, scale);
    }

    private static void validateFields(CompoundTag data) {
        if (data.contains("Pos")) ArmorStandState.vector(data.getListOrEmpty("Pos"));
        if (data.contains("Rotation")) {
            if (!(data.get("Rotation") instanceof ListTag rotation) || rotation.size() != 2
                    || !Float.isFinite((float) DisplayState.number(rotation.get(0)))
                    || !Float.isFinite((float) DisplayState.number(rotation.get(1))))
                throw new IllegalArgumentException("Invalid rotation");
        }
        if (data.contains("Pose")) {
            if (!(data.get("Pose") instanceof CompoundTag pose))
                throw new IllegalArgumentException("Invalid pose");
            for (String key : pose.keySet()) {
                if (!Set.of("Head", "Body", "LeftArm", "RightArm", "LeftLeg", "RightLeg").contains(key))
                    throw new IllegalArgumentException("Invalid joint: " + key);
                ServerArmorStandBackend.validateAngles(ArmorStandState.vector(pose.getListOrEmpty(key)));
            }
        }
        if (data.contains("equipment") && !(data.get("equipment") instanceof CompoundTag))
            throw new IllegalArgumentException("Invalid armor stand equipment");
        for (String key : Set.of("ShowArms", "NoGravity", "Marker", "Invisible", "NoBasePlate",
                "Small", "Invulnerable", "Glowing", "Silent", "CustomNameVisible")) {
            if (!data.contains(key)) continue;
            if (!(data.get(key) instanceof NumericTag number)
                    || (number.doubleValue() != 0 && number.doubleValue() != 1))
                throw new IllegalArgumentException("Invalid toggle: " + key);
        }
        if (data.contains("DisabledSlots")) {
            double value = DisplayState.number(data.get("DisabledSlots"));
            if (value != (int) value || value < 0) throw new IllegalArgumentException("Invalid equipment lock");
        }
    }

    /** Sparse before/after values retain undo information without copying untouched equipment. */
    static ServerArmorStandBackend.Change difference(ArmorStandState before, ArmorStandState after) {
        if (before == null || after == null) return new ServerArmorStandBackend.Change(before, after);
        var initial = before.data();
        var desired = after.data();
        var oldFields = new CompoundTag();
        var newFields = new CompoundTag();
        for (String key : ArmorStandState.EDITABLE) {
            if (Objects.equals(initial.get(key), desired.get(key))) continue;
            if (key.equals("Pose") || key.equals("equipment")) {
                var oldEntries = initial.getCompoundOrEmpty(key);
                var newEntries = desired.getCompoundOrEmpty(key);
                var entries = new HashSet<>(oldEntries.keySet());
                entries.addAll(newEntries.keySet());
                var oldPart = new CompoundTag();
                var newPart = new CompoundTag();
                for (String entry : entries) {
                    if (Objects.equals(oldEntries.get(entry), newEntries.get(entry))) continue;
                    if (oldEntries.contains(entry)) oldPart.put(entry, oldEntries.get(entry).copy());
                    if (newEntries.contains(entry)) newPart.put(entry, newEntries.get(entry).copy());
                }
                oldFields.put(key, oldPart);
                newFields.put(key, newPart);
            } else {
                if (initial.contains(key)) oldFields.put(key, initial.get(key).copy());
                if (desired.contains(key)) newFields.put(key, desired.get(key).copy());
            }
        }
        boolean scaled = before.scale() != after.scale();
        return new ServerArmorStandBackend.Change(
                new ArmorStandState(before.id(), oldFields, scaled ? before.scale() : 1),
                new ArmorStandState(after.id(), newFields, scaled ? after.scale() : 1));
    }

    static JsonObject change(ServerArmorStandBackend.Change change) {
        var json = new JsonObject();
        json.add("before", state(change.before()));
        json.add("after", state(change.after()));
        return json;
    }

    static ServerArmorStandBackend.Change change(JsonElement element) {
        var json = element.getAsJsonObject();
        return new ServerArmorStandBackend.Change(state(json.get("before")), state(json.get("after")));
    }

    static ServerArmorStandBackend.Patch patch(JsonElement element) {
        var json = element.getAsJsonObject();
        return new ServerArmorStandBackend.Patch(
                json.has("position") ? EditorWire.position(json.get("position")) : null,
                json.has("rotation") ? json.get("rotation").getAsFloat() : null,
                json.has("scale") ? json.get("scale").getAsDouble() : null,
                json.has("joint") ? ArmorStandState.Joint.valueOf(json.get("joint").getAsString()) : null,
                json.has("angles") ? EditorWire.position(json.get("angles")) : null);
    }
}

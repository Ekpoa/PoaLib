package poa.poalib.PoaItemEditorSupport;

import com.google.gson.*;
import net.minecraft.nbt.*;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Shared wire representation; only vanilla display fields cross the service boundary. */
final class EditorWire {
    private static final List<String> META = List.of("Tags", "CustomName", "CustomNameVisible",
            "Invulnerable", "NoGravity", "Silent");

    static JsonObject object(String operation) {
        JsonObject value = new JsonObject();
        value.addProperty("op", operation);
        return value;
    }

    static byte[] bytes(JsonObject json) {
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LargeMessage.MAX_BYTES) throw new IllegalArgumentException("Message exceeds 64 MiB");
        return bytes;
    }

    static JsonObject parse(byte[] bytes) {
        if (bytes.length > LargeMessage.MAX_BYTES) throw new IllegalArgumentException("Message exceeds 64 MiB");
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static CompoundTag compound(String snbt) {
        if (snbt.length() > LargeMessage.MAX_BYTES) throw new IllegalArgumentException("NBT too large");
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < snbt.length(); i++) {
            char c = snbt.charAt(i);
            if (quote != 0) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') quote = c;
            else if (c == '[' || c == '{') {
                if (++depth > 96) throw new IllegalArgumentException("NBT nesting too deep");
            } else if (c == ']' || c == '}') {
                if (--depth < 0) throw new IllegalArgumentException("Invalid NBT nesting");
            }
        }
        try {
            if (TagParser.create(NbtOps.INSTANCE).parseFully(snbt) instanceof CompoundTag value) return value;
        } catch (Exception error) {
            throw new IllegalArgumentException("Invalid NBT: " + error.getMessage(), error);
        }
        throw new IllegalArgumentException("Expected compound NBT");
    }

    static JsonObject state(DisplayState state) {
        if (state == null) return null;
        JsonObject json = new JsonObject();
        json.addProperty("id", state.id().toString());
        json.addProperty("kind", state.kind().name());
        CompoundTag data = state.editable();
        CompoundTag all = state.data();
        for (String key : META) if (all.contains(key)) data.put(key, all.get(key).copy());
        json.addProperty("data", data.toString());
        return json;
    }

    static DisplayState state(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonObject json = element.getAsJsonObject();
        CompoundTag data = compound(json.get("data").getAsString());
        for (String key : data.keySet()) {
            if (!DisplayState.EDITABLE.contains(key) && !META.contains(key))
                throw new IllegalArgumentException("Unsupported display field " + key);
        }
        return new DisplayState(UUID.fromString(json.get("id").getAsString()),
                DisplayState.Kind.valueOf(json.get("kind").getAsString()), data);
    }

    static JsonArray group(DisplayGroup group) {
        if (group == null) return null;
        JsonArray array = new JsonArray();
        for (DisplayGroup.Member member : group.members()) {
            JsonObject json = state(member.state());
            if (member.parent() != null) json.addProperty("parent", member.parent().toString());
            array.add(json);
        }
        return array;
    }

    static DisplayGroup group(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonArray array = element.getAsJsonArray();
        if (array.size() > DisplayGroup.MAX_MEMBERS) throw new IllegalArgumentException("Group too large");
        List<DisplayGroup.Member> members = new ArrayList<>();
        for (JsonElement value : array) {
            JsonObject row = value.getAsJsonObject();
            members.add(new DisplayGroup.Member(state(row),
                    row.has("parent") ? UUID.fromString(row.get("parent").getAsString()) : null));
        }
        DisplayGroup group = new DisplayGroup(members);
        group.index();
        return group;
    }

    static JsonObject change(DisplayBackend.Change change) {
        JsonObject json = new JsonObject();
        json.add("before", state(change.before()));
        json.add("after", state(change.after()));
        json.add("beforeGroup", group(change.beforeGroup()));
        json.add("afterGroup", group(change.afterGroup()));
        return json;
    }

    static DisplayBackend.Change change(JsonElement element) {
        JsonObject json = element.getAsJsonObject();
        return new DisplayBackend.Change(state(json.get("before")), state(json.get("after")),
                group(json.get("beforeGroup")), group(json.get("afterGroup")));
    }

    static JsonArray position(Vec3 position) {
        JsonArray array = new JsonArray();
        array.add(position.x);
        array.add(position.y);
        array.add(position.z);
        return array;
    }

    static Vec3 position(JsonElement element) {
        JsonArray array = element.getAsJsonArray();
        if (array.size() != 3) throw new IllegalArgumentException("Invalid position");
        Vec3 pos = new Vec3(array.get(0).getAsDouble(), array.get(1).getAsDouble(), array.get(2).getAsDouble());
        if (!Double.isFinite(pos.x) || !Double.isFinite(pos.y) || !Double.isFinite(pos.z))
            throw new IllegalArgumentException("Invalid position");
        return pos;
    }

    static JsonObject success(JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.add("result", result);
        return response;
    }

    static JsonObject failure(String error) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", false);
        response.addProperty("error", error == null ? "Operation failed" : error.substring(0, Math.min(error.length(), 500)));
        return response;
    }
}

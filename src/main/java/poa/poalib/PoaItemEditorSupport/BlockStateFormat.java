package poa.poalib.PoaItemEditorSupport;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

/** Translate only a display's top-level block state into this Minecraft version's format. */
final class BlockStateFormat {
    private BlockStateFormat() {}

    static void normalize(CompoundTag display) {
        Tag value = display.get("block_state");
        if (value != null) display.put("block_state", convert(value));
    }

    private static Tag convert(Tag value) {
        if (value instanceof StringTag) {
            CompoundTag legacy = new CompoundTag();
            legacy.put("Name", value.copy());
            return legacy;
        }
        if (!(value instanceof CompoundTag compound))
            throw new IllegalArgumentException("Display block_state must be a block ID or compound");

        CompoundTag normalized = compound.copy();
        rename(normalized, "id", "Name");
        rename(normalized, "properties", "Properties");
        if (!(normalized.get("Name") instanceof StringTag))
            throw new IllegalArgumentException("Display block_state is missing its block ID");
        if (normalized.contains("Properties") && !(normalized.get("Properties") instanceof CompoundTag))
            throw new IllegalArgumentException("Display block_state properties must be a compound");
        return normalized;
    }

    private static void rename(CompoundTag data, String from, String to) {
        Tag previous = data.get(from);
        if (previous == null) return;

        Tag existing = data.get(to);
        if (existing != null && !existing.equals(previous))
            throw new IllegalArgumentException("Conflicting display block state fields: " + from + " and " + to);

        if (existing == null) data.put(to, previous.copy());
        data.remove(from);
    }
}

package poa.poalib.PoaItemEditorSupport;

import com.mojang.math.Transformation;
import net.minecraft.nbt.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Display;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.UUID;

/** Detached display data shared by the editor and its world-mutation backend. */
public record DisplayState(UUID id, Kind kind, CompoundTag data) {
    public enum Kind {
        ITEM, BLOCK, TEXT
    }

    public static final List<String> EDITABLE = List.of(
            "Pos", "Rotation", "transformation", "interpolation_duration", "start_interpolation",
            "teleport_duration", "billboard", "brightness", "view_range", "shadow_radius",
            "shadow_strength", "width", "height", "glow_color_override", "Glowing",
            "item", "item_display", "block_state", "text", "line_width", "background",
            "text_opacity", "shadow", "see_through", "default_background", "alignment");

    public DisplayState {
        data = data.copy();
        if (kind == Kind.BLOCK) BlockStateFormat.normalize(data);
    }

    @Override
    public CompoundTag data() {
        return data.copy();
    }

    public static DisplayState capture(Display display) {
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, display.registryAccess());
        display.saveWithoutId(output);
        Kind kind = display instanceof Display.ItemDisplay ? Kind.ITEM
                : display instanceof Display.BlockDisplay ? Kind.BLOCK : Kind.TEXT;
        return new DisplayState(display.getUUID(), kind, output.buildResult());
    }

    public Vec3 position() {
        var pos = data.getListOrEmpty("Pos");
        if (pos.size() != 3) throw new IllegalArgumentException("Invalid display position");
        return new Vec3(number(pos.get(0)), number(pos.get(1)), number(pos.get(2)));
    }

    public Transformation transformation() {
        Tag value = data.get("transformation");
        return value == null ? Transformation.identity()
                : Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, value).getOrThrow();
    }

    public static double number(Tag tag) {
        if (!(tag instanceof NumericTag number)) throw new IllegalArgumentException("Expected a number");
        double value = number.doubleValue();
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite value");
        return value;
    }

    public static ListTag positionTag(Vec3 position) {
        var list = new ListTag();
        list.add(DoubleTag.valueOf(position.x));
        list.add(DoubleTag.valueOf(position.y));
        list.add(DoubleTag.valueOf(position.z));
        return list;
    }

    public CompoundTag editable() {
        var result = new CompoundTag();
        for (String key : EDITABLE) if (data.contains(key)) result.put(key, data.get(key).copy());
        return result;
    }
}

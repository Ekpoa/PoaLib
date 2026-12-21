package poa.poalib.PoaItemEditorSupport.building;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** One click, never a client-supplied block state or arbitrary world edit. */
public record BuildingAction(Kind kind, BlockHitResult hit, InteractionHand hand,
                             String heldItem, String clickedBlock, boolean force, boolean quiet) {
    public enum Kind { PLACE, BREAK, TINKER }

    public JsonObject encode() {
        var json = new JsonObject();
        var pos = hit.getBlockPos();
        var point = hit.getLocation();
        json.addProperty("op", "building_action");
        json.addProperty("kind", kind.name());
        json.addProperty("x", pos.getX());
        json.addProperty("y", pos.getY());
        json.addProperty("z", pos.getZ());
        json.addProperty("hitX", point.x - pos.getX());
        json.addProperty("hitY", point.y - pos.getY());
        json.addProperty("hitZ", point.z - pos.getZ());
        json.addProperty("face", hit.getDirection().name());
        json.addProperty("inside", hit.isInside());
        json.addProperty("hand", hand.name());
        json.addProperty("item", heldItem);
        json.addProperty("block", clickedBlock);
        json.addProperty("force", force);
        json.addProperty("quiet", quiet);
        return json;
    }

    public static BuildingAction decode(JsonObject json) {
        int x = json.get("x").getAsBigDecimal().intValueExact();
        int y = json.get("y").getAsBigDecimal().intValueExact();
        int z = json.get("z").getAsBigDecimal().intValueExact();
        var point = new Vec3(x + fraction(json, "hitX"), y + fraction(json, "hitY"), z + fraction(json, "hitZ"));
        var pos = new BlockPos(x, y, z);
        var face = Direction.valueOf(json.get("face").getAsString());
        var hit = new BlockHitResult(point, face, pos, json.get("inside").getAsBoolean());
        String item = json.get("item").getAsString();
        String block = json.get("block").getAsString();
        if (item.length() > 256 || block.length() > 256) throw new IllegalArgumentException("Invalid block or item identifier");
        return new BuildingAction(Kind.valueOf(json.get("kind").getAsString()), hit,
                InteractionHand.valueOf(json.get("hand").getAsString()), item, block,
                json.get("force").getAsBoolean(), json.get("quiet").getAsBoolean());
    }

    private static double fraction(JsonObject json, String key) {
        double value = json.get(key).getAsDouble();
        // Some vanilla models extend beyond their cell (fences and walls, for example).
        if (!Double.isFinite(value) || value < -.51 || value > 1.51)
            throw new IllegalArgumentException("Invalid block hit position");
        return value;
    }
}

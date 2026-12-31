package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockTypes;

import java.util.Map;

/** Extrudes sampled surface material along local normals or carves inward from the same surface. */
final class SculptBrush {
    record Options(double strength, boolean invert, boolean vertical, boolean denoise) {
        static Options read(JsonObject json, int radius) {
            double strength = json.get("sculptStrength").getAsDouble();
            if (radius > 24 || !Double.isFinite(strength) || strength < .1 || strength > 5)
                throw new IllegalArgumentException("Invalid Sculpt Draw radius or strength");
            return new Options(strength, json.get("sculptInvert").getAsBoolean(), json.get("sculptY").getAsBoolean(),
                    json.get("sculptDenoise").getAsBoolean());
        }
    }

    private record Normal(double x, double y, double z) {}

    private SculptBrush() {}

    static void plan(Extent blocks, FaweWorldEditor.Area area, WorldEditMasks.Bound masks,
                     Map<BlockVector3, BaseBlock> changes, WorldBrushes.Shape shape,
                     BlockVector3 center, int radius, Options options) {
        var air = BlockTypes.AIR.getDefaultState().toBaseBlock();
        int extent = WorldBrushes.extent(radius);
        for (int y = -extent; y <= extent; y++) {
            for (int z = -extent; z <= extent; z++) {
                for (int x = -extent; x <= extent; x++) {
                    if (!shape.contains(x, y, z, radius)) continue;
                    var point = center.add(x, y, z);
                    if (!area.contains(point) || !WorldBrushes.hasExposedFace(blocks, area, point)
                            || !masks.source().test(point)) continue;
                    var source = blocks.getFullBlock(point);
                    if (source.getNbtReference() != null || !source.getBlockType().getMaterial().isSolid()) continue;
                    var normal = normal(blocks, area, point, options.denoise());
                    double nx = options.vertical() ? 0 : normal.x(), ny = normal.y(), nz = options.vertical() ? 0 : normal.z();
                    double magnitude = Math.sqrt(nx * nx + ny * ny + nz * nz);
                    if (magnitude == 0) continue;
                    double distance = switch (shape) {
                        case CUBE -> Math.max(Math.max(Math.abs(x), Math.abs(y)), Math.abs(z));
                        case OCTAHEDRON -> Math.abs(x) + Math.abs(y) + Math.abs(z);
                        case DISC, SPHERE -> Math.sqrt(x * x + y * y + z * z);
                    };
                    double falloff = Math.max(0, 1 - distance / (radius + 1.0));
                    int depth = (int) Math.round(radius * options.strength() * falloff * falloff);
                    if (depth == 0) continue;
                    double direction = (options.invert() ? -1 : 1) / magnitude;
                    var previous = point;
                    for (int step = options.invert() ? 0 : 1; step <= depth; step++) {
                        var target = point.add((int) Math.round(nx * direction * step),
                                (int) Math.round(ny * direction * step), (int) Math.round(nz * direction * step));
                        if (step > 0 && target.equals(previous)) continue;
                        previous = target;
                        if (!area.contains(target)) break;
                        var state = blocks.getFullBlock(target);
                        boolean empty = state.getBlockType().getMaterial().isAir();
                        if (state.getNbtReference() != null || empty == options.invert()) break;
                        if (masks.destination().test(target) && (!options.invert() || masks.source().test(target)))
                            changes.putIfAbsent(target, options.invert() ? air : source);
                        if (changes.size() > 262_144)
                            throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
                    }
                }
            }
        }
    }

    private static Normal normal(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point, boolean denoise) {
        int radius = denoise ? 1 : 0;
        double x = 0, y = 0, z = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    var sample = point.add(dx, dy, dz);
                    double weight = 1.0 / (1 + dx * dx + dy * dy + dz * dz);
                    x += weight * (solid(blocks, area, sample.add(-1, 0, 0)) - solid(blocks, area, sample.add(1, 0, 0)));
                    y += weight * (solid(blocks, area, sample.add(0, -1, 0)) - solid(blocks, area, sample.add(0, 1, 0)));
                    z += weight * (solid(blocks, area, sample.add(0, 0, -1)) - solid(blocks, area, sample.add(0, 0, 1)));
                }
            }
        }
        return new Normal(x, y, z);
    }

    private static int solid(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point) {
        return area.contains(point) && blocks.getBlock(point).getBlockType().getMaterial().isSolid() ? 1 : 0;
    }
}

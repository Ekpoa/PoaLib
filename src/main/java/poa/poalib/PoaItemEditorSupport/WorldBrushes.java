package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitPlayer;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.extension.input.ParserContext;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockTypes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class WorldBrushes {
    enum Tool {
        PAINT("worldedit.brush.sphere"),
        ELEVATE("worldedit.brush.height"),
        SHRINK("worldedit.brush.height"),
        DISTORT("worldedit.brush.deform");

        final String permission;

        Tool(String permission) {
            this.permission = permission;
        }
    }

    enum Noise {
        OFF, SMOOTH, ROUGH
    }

    enum Shape { SPHERE, CUBE, DISC }

    record Stroke(Tool tool, int radius, int strength, Noise noise, Shape shape, String material,
                  List<BlockVector3> samples) {}

    static Stroke decode(JsonObject json) {
        Tool tool = Tool.valueOf(json.get("tool").getAsString());
        Noise noise = Noise.valueOf(json.get("noise").getAsString());
        Shape shape = json.has("shape") ? Shape.valueOf(json.get("shape").getAsString()) : Shape.SPHERE;
        int radius = json.get("radius").getAsBigDecimal().intValueExact();
        int strength = json.get("strength").getAsBigDecimal().intValueExact();
        var values = json.getAsJsonArray("samples");
        if (radius < 1 || strength < 1 || values.isEmpty() || values.size() > 48)
            throw new IllegalArgumentException("Invalid brush size or stroke length");
        String material = material(json);
        List<BlockVector3> samples = new ArrayList<>(values.size());
        values.forEach(value -> samples.add(FaweWorldEditor.position(value)));
        return new Stroke(tool, radius, strength, noise, shape, material, samples);
    }

    static String material(JsonObject json) {
        String material = json.get("material").getAsString();
        if (material.length() > 64 || !material.matches("[a-z0-9_.:-]+"))
            throw new IllegalArgumentException("Invalid brush material");
        return material;
    }

    static Map<BlockVector3, BaseBlock> plan(BukkitPlayer actor, World world, Extent blocks,
                                            FaweWorldEditor.Area area, Stroke stroke, WorldEditMasks.Bound masks) {
        Map<BlockVector3, BaseBlock> changes = new LinkedHashMap<>();
        BaseBlock paint = stroke.tool() == Tool.PAINT ? paintMaterial(actor, world, stroke.material()) : null;
        for (BlockVector3 center : stroke.samples()) {
            area.require(center);
            if (stroke.tool() == Tool.ELEVATE || stroke.tool() == Tool.SHRINK) {
                heightBrush(blocks, area, stroke, center, changes, masks);
            } else {
                volumeBrush(blocks, area, stroke, center, paint, changes, masks);
            }
        }
        return changes;
    }

    static BaseBlock paintMaterial(BukkitPlayer actor, World world, String material) {
        BaseBlock block = editMaterial(actor, world, material);
        if (air(block)) throw new IllegalArgumentException("Choose a solid paint material");
        return block;
    }

    static BaseBlock editMaterial(BukkitPlayer actor, World world, String material) {
        var manager = WorldEdit.getInstance();
        var parser = new ParserContext();
        parser.setActor(actor);
        parser.setWorld(world);
        parser.setSession(manager.getSessionManager().get(actor));
        parser.setRestricted(true);
        return manager.getBlockFactory().parseFromInput(material, parser);
    }

    private static void heightBrush(Extent blocks, FaweWorldEditor.Area area, Stroke stroke, BlockVector3 center,
                                    Map<BlockVector3, BaseBlock> changes, WorldEditMasks.Bound masks) {
        int radius = stroke.radius();
        boolean raise = stroke.tool() == Tool.ELEVATE;
        BaseBlock air = BlockTypes.AIR.getDefaultState().toBaseBlock();
        for (int x = Math.max(-radius, area.minX() - center.x()); x <= Math.min(radius, area.maxX() - center.x()); x++) {
            for (int z = Math.max(-radius, area.minZ() - center.z()); z <= Math.min(radius, area.maxZ() - center.z()); z++) {
                double distance = Math.hypot(x, z);
                if (stroke.shape() == Shape.CUBE) distance = Math.max(Math.abs(x), Math.abs(z));
                if (distance > radius) continue;
                BlockVector3 column = center.add(x, 0, z);
                if (!enabled(stroke.noise(), column)) continue;
                BlockVector3 surface = surface(blocks, area, column, radius);
                if (surface == null || !masks.source().test(surface)) continue;
                BaseBlock top = blocks.getFullBlock(surface);
                // Preserve the source of block entities during height edits.
                if (top.getNbtReference() != null) continue;
                int layers = Math.max(1, (int) Math.round(stroke.strength() * (1 - distance / (radius + 1.0))));
                for (int layer = 0; layer < layers; layer++) {
                    BlockVector3 point = surface.add(0, raise ? layer + 1 : -layer, 0);
                    if (!area.contains(point)) break;
                    BaseBlock current = blocks.getFullBlock(point);
                    if (current.getNbtReference() != null || air(current) != raise) break;
                    if (masks.destination().test(point)) changes.putIfAbsent(point, raise ? top : air);
                    if (changes.size() > 262_144)
                        throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
                }
            }
        }
    }

    private static BlockVector3 surface(Extent blocks, FaweWorldEditor.Area area, BlockVector3 column, int radius) {
        int limit = Math.min(radius, area.maxY() - area.minY());
        for (int distance = 0; distance <= limit; distance++) {
            BlockVector3 below = column.add(0, -distance, 0);
            if (exposed(blocks, area, below)) return below;
            BlockVector3 above = column.add(0, distance, 0);
            if (distance > 0 && exposed(blocks, area, above)) return above;
        }
        return null;
    }

    private static boolean exposed(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point) {
        BlockVector3 above = point.add(0, 1, 0);
        return area.contains(point) && area.contains(above)
                && !blocks.getBlock(point).getBlockType().getMaterial().isAir()
                && blocks.getBlock(above).getBlockType().getMaterial().isAir();
    }

    private static void volumeBrush(Extent blocks, FaweWorldEditor.Area area, Stroke stroke, BlockVector3 center,
                                    BaseBlock paint, Map<BlockVector3, BaseBlock> changes, WorldEditMasks.Bound masks) {
        int radius = stroke.radius();
        double radiusSq = (double) radius * radius + radius;
        for (int y = Math.max(-radius, area.minY() - center.y()); y <= Math.min(radius, area.maxY() - 1 - center.y()); y++) {
            if (stroke.shape() == Shape.DISC && y != 0) continue;
            for (int z = Math.max(-radius, area.minZ() - center.z()); z <= Math.min(radius, area.maxZ() - center.z()); z++) {
                for (int x = Math.max(-radius, area.minX() - center.x()); x <= Math.min(radius, area.maxX() - center.x()); x++) {
                    long distanceSq = (long) x * x + (long) y * y + (long) z * z;
                    if (stroke.shape() == Shape.CUBE) {
                        long edge = Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
                        distanceSq = edge * edge;
                    }
                    if (distanceSq > radiusSq) continue;
                    BlockVector3 point = center.add(x, y, z);
                    if (!area.contains(point) || changes.containsKey(point)) continue;
                    BaseBlock current = blocks.getFullBlock(point);
                    if (current.getNbtReference() != null || !masks.destination().test(point)) continue;
                    if (paint != null) {
                        if (!air(current) && enabled(stroke.noise(), point) && masks.source().test(point)) changes.put(point, paint);
                    } else {
                        double frequency = stroke.noise() == Noise.ROUGH ? .25 : stroke.noise() == Noise.SMOOTH ? .03125 : .0625;
                        var air = BlockTypes.AIR.getDefaultState().toBaseBlock();
                        var origin = new net.minecraft.core.BlockPos(point.x(), point.y(), point.z());
                        BaseBlock sample = AxiomDistort.sample(origin, stroke.strength(), frequency,
                                Math.sqrt(distanceSq / radiusSq), air, pos -> {
                                    var source = BlockVector3.at(pos.getX(), pos.getY(), pos.getZ());
                                    if (!area.contains(source) || !masks.source().test(source)) return air;
                                    var block = blocks.getFullBlock(source);
                                    return block.getNbtReference() == null && !air(block) ? block : air;
                                }, block -> block.getBlockType().getMaterial().isReplacedDuringPlacement());
                        if (!sample.equals(current)) changes.put(point, sample);
                    }
                    if (changes.size() > 262_144)
                        throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
                }
            }
        }
    }

    private static boolean air(BaseBlock block) {
        return block.getBlockType().getMaterial().isAir();
    }

    private static boolean enabled(Noise preset, BlockVector3 point) {
        if (preset == Noise.OFF) return true;
        return noise(point, preset == Noise.ROUGH ? 2 : 6, 19) > -.1;
    }

    private static double noise(BlockVector3 point, int scale, int seed) {
        int x = Math.floorDiv(point.x(), scale), y = Math.floorDiv(point.y(), scale), z = Math.floorDiv(point.z(), scale);
        double tx = smooth(Math.floorMod(point.x(), scale) / (double) scale);
        double ty = smooth(Math.floorMod(point.y(), scale) / (double) scale);
        double tz = smooth(Math.floorMod(point.z(), scale) / (double) scale);
        double low = mix(mix(sample(x, y, z, seed), sample(x + 1, y, z, seed), tx),
                mix(sample(x, y + 1, z, seed), sample(x + 1, y + 1, z, seed), tx), ty);
        double high = mix(mix(sample(x, y, z + 1, seed), sample(x + 1, y, z + 1, seed), tx),
                mix(sample(x, y + 1, z + 1, seed), sample(x + 1, y + 1, z + 1, seed), tx), ty);
        return mix(low, high, tz);
    }

    private static double smooth(double fraction) {
        return fraction * fraction * (3 - 2 * fraction);
    }

    private static double mix(double a, double b, double fraction) {
        return a + (b - a) * fraction;
    }

    private static double sample(int x, int y, int z, int seed) {
        int value = (x * 1619 + y * 31337 + z * 6971 + seed * 1013);
        value = (value ^ (value >>> 16)) * 0x45d9f3b;
        value = (value ^ (value >>> 16)) * 0x45d9f3b;
        return (value ^ (value >>> 16)) / 2147483648.0;
    }
}

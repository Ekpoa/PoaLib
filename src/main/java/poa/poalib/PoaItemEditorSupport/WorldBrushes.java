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
import java.util.regex.Pattern;

final class WorldBrushes {
    private static final Pattern BLOCK_MATERIAL = Pattern.compile(
            "(?:[a-z0-9_.-]+:)?[a-z0-9_/.-]+(?:\\[[a-z0-9_]+=[a-z0-9_-]+(?:,[a-z0-9_]+=[a-z0-9_-]+)*\\])?");

    enum Tool {
        PAINT("worldedit.brush.sphere"),
        ELEVATE("worldedit.brush.height"),
        SHRINK("worldedit.brush.height"),
        DISTORT("worldedit.brush.deform"),
        ROUGHEN("worldedit.brush.deform"),
        SMOOTH("worldedit.brush.deform"),
        SCULPT("worldedit.brush.deform"),
        SHATTER("worldedit.brush.deform"),
        ROCK("worldedit.brush.sphere"),
        WELD("worldedit.brush.deform"),
        MELT("worldedit.brush.deform");

        final String permission;

        Tool(String permission) {
            this.permission = permission;
        }
    }

    enum Noise {
        OFF, SMOOTH, ROUGH
    }

    enum Shape {
        SPHERE, CUBE, DISC, OCTAHEDRON;

        boolean contains(int x, int y, int z, int radius) {
            return switch (this) {
                case CUBE -> Math.abs(x) <= radius && Math.abs(y) <= radius && Math.abs(z) <= radius;
                case OCTAHEDRON -> (long) Math.abs(x) + Math.abs(y) + Math.abs(z) <= radius;
                case SPHERE, DISC -> (this != DISC || y == 0)
                        && (long) x * x + (long) y * y + (long) z * z <= (long) radius * radius + radius;
            };
        }
    }

    static int extent(int radius) {
        return radius == 1 ? 0 : radius;
    }

    private static final BlockVector3[] FACES = {
            BlockVector3.at(1, 0, 0), BlockVector3.at(-1, 0, 0), BlockVector3.at(0, 1, 0),
            BlockVector3.at(0, -1, 0), BlockVector3.at(0, 0, 1), BlockVector3.at(0, 0, -1)
    };

    record Roughen(int ratio, int faces, boolean add, boolean remove, int seed) {}
    enum ShatterAxis { VOLUME, X, Y, Z }
    record Shatter(int scale, int width, ShatterAxis axis, int seed, boolean material) {}
    record Rock(int scale, int seed, double noisiness, double smoothing, double meld, boolean replace, boolean extend) {}

    record Stroke(Tool tool, int radius, int strength, Noise noise, Shape shape, String material,
                  List<BlockVector3> samples, Roughen roughen, SmoothBrush.Options smooth, SculptBrush.Options sculpt,
                  Shatter shatter, Rock rock, SmoothBrush.Morph morph) {}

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
        Roughen roughen = null;
        if (tool == Tool.ROUGHEN) {
            int ratio = json.get("roughenRatio").getAsBigDecimal().intValueExact();
            int faces = json.get("roughenFaces").getAsBigDecimal().intValueExact();
            if (radius > 32 || ratio < 0 || ratio > 100 || faces < 1 || faces > 4)
                throw new IllegalArgumentException("Invalid Roughen radius, ratio or face count");
            roughen = new Roughen(ratio, faces, json.get("roughenAdd").getAsBoolean(),
                    json.get("roughenRemove").getAsBoolean(), json.get("strokeId").getAsString().hashCode());
        }
        var smooth = tool == Tool.SMOOTH ? SmoothBrush.Options.read(json, radius) : null;
        var sculpt = tool == Tool.SCULPT ? SculptBrush.Options.read(json, radius) : null;
        Shatter shatter = null;
        if (tool == Tool.SHATTER) {
            int scale = json.get("shatterScale").getAsBigDecimal().intValueExact();
            int width = json.get("shatterWidth").getAsBigDecimal().intValueExact();
            if (radius > 32 || scale < 0 || scale > 50 || width < 1 || width > 8)
                throw new IllegalArgumentException("Invalid Shatter radius, scale or width");
            shatter = new Shatter(scale, width, ShatterAxis.valueOf(json.get("shatterAxis").getAsString()),
                    json.get("shatterSeed").getAsInt(), json.get("shatterMaterial").getAsBoolean());
        }
        Rock rock = null;
        if (tool == Tool.ROCK) {
            int scale = json.get("rockScale").getAsBigDecimal().intValueExact();
            double noisiness = json.get("rockNoisiness").getAsDouble();
            double smoothing = json.get("rockSmoothing").getAsDouble();
            double meld = json.get("rockMeld").getAsDouble();
            if (radius > 32 || scale < 5 || scale > 30 || !between(noisiness, 0, 1)
                    || !between(smoothing, 0, 5) || !between(meld, 0, 3))
                throw new IllegalArgumentException("Invalid Rock brush options");
            rock = new Rock(scale, json.get("rockSeed").getAsInt(), noisiness, smoothing, meld,
                    json.get("rockReplace").getAsBoolean(), json.get("rockExtend").getAsBoolean());
        }
        var morph = tool == Tool.WELD || tool == Tool.MELT ? SmoothBrush.Morph.read(json, radius, tool == Tool.WELD) : null;
        return new Stroke(tool, radius, strength, noise, shape, material, samples, roughen, smooth, sculpt, shatter, rock, morph);
    }

    private static boolean between(double value, double min, double max) {
        return Double.isFinite(value) && value >= min && value <= max;
    }

    static String material(JsonObject json) {
        return material(json.get("material").getAsString());
    }

    static String material(String material) {
        if (material.length() > 512 || !BLOCK_MATERIAL.matcher(material).matches())
            throw new IllegalArgumentException("Invalid block material");
        return material;
    }

    static Map<BlockVector3, BaseBlock> plan(BukkitPlayer actor, World world, Extent blocks,
                                            FaweWorldEditor.Area area, Stroke stroke, WorldEditMasks.Bound masks) {
        Map<BlockVector3, BaseBlock> changes = new LinkedHashMap<>();
        BaseBlock paint = stroke.tool() == Tool.PAINT || stroke.rock() != null || stroke.tool() == Tool.WELD
                ? paintMaterial(actor, world, stroke.material()) : null;
        if (stroke.shatter() != null) {
            paint = stroke.shatter().material() ? paintMaterial(actor, world, stroke.material())
                    : BlockTypes.AIR.getDefaultState().toBaseBlock();
        }
        for (BlockVector3 center : stroke.samples()) {
            area.require(center);
            if (stroke.tool() == Tool.ELEVATE || stroke.tool() == Tool.SHRINK) {
                heightBrush(blocks, area, stroke, center, changes, masks);
            } else if (stroke.smooth() != null) {
                SmoothBrush.plan(blocks, area, masks, changes, stroke.shape(), center, stroke.radius(), stroke.smooth());
            } else if (stroke.morph() != null) {
                SmoothBrush.morph(blocks, area, masks, changes, stroke.shape(), center, stroke.radius(), stroke.morph(), paint);
            } else if (stroke.sculpt() != null) {
                SculptBrush.plan(blocks, area, masks, changes, stroke.shape(), center, stroke.radius(), stroke.sculpt());
            } else {
                volumeBrush(blocks, area, stroke, center, paint, changes, masks);
            }
            if (changes.size() > 262_144)
                throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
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
        int extent = extent(radius);
        for (int x = Math.max(-extent, area.minX() - center.x()); x <= Math.min(extent, area.maxX() - center.x()); x++) {
            for (int z = Math.max(-extent, area.minZ() - center.z()); z <= Math.min(extent, area.maxZ() - center.z()); z++) {
                double distance = Math.hypot(x, z);
                if (stroke.shape() == Shape.CUBE) distance = Math.max(Math.abs(x), Math.abs(z));
                if (stroke.shape() == Shape.OCTAHEDRON) distance = (long) Math.abs(x) + Math.abs(z);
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
        int extent = extent(radius);
        double radiusSq = (double) radius * radius + radius;
        for (int y = Math.max(-extent, area.minY() - center.y()); y <= Math.min(extent, area.maxY() - 1 - center.y()); y++) {
            if (stroke.shape() == Shape.DISC && y != 0) continue;
            for (int z = Math.max(-extent, area.minZ() - center.z()); z <= Math.min(extent, area.maxZ() - center.z()); z++) {
                for (int x = Math.max(-extent, area.minX() - center.x()); x <= Math.min(extent, area.maxX() - center.x()); x++) {
                    long distanceSq = (long) x * x + (long) y * y + (long) z * z;
                    if (stroke.shape() == Shape.CUBE) {
                        long edge = Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
                        distanceSq = edge * edge;
                    }
                    if (stroke.shape() == Shape.OCTAHEDRON) {
                        long distance = (long) Math.abs(x) + Math.abs(y) + Math.abs(z);
                        distanceSq = distance * distance;
                    }
                    if (distanceSq > radiusSq) continue;
                    BlockVector3 point = center.add(x, y, z);
                    if (!area.contains(point) || changes.containsKey(point)) continue;
                    BaseBlock current = blocks.getFullBlock(point);
                    if (current.getNbtReference() != null || !masks.destination().test(point)) continue;
                    if (stroke.rock() != null) {
                        double distance = Math.sqrt(distanceSq / radiusSq);
                        if (rockIncludes(blocks, area, point, distance, stroke.rock())
                                && (air(current) || stroke.rock().replace() && masks.source().test(point))) {
                            changes.put(point, paint);
                            if (stroke.rock().extend()) extendRock(blocks, area, point, paint, changes, masks);
                        }
                    } else if (stroke.shatter() != null) {
                        if (!air(current) && masks.source().test(point) && onFracture(point, stroke.shatter())) changes.put(point, paint);
                    } else if (paint != null) {
                        if (!air(current) && enabled(stroke.noise(), point) && masks.source().test(point)) changes.put(point, paint);
                    } else if (stroke.roughen() != null) {
                        var next = roughen(blocks, area, point, current, stroke.roughen(), masks);
                        if (next != null) changes.put(point, next);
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

    private static boolean rockIncludes(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point,
                                        double distance, Rock options) {
        double noise = (noise(point, options.scale(), options.seed()) + 1) * .5;
        if (options.smoothing() > 0) {
            int offset = Math.max(1, (int) Math.round(options.smoothing()));
            double total = noise * 2;
            for (var face : FACES)
                total += (noise(point.add(face.x() * offset, face.y() * offset, face.z() * offset),
                        options.scale(), options.seed()) + 1) * .5;
            noise = mix(noise, total / 8, options.smoothing() / 5);
        }
        double influence = 0;
        if (options.meld() > 0) {
            int neighbors = 0;
            for (var face : FACES) {
                var adjacent = point.add(face);
                if (area.contains(adjacent) && blocks.getBlock(adjacent).getBlockType().getMaterial().isSolid()) neighbors++;
            }
            influence = neighbors * options.meld() / 18;
        }
        return distance <= 1 - options.noisiness() * (1 - noise) + influence;
    }

    private static void extendRock(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point, BaseBlock material,
                                   Map<BlockVector3, BaseBlock> changes, WorldEditMasks.Bound masks) {
        for (var below = point.add(0, -1, 0); area.contains(below); below = below.add(0, -1, 0)) {
            if (changes.containsKey(below)) break;
            var state = blocks.getFullBlock(below);
            if (!air(state) || state.getNbtReference() != null || !masks.destination().test(below)) break;
            changes.put(below, material);
            if (changes.size() > 262_144)
                throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
        }
    }

    private static boolean onFracture(BlockVector3 point, Shatter options) {
        double spacing = Math.max(1, options.scale());
        boolean omitX = options.axis() == ShatterAxis.X;
        boolean omitY = options.axis() == ShatterAxis.Y;
        boolean omitZ = options.axis() == ShatterAxis.Z;
        double x = omitX ? 0 : point.x() / spacing;
        double y = omitY ? 0 : point.y() / spacing;
        double z = omitZ ? 0 : point.z() / spacing;
        int gx = (int) Math.floor(x), gy = (int) Math.floor(y), gz = (int) Math.floor(z);
        double nearest = Double.POSITIVE_INFINITY, second = nearest;
        for (int ix = gx - (omitX ? 0 : 1); ix <= gx + (omitX ? 0 : 1); ix++) {
            for (int iy = gy - (omitY ? 0 : 1); iy <= gy + (omitY ? 0 : 1); iy++) {
                for (int iz = gz - (omitZ ? 0 : 1); iz <= gz + (omitZ ? 0 : 1); iz++) {
                    double dx = omitX ? 0 : ix + (1 + sample(ix, iy, iz, options.seed())) * .5 - x;
                    double dy = omitY ? 0 : iy + (1 + sample(ix, iy, iz, options.seed() + 17)) * .5 - y;
                    double dz = omitZ ? 0 : iz + (1 + sample(ix, iy, iz, options.seed() + 43)) * .5 - z;
                    double distance = dx * dx + dy * dy + dz * dz;
                    if (distance < nearest) {
                        second = nearest;
                        nearest = distance;
                    } else {
                        second = Math.min(second, distance);
                    }
                }
            }
        }
        return (Math.sqrt(second) - Math.sqrt(nearest)) * spacing < options.width();
    }

    private static BaseBlock roughen(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point,
                                     BaseBlock current, Roughen options, WorldEditMasks.Bound masks) {
        boolean empty = air(current);
        if (empty ? !options.add() : !options.remove() || !masks.source().test(point)) return null;
        double probability = options.ratio() / (options.add() && options.remove() ? 200.0 : 100.0);
        if ((sample(point.x(), point.y(), point.z(), options.seed()) + 1) * .5 >= probability) return null;

        int solidFaces = 0;
        BaseBlock donor = null;
        for (var face : FACES) {
            var neighbor = point.add(face);
            if (!area.contains(neighbor)) return null;
            var block = blocks.getFullBlock(neighbor);
            if (!air(block)) {
                solidFaces++;
                if (empty && block.getNbtReference() == null && masks.source().test(neighbor)) donor = block;
            }
        }
        if (solidFaces == 0 || solidFaces == FACES.length) return null;
        if (empty) return solidFaces >= options.faces() ? donor : null;
        return FACES.length - solidFaces >= options.faces() ? BlockTypes.AIR.getDefaultState().toBaseBlock() : null;
    }

    static boolean hasExposedFace(Extent blocks, FaweWorldEditor.Area area, BlockVector3 point) {
        for (var face : FACES) {
            var adjacent = point.add(face);
            if (area.contains(adjacent) && !blocks.getBlock(adjacent).getBlockType().getMaterial().isSolid()) return true;
        }
        return false;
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

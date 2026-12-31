package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockTypes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;

/** Separable Gaussian smoothing over a bounded snapshot of the editable terrain. */
final class SmoothBrush {
    enum Mode { MELT, STABLE, GROW }

    record Options(double strength, int ratio, Mode mode, boolean fixEdges) {
        static Options read(JsonObject json, int radius) {
            double strength = json.get("smoothStrength").getAsDouble();
            int ratio = json.get("smoothRatio").getAsBigDecimal().intValueExact();
            if (radius > 24 || !Double.isFinite(strength) || strength < .75 || strength > 10 || ratio < 0 || ratio > 200)
                throw new IllegalArgumentException("Invalid Smooth radius, strength or block ratio");
            return new Options(strength, ratio, Mode.valueOf(json.get("smoothMode").getAsString()),
                    json.get("smoothFixEdges").getAsBoolean());
        }
    }

    record Morph(double strength, double threshold, boolean weld, boolean replace) {
        static Morph read(JsonObject json, int radius, boolean weld) {
            double strength = json.get("morphStrength").getAsDouble();
            double threshold = json.get("morphThreshold").getAsDouble();
            if (radius > 24 || !Double.isFinite(strength) || strength < .75 || strength > 10
                    || !Double.isFinite(threshold) || threshold < .01 || threshold > 1)
                throw new IllegalArgumentException("Invalid Weld or Melt radius, strength or threshold");
            return new Morph(strength, threshold, weld, weld && json.get("weldReplace").getAsBoolean());
        }
    }

    private record Candidate(BlockVector3 point, int cell, boolean solid, double score) {}

    private SmoothBrush() {}

    static void plan(Extent blocks, FaweWorldEditor.Area area, WorldEditMasks.Bound masks,
                     Map<BlockVector3, BaseBlock> changes, WorldBrushes.Shape shape,
                     BlockVector3 center, int radius, Options options) {
        int halo = (int) Math.ceil(options.strength() * 2);
        int edge = radius + halo;
        int side = 2 * edge + 1;
        int plane = side * side;
        int count = plane * side;
        float[] density = new float[count];
        float[] workspace = new float[count];
        var materials = new BaseBlock[count];
        int[] queue = new int[count];
        int seeds = 0;
        var low = center.add(-edge, -edge, -edge);
        for (int y = 0; y < side; y++) {
            for (int z = 0; z < side; z++) {
                for (int x = 0; x < side; x++) {
                    var point = low.add(x, y, z);
                    if (!area.contains(point)) continue;
                    var state = blocks.getFullBlock(point);
                    if (state.getBlockType().getMaterial().isAir()) continue;
                    int index = y * plane + z * side + x;
                    density[index] = 1;
                    if (state.getNbtReference() == null && masks.source().test(point)) {
                        materials[index] = state;
                        queue[seeds++] = index;
                    }
                }
            }
        }
        if (seeds == 0) return;

        double[] weights = weights(options.strength(), halo);
        blur(density, workspace, side, 1, weights, halo);
        blur(workspace, density, side, side, weights, halo);
        blur(density, workspace, side, plane, weights, halo);

        var candidates = new ArrayList<Candidate>();
        int solidCount = 0;
        for (int y = -radius; y <= radius; y++) {
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    if (!shape.contains(x, y, z, radius)) continue;
                    if (options.fixEdges() && onEdge(shape, x, y, z, radius)) continue;
                    var point = center.add(x, y, z);
                    if (!area.contains(point) || changes.containsKey(point) || !masks.destination().test(point)) continue;
                    var current = blocks.getFullBlock(point);
                    if (current.getNbtReference() != null) continue;
                    boolean solid = !current.getBlockType().getMaterial().isAir();
                    if (solid && !masks.source().test(point)) continue;
                    if (solid) solidCount++;
                    int cell = (y + edge) * plane + (z + edge) * side + x + edge;
                    candidates.add(new Candidate(point, cell, solid, workspace[cell]));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparing(Comparator.comparing(Candidate::solid).reversed()));
        int targetCount = options.ratio() <= 100 ? (int) Math.ceil(solidCount * options.ratio() / 100.0)
                : solidCount + (candidates.size() - solidCount) * (options.ratio() - 100) / 100;
        if (options.mode() != Mode.MELT) propagateMaterials(materials, queue, seeds, side);
        var air = BlockTypes.AIR.getDefaultState().toBaseBlock();
        for (int i = 0; i < candidates.size(); i++) {
            var candidate = candidates.get(i);
            if (radius == 1 && !candidate.point().equals(center)) continue;
            if (i < targetCount && !candidate.solid() && options.mode() != Mode.MELT) {
                changes.put(candidate.point(), materials[candidate.cell()]);
            } else if (i >= targetCount && candidate.solid() && options.mode() != Mode.GROW) {
                changes.put(candidate.point(), air);
            }
        }
    }

    static void morph(Extent blocks, FaweWorldEditor.Area area, WorldEditMasks.Bound masks,
                      Map<BlockVector3, BaseBlock> changes, WorldBrushes.Shape shape,
                      BlockVector3 center, int radius, Morph options, BaseBlock material) {
        int halo = (int) Math.ceil(options.strength() * 2);
        int edge = radius + halo;
        int side = edge * 2 + 1;
        int plane = side * side;
        var density = new float[side * plane];
        var workspace = new float[density.length];
        boolean any = false;
        for (int y = -radius; y <= radius; y++) {
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    if (!shape.contains(x, y, z, radius)) continue;
                    var point = center.add(x, y, z);
                    if (!area.contains(point) || !masks.source().test(point)) continue;
                    var state = blocks.getFullBlock(point);
                    if (state.getNbtReference() != null || state.getBlockType().getMaterial().isSolid() != options.weld()) continue;
                    density[(y + edge) * plane + (z + edge) * side + x + edge] = 1;
                    any = true;
                }
            }
        }
        if (!any) return;
        double[] weights = weights(options.strength(), halo);
        blur(density, workspace, side, 1, weights, halo);
        blur(workspace, density, side, side, weights, halo);
        blur(density, workspace, side, plane, weights, halo);
        var replacement = options.weld() ? material : BlockTypes.AIR.getDefaultState().toBaseBlock();
        for (int i = 0; i < workspace.length; i++) {
            if ((radius == 1 && i != workspace.length / 2) || workspace[i] < options.threshold()) continue;
            var point = center.add(i % side - edge, i / plane - edge, i / side % side - edge);
            if (!area.contains(point) || changes.containsKey(point) || !masks.destination().test(point)) continue;
            var state = blocks.getFullBlock(point);
            if (state.getNbtReference() != null) continue;
            if (options.weld() && !options.replace() && state.getBlockType().getMaterial().isSolid()) continue;
            if (!options.weld() && (state.getBlockType().getMaterial().isAir() || !masks.source().test(point))) continue;
            changes.put(point, replacement);
            if (changes.size() > 262_144)
                throw new IllegalArgumentException("This brush batch exceeds the world editor history capacity");
        }
    }

    private static boolean onEdge(WorldBrushes.Shape shape, int x, int y, int z, int radius) {
        return !shape.contains(x - 1, y, z, radius) || !shape.contains(x + 1, y, z, radius)
                || !shape.contains(x, y, z - 1, radius) || !shape.contains(x, y, z + 1, radius)
                || (shape != WorldBrushes.Shape.DISC
                && (!shape.contains(x, y - 1, z, radius) || !shape.contains(x, y + 1, z, radius)));
    }

    private static double[] weights(double strength, int halo) {
        var weights = new double[halo * 2 + 1];
        double total = 0;
        for (int offset = -halo; offset <= halo; offset++) {
            double weight = Math.exp(-offset * offset / (2 * strength * strength));
            weights[offset + halo] = weight;
            total += weight;
        }
        for (int i = 0; i < weights.length; i++) weights[i] /= total;
        return weights;
    }

    private static void blur(float[] input, float[] output, int side, int stride, double[] weights, int halo) {
        for (int index = 0; index < input.length; index++) {
            int coordinate = index / stride % side;
            int start = Math.max(-halo, -coordinate), end = Math.min(halo, side - 1 - coordinate);
            double sum = 0;
            for (int offset = start; offset <= end; offset++) sum += input[index + offset * stride] * weights[offset + halo];
            output[index] = (float) sum;
        }
    }

    private static void propagateMaterials(BaseBlock[] materials, int[] queue, int end, int side) {
        int plane = side * side;
        for (int start = 0; start < end; start++) {
            int index = queue[start];
            int x = index % side, z = index / side % side, y = index / plane;
            if (x > 0) end = propagate(materials, queue, end, index, index - 1);
            if (x + 1 < side) end = propagate(materials, queue, end, index, index + 1);
            if (z > 0) end = propagate(materials, queue, end, index, index - side);
            if (z + 1 < side) end = propagate(materials, queue, end, index, index + side);
            if (y > 0) end = propagate(materials, queue, end, index, index - plane);
            if (y + 1 < side) end = propagate(materials, queue, end, index, index + plane);
        }
    }

    private static int propagate(BaseBlock[] materials, int[] queue, int end, int source, int target) {
        if (materials[target] != null) return end;
        materials[target] = materials[source];
        queue[end++] = target;
        return end;
    }
}

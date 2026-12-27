package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.math.BlockVector3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;

/** Breadth-first fill and shortest leak search through eligible non-solid blocks. */
final class FloodBrush {
    private static final int MAX_POINTS = 32_768;

    record Options(int limit, boolean up, boolean down, boolean horizontal, boolean corners, boolean detectLeaks) {
        static Options read(JsonObject json) {
            int limit = json.get("limit").getAsBigDecimal().intValueExact();
            if (limit < 1 || limit > MAX_POINTS) throw new IllegalArgumentException("Invalid flood fill limit");
            return new Options(limit, json.get("up").getAsBoolean(), json.get("down").getAsBoolean(),
                    json.get("horizontal").getAsBoolean(), json.get("corners").getAsBoolean(),
                    json.get("detectLeaks").getAsBoolean());
        }
    }

    record Result(List<BlockVector3> points, List<BlockVector3> path, boolean limitReached) {}

    private FloodBrush() {}

    static Result find(Extent blocks, FaweWorldEditor.Area area, Predicate<BlockVector3> mask,
                       BlockVector3 start, Options options) {
        if (!passable(blocks, mask, start)) return new Result(List.of(), List.of(), false);

        var directions = directions(options);
        var queue = new ArrayDeque<BlockVector3>();
        var parents = new HashMap<BlockVector3, BlockVector3>();
        var points = new ArrayList<BlockVector3>();
        var region = blocks instanceof com.sk89q.worldedit.EditSession edit ? edit.getRegionExtent() : null;
        if (region != null && !region.contains(start)) return new Result(List.of(), List.of(), false);
        queue.add(start);
        parents.put(start, null);
        while (!queue.isEmpty()) {
            var point = queue.removeFirst();
            if (!options.detectLeaks()) points.add(point);
            for (var direction : directions) {
                var next = point.add(direction);
                if (!area.contains(next)) {
                    if (options.detectLeaks()) {
                        var path = new ArrayList<BlockVector3>();
                        for (var step = point; step != null; step = parents.get(step)) path.add(step);
                        return new Result(List.of(), path.reversed(), false);
                    }
                } else if ((region == null || region.contains(next)) && !parents.containsKey(next)
                        && passable(blocks, mask, next)) {
                    if (parents.size() >= options.limit()) {
                        if (options.detectLeaks()) return new Result(List.of(), List.of(), true);
                        continue;
                    }
                    parents.put(next, point);
                    queue.addLast(next);
                }
            }
        }
        return new Result(points, List.of(), false);
    }

    private static boolean passable(Extent blocks, Predicate<BlockVector3> mask, BlockVector3 point) {
        var block = blocks.getFullBlock(point);
        return block.getNbtReference() == null && !block.getBlockType().getMaterial().isSolid() && mask.test(point);
    }

    private static List<BlockVector3> directions(Options options) {
        var directions = new ArrayList<BlockVector3>();
        for (int y = -1; y <= 1; y++) {
            if ((y < 0 && !options.down()) || (y > 0 && !options.up())) continue;
            for (int z = -1; z <= 1; z++) {
                for (int x = -1; x <= 1; x++) {
                    int distance = Math.abs(x) + Math.abs(y) + Math.abs(z);
                    if (distance == 0 || ((x != 0 || z != 0) && !options.horizontal())) continue;
                    if (distance == 1 || options.corners()) directions.add(BlockVector3.at(x, y, z));
                }
            }
        }
        return directions;
    }
}

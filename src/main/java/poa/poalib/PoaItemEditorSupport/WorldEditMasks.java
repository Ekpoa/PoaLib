package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonObject;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.block.BlockCategory;
import com.sk89q.worldedit.world.block.BlockTypes;
import net.minecraft.core.BlockPos;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

record WorldEditMasks(ToolMask.Compiled source, ToolMask.Compiled destination, ToolMask.Bounds selection) {
    record Bound(Predicate<BlockVector3> source, Predicate<BlockVector3> destination) {}

    static WorldEditMasks read(JsonObject request) {
        if (!request.has("masks")) return new WorldEditMasks(null, null, null);
        var data = request.getAsJsonObject("masks");
        ToolMask.Bounds bounds = data.has("first") && data.has("second") ? new ToolMask.Bounds(
                minecraft(FaweWorldEditor.position(data.get("first"))),
                minecraft(FaweWorldEditor.position(data.get("second")))) : null;
        return new WorldEditMasks(compile(data, "source"), compile(data, "destination"), bounds);
    }

    private static ToolMask.Compiled compile(JsonObject masks, String key) {
        if (!masks.has(key)) return null;
        var rule = ToolMask.decode(masks.getAsJsonObject(key));
        return rule.kind == ToolMask.Kind.AND && rule.children.isEmpty() ? null : ToolMask.compile(rule);
    }

    Bound bind(Extent sourceExtent, Extent destinationExtent) {
        var context = new Blocks(destinationExtent);
        return new Bound(bind(source, sourceExtent == destinationExtent ? context : new Blocks(sourceExtent)),
                bind(destination, context));
    }

    private Predicate<BlockVector3> bind(ToolMask.Compiled rule, Blocks context) {
        if (rule == null) return ignored -> true;
        var check = rule.bind(context, selection);
        return point -> check.test(minecraft(point));
    }

    private static BlockPos minecraft(BlockVector3 point) {
        return new BlockPos(point.x(), point.y(), point.z());
    }

    private static BlockVector3 fawe(BlockPos point) {
        return BlockVector3.at(point.getX(), point.getY(), point.getZ());
    }

    private static final class Blocks implements ToolMask.Context {
        private final Extent extent;
        private final BlockVector3 min, max;
        private final Map<Long, Integer> heights = new HashMap<>();

        Blocks(Extent extent) {
            this.extent = extent;
            min = extent.getMinimumPoint();
            max = extent.getMaximumPoint();
        }

        private boolean valid(BlockPos point) {
            return point.getX() >= min.x() && point.getX() <= max.x() && point.getY() >= min.y()
                    && point.getY() <= max.y() && point.getZ() >= min.z() && point.getZ() <= max.z();
        }

        private com.sk89q.worldedit.world.block.BlockState state(BlockPos point) {
            return valid(point) ? extent.getBlock(fawe(point)) : BlockTypes.AIR.getDefaultState();
        }

        @Override
        public boolean matches(BlockPos point, String block) {
            var state = state(point);
            if (!block.startsWith("#")) return ToolMask.stateMatches(state.getAsString(), block);
            var category = BlockCategory.REGISTRY.get(block.substring(1));
            return category != null && category.contains(state);
        }

        @Override
        public boolean solid(BlockPos point) {
            return state(point).getBlockType().getMaterial().isMovementBlocker();
        }

        @Override
        public boolean sky(BlockPos point) {
            return point.getY() >= height(point);
        }

        @Override
        public boolean biome(BlockPos point, String biome) {
            return valid(point) && biome.equals(extent.getBiome(fawe(point)).id());
        }

        @Override
        public int height(BlockPos point) {
            long key = (long) point.getX() << 32 | point.getZ() & 0xffffffffL;
            return heights.computeIfAbsent(key, ignored -> {
                if (point.getX() < min.x() || point.getX() > max.x() || point.getZ() < min.z() || point.getZ() > max.z())
                    return min.y();
                for (int y = max.y(); y >= min.y(); y--) {
                    if (solid(new BlockPos(point.getX(), y, point.getZ()))) return y;
                }
                return min.y();
            });
        }
    }
}

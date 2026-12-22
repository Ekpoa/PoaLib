package poa.poalib.PoaItemEditorSupport.building;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

import static poa.poalib.PoaItemEditorSupport.building.BlockProperties.*;

/**
 * Spatial sculpting without a property cursor. Each shape is a mask of eight
 * half-block cells; a click on a face adds the empty cell in front of that
 * face or removes the occupied cell behind an exterior face.
 */
final class StairSculpt {
    private static final int LOWER = 0x0F;
    private static final int UPPER = 0xF0;
    private static final int FULL = LOWER | UPPER;
    private static final double HIT_TOLERANCE = 1.0e-4;
    private static final double DISTANCE_TOLERANCE = 1.0e-9;

    private static final Direction[] HORIZONTAL = {
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST
    };
    private static final String[] SHAPES = {
            "straight", "inner_left", "inner_right", "outer_left", "outer_right"
    };

    private record Shape(int mask, String half, Direction facing, String shape) {}

    private record Surface(int occupied, int empty) {}

    private record Candidate(Shape shape, int changes, double distance, boolean keepsFacing) {}

    private static final List<Shape> STAIR_SHAPES = stairShapes();

    private StairSculpt() {}

    static BlockState edit(BlockState state, Block full, Block stair, Block slab, TinkerRules.Point hit) {
        int before = occupied(state, full, stair, slab);
        if (before <= 0) return state;

        Surface surface = findSurface(before, hit);
        if (surface == null) return state;

        boolean adding = surface.empty() != 0;
        int selected = adding ? surface.empty() : surface.occupied();
        int requested = adding ? before | selected : before & ~selected;

        List<Shape> available = new ArrayList<>(STAIR_SHAPES.size() + 3);
        if (full != null || slab != null) available.add(new Shape(FULL, null, null, null));
        if (slab != null) {
            available.add(new Shape(LOWER, "bottom", null, null));
            available.add(new Shape(UPPER, "top", null, null));
        }
        if (stair != null) available.addAll(STAIR_SHAPES);

        Candidate best = null;
        String facing = get(state, "facing");
        for (Shape shape : available) {
            int mask = shape.mask();

            // Respect the intent of the click. Never add material on a carve or
            // remove material on a fill. The selected cell must actually change.
            if (adding) {
                if ((mask & requested) != requested) continue;
            } else {
                if ((mask & ~requested) != 0) continue;
            }

            if (mask == before) continue;
            int extra = mask ^ requested;
            int changes = Integer.bitCount(extra);
            double distance = distanceToCells(extra, hit);
            boolean keepsFacing = shape.facing() != null && facing.equals(shape.facing().getName());
            Candidate candidate = new Candidate(shape, changes, distance, keepsFacing);
            if (better(candidate, best)) best = candidate;
        }

        // Removing the sole remaining complete horizontal half, for example,
        // may be impossible without filling other cells or deleting the block.
        return best == null ? state : apply(state, full, stair, slab, best.shape());
    }

    private static boolean better(Candidate candidate, Candidate best) {
        if (best == null) return true;
        if (candidate.changes() != best.changes()) return candidate.changes() < best.changes();

        // When an exact octant edit would create a disconnected diagonal pair,
        // use the closest extra cell(s), determined by the actual click.
        double difference = candidate.distance() - best.distance();
        if (Math.abs(difference) > DISTANCE_TOLERANCE) return difference < 0;

        // Equivalent left/right corner states may render identically. Keep the
        // existing facing where possible rather than arbitrarily changing it.
        return candidate.keepsFacing() && !best.keepsFacing();
    }

    private static double distanceToCells(int cells, TinkerRules.Point hit) {
        double distance = 0.0;
        for (int index = 0; index < 8; index++) {
            if ((cells & (1 << index)) != 0) distance += cellDistance(index, hit);
        }
        return distance;
    }

    private static double cellDistance(int index, TinkerRules.Point hit) {
        double x = (((index & 1) != 0) ? .75 : .25) - hit.x();
        double y = (((index & 4) != 0) ? .75 : .25) - hit.y();
        double z = (((index & 2) != 0) ? .75 : .25) - hit.z();
        return x * x + y * y + z * z;
    }

    private static Surface findSurface(int mask, TinkerRules.Point hit) {
        if (!Double.isFinite(hit.x()) || !Double.isFinite(hit.y()) || !Double.isFinite(hit.z())) return null;

        int dx = hit.face().getStepX();
        int dy = hit.face().getStepY();
        int dz = hit.face().getStepZ();

        Surface best = null;
        double bestDistance = Double.POSITIVE_INFINITY;

        // Search the actually exposed faces, not just the octant selected by
        // rounding. This also handles shared edges and tiny network rounding
        // errors when a ray lands directly on a half-block boundary.
        for (int index = 0; index < 8; index++) {
            int bit = 1 << index;
            if ((mask & bit) == 0) continue;

            int x = index & 1;
            int y = (index >>> 2) & 1;
            int z = (index >>> 1) & 1;
            if (!onFace(hit.x(), x, dx) || !onFace(hit.y(), y, dy)
                    || !onFace(hit.z(), z, dz)) continue;

            int nx = x + dx;
            int ny = y + dy;
            int nz = z + dz;
            int neighbor = 0;
            if (nx >= 0 && nx < 2 && ny >= 0 && ny < 2 && nz >= 0 && nz < 2) {
                neighbor = 1 << (nx | (nz << 1) | (ny << 2));
                if ((mask & neighbor) != 0) continue; // Hidden face.
            }

            double distance = cellDistance(index, hit);
            if (distance < bestDistance) {
                best = new Surface(bit, neighbor);
                bestDistance = distance;
            }
        }
        return best;
    }

    private static boolean onFace(double coordinate, int cell, int normal) {
        double min = cell * .5;
        double max = min + .5;
        if (normal != 0) {
            double plane = normal > 0 ? max : min;
            return Math.abs(coordinate - plane) <= HIT_TOLERANCE;
        }
        return coordinate >= min - HIT_TOLERANCE && coordinate <= max + HIT_TOLERANCE;
    }

    private static List<Shape> stairShapes() {
        List<Shape> result = new ArrayList<>(40);
        for (Direction facing : HORIZONTAL) {
            for (String shape : SHAPES) {
                int step = stepMask(facing, shape);
                result.add(new Shape(LOWER | (step << 4), "bottom", facing, shape));
                result.add(new Shape(UPPER | step, "top", facing, shape));
            }
        }
        return List.copyOf(result);
    }

    private static BlockState apply(BlockState state, Block full, Block stair, Block slab, Shape shape) {
        if (shape.mask() == FULL) {
            if (full != null) return set(convert(state, full), "waterlogged", "false");
            // Slab-only materials without a distinct base block retain their
            // own double-slab state rather than changing material.
            return set(set(convert(state, slab), "type", "double"), "waterlogged", "false");
        }
        if (shape.facing() == null) return set(convert(state, slab), "type", shape.half());
        BlockState result = convert(state, stair);
        result = set(result, "half", shape.half());
        result = set(result, "facing", shape.facing().getName());
        return set(result, "shape", shape.shape());
    }

    private static int occupied(BlockState state, Block full, Block stair, Block slab) {
        if (state.getBlock() == full) return FULL;
        if (state.getBlock() == slab) {
            return switch (get(state, "type")) {
                case "bottom" -> LOWER;
                case "top" -> UPPER;
                case "double" -> FULL;
                default -> -1;
            };
        }
        if (state.getBlock() != stair) return -1;

        Direction facing = horizontal(get(state, "facing"));
        if (facing == null) return -1;
        int step = stepMask(facing, get(state, "shape"));
        if (step < 0) return -1;
        return switch (get(state, "half")) {
            case "bottom" -> LOWER | (step << 4);
            case "top" -> UPPER | step;
            default -> -1;
        };
    }

    // Quadrants: NW=1, NE=2, SW=4, SE=8. Facing points toward the
    // full-height side; the corner direction is relative to that facing.
    private static int sideMask(Direction facing) {
        return switch (facing) {
            case NORTH -> 0b0011;
            case EAST -> 0b1010;
            case SOUTH -> 0b1100;
            case WEST -> 0b0101;
            default -> 0;
        };
    }

    private static int stepMask(Direction facing, String shape) {
        int front = sideMask(facing);
        int left = sideMask(facing.getCounterClockWise());
        int right = sideMask(facing.getClockWise());
        return switch (shape) {
            case "straight" -> front;
            case "inner_left" -> front | left;
            case "inner_right" -> front | right;
            case "outer_left" -> front & left;
            case "outer_right" -> front & right;
            default -> -1;
        };
    }

    private static Direction horizontal(String name) {
        for (Direction direction : HORIZONTAL) {
            if (direction.getName().equals(name)) return direction;
        }
        return null;
    }

    private static BlockState convert(BlockState state, Block target) {
        return state.getBlock() == target ? state : variant(state, id(target.defaultBlockState()));
    }
}

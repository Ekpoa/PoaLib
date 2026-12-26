package poa.poalib.PoaItemEditorSupport;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.FrontAndTop;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;

/** Each signed component names the source axis for one destination axis. */
record BoxOrientation(int x, int y, int z) {
    static final BoxOrientation IDENTITY = new BoxOrientation(1, 2, 3);

    BoxOrientation {
        if (x < -3 || x == 0 || x > 3 || y < -3 || y == 0 || y > 3 || z < -3 || z == 0 || z > 3
                || Math.abs(x) == Math.abs(y) || Math.abs(x) == Math.abs(z) || Math.abs(y) == Math.abs(z))
            throw new IllegalArgumentException("Invalid box orientation");
    }

    private boolean mirroredHorizontally() {
        return Math.abs(x) == 1 ? x * z < 0 : x * z > 0;
    }

    BlockPos dimensions(int width, int height, int length) {
        return new BlockPos(extent(x, width, height, length), extent(y, width, height, length),
                extent(z, width, height, length));
    }

    BlockPos position(int a, int b, int c, int width, int height, int length) {
        return new BlockPos(coordinate(x, a, b, c, width, height, length),
                coordinate(y, a, b, c, width, height, length), coordinate(z, a, b, c, width, height, length));
    }

    private static int extent(int basis, int a, int b, int c) {
        return switch (Math.abs(basis)) {
            case 1 -> a;
            case 2 -> b;
            default -> c;
        };
    }

    private static int component(int basis, int a, int b, int c) {
        return Integer.signum(basis) * extent(basis, a, b, c);
    }

    private static int coordinate(int basis, int a, int b, int c, int width, int height, int length) {
        int value = extent(basis, a, b, c);
        return basis > 0 ? value : extent(basis, width, height, length) - 1 - value;
    }

    private Direction direction(Direction source) {
        int dx = component(x, source.getStepX(), source.getStepY(), source.getStepZ());
        int dy = component(y, source.getStepX(), source.getStepY(), source.getStepZ());
        int dz = component(z, source.getStepX(), source.getStepY(), source.getStepZ());
        if (dx != 0) return dx < 0 ? Direction.WEST : Direction.EAST;
        if (dy != 0) return dy < 0 ? Direction.DOWN : Direction.UP;
        return dz < 0 ? Direction.NORTH : Direction.SOUTH;
    }

    BlockState state(BlockState original) {
        BlockState rotated = original;
        var properties = original.getBlock().getStateDefinition();
        for (var property : original.getProperties()) {
            var value = original.getValue(property);
            if (value instanceof Direction facing) {
                rotated = with(rotated, property, direction(facing));
            } else if (value instanceof Direction.Axis axis) {
                rotated = with(rotated, property, direction(Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE)).getAxis());
            } else if (value instanceof FrontAndTop orientation) {
                var mapped = FrontAndTop.fromFrontAndTop(direction(orientation.front()), direction(orientation.top()));
                if (mapped == null) return original;
                rotated = with(rotated, property, mapped);
            } else if (value instanceof Half half) {
                if (y != -2) return original;
                rotated = with(rotated, property, half == Half.TOP ? Half.BOTTOM : Half.TOP);
            } else if (value instanceof AttachFace face) {
                if (y != -2) return original;
                rotated = with(rotated, property, switch (face) {
                    case CEILING -> AttachFace.FLOOR;
                    case FLOOR -> AttachFace.CEILING;
                    case WALL -> AttachFace.WALL;
                });
            } else if (value instanceof StairsShape shape) {
                if (y != -2) return original;
                if (mirroredHorizontally()) {
                    rotated = with(rotated, property, switch (shape) {
                        case STRAIGHT -> StairsShape.STRAIGHT;
                        case INNER_LEFT -> StairsShape.INNER_RIGHT;
                        case INNER_RIGHT -> StairsShape.INNER_LEFT;
                        case OUTER_LEFT -> StairsShape.OUTER_RIGHT;
                        case OUTER_RIGHT -> StairsShape.OUTER_LEFT;
                    });
                }
            } else if (value instanceof SlabType slab) {
                if (slab != SlabType.DOUBLE) {
                    if (y != -2) return original;
                    rotated = with(rotated, property, slab == SlabType.TOP ? SlabType.BOTTOM : SlabType.TOP);
                }
            } else {
                String name = property.getName();
                Direction face = Direction.byName(name);
                if (face != null) {
                    var mapped = properties.getProperty(direction(face).getName());
                    if (mapped == null) return original;
                    rotated = with(rotated, mapped, value);
                } else if (name.equals("half") || name.equals("face") || name.equals("shape") || name.equals("rotation")
                        || name.equals("attachment") || name.equals("hanging") || name.equals("part")
                        || name.equals("orientation") || (name.equals("type") && original.hasBlockEntity())) {
                    // These states can depend on world up or other blocks in the original structure.
                    return original;
                }
            }
            if (rotated == null) return original;
        }
        return rotated;
    }

    private static <T extends Comparable<T>> BlockState with(BlockState state, Property<T> property, Comparable<?> value) {
        for (T allowed : property.getPossibleValues()) {
            if (allowed.equals(value)) return state.setValue(property, allowed);
        }
        return null;
    }
}

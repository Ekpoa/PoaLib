package poa.poalib.PoaItemEditorSupport;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/** The Axiom built-in rule blocks, shared by the client preview and authoritative edit. */
public final class ToolMask {
    public enum Kind {
        AND("AND", ""), OR("OR", ""), NOT("NOT", ""), OFFSET("Offset", "0 0 0"),
        BLOCK("Block", "minecraft:stone"), ABOVE("Above", "minecraft:air"), BELOW("Below", "minecraft:dirt"),
        NEAR("Near", "2 minecraft:water"), NEIGHBOR("Neighbor", "minecraft:air"),
        ADJACENT("Adjacent", "minecraft:air"), X("X", ">= 0"), Y("Y", ">= 64"), Z("Z", ">= 0"),
        ANGLE("Angle", "45 10"), SELECTED("In selection", ""), SKY("Can see sky", ""),
        SURFACE("Surface", ""), BIOME("Biome", "minecraft:plains");

        public final String title, initial;

        Kind(String title, String initial) {
            this.title = title;
            this.initial = initial;
        }

        public boolean group() {
            return this == AND || this == OR || this == NOT || this == OFFSET;
        }

        public boolean blockRule() {
            return this == BLOCK || this == ABOVE || this == BELOW || this == NEAR || this == NEIGHBOR || this == ADJACENT;
        }
    }

    public static final class Rule {
        public final Kind kind;
        public String input;
        public final List<Rule> children = new ArrayList<>();

        public Rule(Kind kind) {
            this.kind = kind;
            input = kind.initial;
        }

        public JsonObject encode() {
            var value = new JsonObject();
            value.addProperty("kind", kind.name());
            value.addProperty("value", input);
            var nested = new JsonArray();
            children.forEach(child -> nested.add(child.encode()));
            value.add("rules", nested);
            return value;
        }
    }

    public interface Context {
        boolean matches(BlockPos point, String block);
        boolean solid(BlockPos point);
        boolean sky(BlockPos point);
        boolean biome(BlockPos point, String biome);
        int height(BlockPos point);
    }

    public record Bounds(BlockPos first, BlockPos second) {
        boolean contains(BlockPos p) {
            return p.getX() >= Math.min(first.getX(), second.getX()) && p.getX() <= Math.max(first.getX(), second.getX())
                    && p.getY() >= Math.min(first.getY(), second.getY()) && p.getY() <= Math.max(first.getY(), second.getY())
                    && p.getZ() >= Math.min(first.getZ(), second.getZ()) && p.getZ() <= Math.max(first.getZ(), second.getZ());
        }
    }

    private interface Check {
        boolean test(Context context, Bounds bounds, BlockPos pos);
    }

    public record Compiled(Check root) {
        public Predicate<BlockPos> bind(Context context, Bounds bounds) {
            return point -> root.test(context, bounds, point);
        }
    }

    private static final Direction[] NEIGHBORS = Direction.values();
    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

    public static Rule decode(JsonObject value) {
        return decode(value, 0, new int[]{0});
    }

    private static Rule decode(JsonObject value, int depth, int[] total) {
        if (depth > 12 || ++total[0] > 80) throw new IllegalArgumentException("Tool mask has too many nested rules");
        var rule = new Rule(Kind.valueOf(value.get("kind").getAsString()));
        rule.input = value.get("value").getAsString();
        if (rule.input.length() > 256) throw new IllegalArgumentException("Mask value is too long");
        for (var child : value.getAsJsonArray("rules")) rule.children.add(decode(child.getAsJsonObject(), depth + 1, total));
        if (!rule.kind.group() && !rule.children.isEmpty()) throw new IllegalArgumentException("Only logic blocks contain rules");
        return rule;
    }

    public static Compiled compile(Rule rule) {
        return new Compiled(build(rule, 0, new int[]{0}));
    }

    private static Check build(Rule rule, int depth, int[] total) {
        if (depth > 12 || ++total[0] > 80) throw new IllegalArgumentException("Tool mask has too many nested rules");
        String input = rule.input.strip().toLowerCase(Locale.ROOT);
        String[] fields = input.split("[,\\s]+");
        var checks = new ArrayList<Check>();
        for (var child : rule.children) checks.add(build(child, depth + 1, total));
        return switch (rule.kind) {
            case AND -> (ctx, bounds, point) -> all(checks, ctx, bounds, point);
            case OR -> (ctx, bounds, point) -> any(checks, ctx, bounds, point);
            case NOT -> (ctx, bounds, point) -> !all(checks, ctx, bounds, point);
            case OFFSET -> {
                int[] offset = numbers(fields, 3, -64, 64);
                yield (ctx, bounds, point) -> all(checks, ctx, bounds, point.offset(offset[0], offset[1], offset[2]));
            }
            case SELECTED -> (ctx, bounds, point) -> bounds != null && bounds.contains(point);
            case SKY -> (ctx, bounds, point) -> ctx.sky(point);
            case SURFACE -> (ctx, bounds, point) -> {
                if (!ctx.solid(point)) return false;
                for (Direction direction : NEIGHBORS) if (!ctx.solid(point.relative(direction))) return true;
                return false;
            };
            case X, Y, Z -> {
                if (fields.length != 2 || !List.of("=", "!=", "<", ">", "<=", ">=").contains(fields[0]))
                    throw new IllegalArgumentException("Use a coordinate comparison such as >= 64");
                int value = numbers(new String[]{fields[1]}, 1, -30_000_000, 30_000_000)[0];
                yield (ctx, bounds, point) -> compare(switch (rule.kind) {
                    case X -> point.getX();
                    case Y -> point.getY();
                    default -> point.getZ();
                }, fields[0], value);
            }
            case ANGLE -> {
                boolean comparison = fields.length == 2 && List.of("=", "!=", "<", ">", "<=", ">=").contains(fields[0]);
                int[] range = comparison ? numbers(new String[]{fields[1]}, 1, -90, 90) : numbers(fields, 2, -90, 90);
                if (!comparison && range[1] < 0) throw new IllegalArgumentException("Angle range must be non-negative");
                yield (ctx, bounds, point) -> {
                    // Axiom MaskContext.getAngleVector and AngleMaskElement.test.
                    int dirX = 0, dirY = 0, dirZ = 0;
                    for (int x = -2; x <= 2; x++) for (int y = -2; y <= 2; y++) for (int z = -2; z <= 2; z++) {
                        if (ctx.solid(point.offset(x, y, z))) {
                            dirX -= x;
                            dirY -= y;
                            dirZ -= z;
                        }
                    }
                    if (dirX == 0 && dirY == 0 && dirZ == 0) return false;
                    int angle = (int) Math.round(Math.toDegrees(Math.atan2(dirY, Math.hypot(dirX, dirZ))));
                    return comparison ? compare(angle, fields[0], range[0]) : Math.abs(angle - range[0]) <= range[1];
                };
            }
            case BIOME -> {
                String name = identifier(input);
                yield (ctx, bounds, point) -> ctx.biome(point, name);
            }
            case NEAR -> {
                int space = input.indexOf(' ');
                if (space < 0) throw new IllegalArgumentException("Use a radius and block, such as 2 minecraft:water");
                int radius = numbers(new String[]{input.substring(0, space)}, 1, 1, 8)[0];
                String pattern = block(input.substring(space + 1).strip());
                yield (ctx, bounds, point) -> {
                    for (int x = -radius; x <= radius; x++) for (int y = -radius; y <= radius; y++)
                        for (int z = -radius; z <= radius; z++)
                            if (x * x + y * y + z * z <= radius * radius && ctx.matches(point.offset(x, y, z), pattern))
                                return true;
                    return false;
                };
            }
            default -> {
                String pattern = block(input);
                yield switch (rule.kind) {
                    case BLOCK -> (ctx, bounds, point) -> ctx.matches(point, pattern);
                    case ABOVE -> (ctx, bounds, point) -> ctx.matches(point.above(), pattern);
                    case BELOW -> (ctx, bounds, point) -> ctx.matches(point.below(), pattern);
                    case NEIGHBOR, ADJACENT -> (ctx, bounds, point) -> {
                        for (Direction direction : rule.kind == Kind.NEIGHBOR ? NEIGHBORS : HORIZONTAL)
                            if (ctx.matches(point.relative(direction), pattern)) return true;
                        return false;
                    };
                    default -> throw new IllegalArgumentException("Unknown block rule");
                };
            }
        };
    }

    private static boolean all(List<Check> rules, Context context, Bounds bounds, BlockPos point) {
        for (Check child : rules) if (!child.test(context, bounds, point)) return false;
        return true;
    }

    private static boolean any(List<Check> rules, Context context, Bounds bounds, BlockPos point) {
        for (Check child : rules) if (child.test(context, bounds, point)) return true;
        return false;
    }

    private static boolean compare(int coordinate, String operator, int value) {
        return switch (operator) {
            case "=" -> coordinate == value;
            case "!=" -> coordinate != value;
            case "<" -> coordinate < value;
            case ">" -> coordinate > value;
            case "<=" -> coordinate <= value;
            default -> coordinate >= value;
        };
    }

    private static int[] numbers(String[] values, int count, int minimum, int maximum) {
        if (values.length != count) throw new IllegalArgumentException("Use " + count + " integers");
        int[] result = new int[count];
        for (int i = 0; i < count; i++) {
            try {
                result[i] = Integer.parseInt(values[i]);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("Use whole numbers in the mask", error);
            }
            if (result[i] < minimum || result[i] > maximum)
                throw new IllegalArgumentException("Mask number is outside " + minimum + " to " + maximum);
        }
        return result;
    }

    private static String block(String value) {
        String pattern = value.strip();
        if (!pattern.matches("#?[a-z0-9_:.\\-/]+(\\[[a-z0-9_=,.-]+\\])?"))
            throw new IllegalArgumentException("Use a block ID, tag, or block state");
        boolean tag = pattern.startsWith("#");
        int properties = pattern.indexOf('[');
        if (tag && properties >= 0) throw new IllegalArgumentException("Block tags cannot specify block state properties");
        String base = properties < 0 ? pattern : pattern.substring(0, properties);
        return (tag ? "#" : "") + identifier(base.substring(tag ? 1 : 0)) + (properties < 0 ? "" : pattern.substring(properties));
    }

    private static String identifier(String value) {
        if (!value.matches("(?:[a-z0-9_.-]+:)?[a-z0-9_/.-]+"))
            throw new IllegalArgumentException("Invalid block, tag or biome ID");
        return value.indexOf(':') < 0 ? "minecraft:" + value : value;
    }

    public static boolean stateMatches(String state, String pattern) {
        int start = pattern.indexOf('[');
        int stateStart = state.indexOf('[');
        String id = stateStart < 0 ? state : state.substring(0, stateStart);
        if (start < 0) return id.equals(pattern);
        if (stateStart < 0 || !id.equals(pattern.substring(0, start))) return false;
        String actual = "," + state.substring(stateStart + 1, state.length() - 1) + ",";
        for (String property : pattern.substring(start + 1, pattern.length() - 1).split(","))
            if (!actual.contains("," + property + ",")) return false;
        return true;
    }
}

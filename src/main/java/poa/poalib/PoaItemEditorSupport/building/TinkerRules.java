package poa.poalib.PoaItemEditorSupport.building;

import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static poa.poalib.PoaItemEditorSupport.building.BlockProperties.*;

/** Independent, spatial rules. No property-selection cursor or debug-stick mode is used. */
final class TinkerRules {
    private static final Map<String, String> SPECIAL_BASES = Map.ofEntries(
            Map.entry("brick", "bricks"), Map.entry("stone_brick", "stone_bricks"),
            Map.entry("mossy_stone_brick", "mossy_stone_bricks"), Map.entry("nether_brick", "nether_bricks"),
            Map.entry("red_nether_brick", "red_nether_bricks"), Map.entry("end_stone_brick", "end_stone_bricks"),
            Map.entry("prismarine_brick", "prismarine_bricks"), Map.entry("mud_brick", "mud_bricks"),
            Map.entry("polished_blackstone_brick", "polished_blackstone_bricks"),
            Map.entry("deepslate_brick", "deepslate_bricks"), Map.entry("deepslate_tile", "deepslate_tiles"),
            Map.entry("tuff_brick", "tuff_bricks"), Map.entry("resin_brick", "resin_bricks"),
            Map.entry("quartz", "quartz_block"), Map.entry("purpur", "purpur_block"),
            Map.entry("bamboo_mosaic", "bamboo_mosaic"), Map.entry("petrified_oak", "oak_planks"));

    record Point(double x, double y, double z, Direction face) {
        static Point at(BlockHitResult hit) {
            var pos = hit.getBlockPos();
            var h = hit.getLocation();
            return new Point(h.x - pos.getX(), h.y - pos.getY(), h.z - pos.getZ(), hit.getDirection());
        }

        boolean vertical() { return face.getAxis().isVertical(); }
        boolean center() { return Math.abs(x - .5) < .18 && Math.abs(z - .5) < .18; }
        boolean sideCenter() {
            return Math.abs(y - .5) < .2 && (face.getAxis() == Direction.Axis.X
                    ? Math.abs(z - .5) < .22 : Math.abs(x - .5) < .22);
        }

        Direction edge() {
            double dx = x - .5, dz = z - .5;
            if (Math.max(Math.abs(dx), Math.abs(dz)) < .12 && !vertical()) return face;
            return Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST)
                    : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
        }

        String side() { return edge().getName(); }
        boolean upper() { return y >= .5; }
    }

    private record Family(Block full, Block stair, Block slab) {}

    private TinkerRules() {}

    static boolean potPattern(BlockState state, ItemStack held, Point point) {
        return path(state).equals("decorated_pot") && itemId(held).endsWith("_pottery_sherd") && !point.vertical();
    }

    static BlockState resolve(BlockState state, ItemStack held, Point point) {
        String id = path(state);
        String item = itemId(held);
        if (!held.isEmpty()) return heldRule(state, id, item, point);

        // Hit geometry selects the connection directly, even on a projecting arm.
        if (id.endsWith("_wall") && has(state, "up")) {
            if (point.vertical() && point.center()) return toggle(state, "up");
            return cycle(state, point.side(), "none", "low", "tall");
        }
        if (id.endsWith("_fence") || id.endsWith("_pane") || id.equals("iron_bars")
                || id.equals("chorus_plant")) {
            if (id.equals("chorus_plant") && point.vertical() && point.center())
                return toggle(state, point.face().getName());
            return toggle(state, point.side());
        }
        if (id.endsWith("_fence_gate"))
            return point.vertical() ? toggle(state, "in_wall") : direction(state, "facing", point);
        if (id.equals("iron_door") || id.equals("iron_trapdoor")) return toggle(state, "open");
        if (id.equals("piston") || id.equals("sticky_piston"))
            return point.face().getName().equals(get(state, "facing")) ? toggle(state, "extended") : direction(state, "facing", point);
        if (id.equals("observer"))
            return point.face().getName().equals(get(state, "facing")) ? toggle(state, "powered") : direction(state, "facing", point);
        if (id.equals("end_portal_frame")) return point.vertical() ? toggle(state, "eye") : direction(state, "facing", point);
        if (id.equals("furnace") || id.equals("blast_furnace") || id.equals("smoker"))
            return point.face().getName().equals(get(state, "facing")) ? toggle(state, "lit") : direction(state, "facing", point);
        if (id.equals("carved_pumpkin") || id.equals("jack_o_lantern"))
            return point.vertical() || point.face().getName().equals(get(state, "facing"))
                    ? variant(state, id.equals("carved_pumpkin") ? "jack_o_lantern" : "carved_pumpkin")
                    : direction(state, "facing", point);
        if (id.equals("brewing_stand")) {
            // The three bottle positions form a triangle around the stand.
            double x = point.x() - .5, z = point.z() - .5;
            int slot = z < -.12 ? 0 : x >= 0 ? 1 : 2;
            return toggle(state, "has_bottle_" + slot);
        }
        if (id.equals("farmland")) return cycle(state, "moisture");
        if (id.equals("scaffolding")) return toggle(state, "bottom");
        if (id.equals("small_amethyst_bud") || id.equals("medium_amethyst_bud") ||
                id.equals("large_amethyst_bud") || id.equals("amethyst_cluster")) {
            return variant(state, switch (id) {
                case "small_amethyst_bud" -> "medium_amethyst_bud";
                case "medium_amethyst_bud" -> "large_amethyst_bud";
                case "large_amethyst_bud" -> "amethyst_cluster";
                default -> "small_amethyst_bud";
            });
        }
        if (id.equals("lectern")) return point.vertical() ? toggle(state, "has_book") : direction(state, "facing", point);
        if (id.equals("cave_vines") || id.equals("cave_vines_plant")) return toggle(state, "berries");
        if (id.equals("bamboo")) return point.vertical() ? cycle(state, "leaves") : cycle(state, "age");
        if (id.equals("cauldron") || id.equals("water_cauldron") || id.equals("lava_cauldron")
                || id.equals("powder_snow_cauldron")) {
            if (id.equals("cauldron")) return set(variant(state, "water_cauldron"), "level", "1");
            if (id.equals("water_cauldron") || id.equals("powder_snow_cauldron")) {
                if (!get(state, "level").equals("3")) return cycle(state, "level");
            }
            return variant(state, "cauldron");
        }
        if (id.equals("composter")) return cycle(state, "level");
        if (id.equals("bee_nest") || id.equals("beehive"))
            return point.vertical() ? cycle(state, "honey_level") : direction(state, "facing", point);
        if (id.equals("cake") || id.endsWith("_candle_cake")) return cycle(state, "bites");
        if (id.endsWith("lantern")) return toggle(state, "hanging");
        if (id.equals("rail") || id.endsWith("_rail")) {
            if (!point.vertical() && has(state, "powered") && point.sideCenter()) return toggle(state, "powered");
            return cycle(state, "shape");
        }
        if (id.equals("snow")) return cycle(state, "layers");
        if (id.equals("turtle_egg")) return point.vertical() ? cycle(state, "eggs") : cycle(state, "hatch");
        if (id.equals("suspicious_sand") || id.equals("suspicious_gravel"))
            return variant(state, id.equals("suspicious_sand") ? "suspicious_gravel" : "suspicious_sand");
        if (id.equals("grass_block") || id.equals("dirt_path"))
            return variant(state, id.equals("grass_block") ? "dirt_path" : "grass_block");
        if (id.equals("azalea") || id.equals("flowering_azalea"))
            return variant(state, id.equals("azalea") ? "flowering_azalea" : "azalea");
        if (id.equals("short_grass") || id.equals("fern")) return variant(state, id.equals("fern") ? "large_fern" : "tall_grass");
        if (id.equals("tall_grass") || id.equals("large_fern")) return variant(state, id.equals("large_fern") ? "fern" : "short_grass");
        if (id.equals("water") || id.equals("lava")) return cycle(state, "level");
        if (id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem")
                || id.endsWith("_hyphae") || id.endsWith("bamboo_block")) {
            if (has(state, "axis")) {
                if (point.face().getAxis().getName().equals(get(state, "axis")))
                    return variant(state, id.startsWith("stripped_") ? id.substring(9) : "stripped_" + id);
                return set(state, "axis", point.face().getAxis().getName());
            }
        }
        Family family = family(state);
        if (family != null) {
            BlockState converted = sculpt(state, family, point);
            if (converted != state) return converted;
        }
        if (has(state, "rotation")) return cycle(state, "rotation");
        if (has(state, "facing")) {
            if (point.vertical() || point.face().getName().equals(get(state, "facing"))) {
                for (String key : List.of("lit", "powered", "open"))
                    if (has(state, key)) return toggle(state, key);
            }
            return direction(state, "facing", point);
        }
        if (has(state, "axis")) {
            BlockState next = set(state, "axis", point.face().getAxis().getName());
            return next == state ? cycle(state, "axis") : next;
        }
        for (String key : List.of("age", "lit", "powered"))
            if (has(state, key)) return cycle(state, key);
        return state;
    }

    private static BlockState heldRule(BlockState state, String id, String item, Point point) {
        if (item.equals("minecraft:moss_block")) {
            return variant(state, switch (id) {
                case "stone" -> "mossy_cobblestone";
                case "cobblestone", "cobblestone_wall", "cobblestone_stairs", "cobblestone_slab",
                     "stone_bricks", "stone_brick_wall", "stone_brick_stairs", "stone_brick_slab" -> "mossy_" + id;
                default -> id;
            });
        }
        if (item.equals("minecraft:shears") && id.startsWith("mossy_")) return variant(state, id.substring(6));
        if (item.equals("minecraft:clock") && id.contains("copper")) {
            boolean waxed = id.startsWith("waxed_");
            String bare = waxed ? id.substring(6) : id;
            String next = bare.startsWith("exposed_") ? "weathered_" + bare.substring(8)
                    : bare.startsWith("weathered_") ? "oxidized_" + bare.substring(10)
                    : bare.startsWith("oxidized_") ? bare.substring(9) : "exposed_" + bare;
            if (bare.equals("copper_block")) next = "exposed_copper";
            if (bare.equals("oxidized_copper")) next = "copper_block";
            return variant(state, (waxed ? "waxed_" : "") + next);
        }
        if (id.equals("flower_pot") || id.startsWith("potted_")) {
            String plant = item.substring(item.indexOf(':') + 1);
            return variant(state, "potted_" + plant);
        }
        return state;
    }

    private static BlockState direction(BlockState state, String property, Point point) {
        String target = point.vertical() ? point.face().getName() : point.side();
        BlockState next = set(state, property, target);
        if (next != state) return next;
        if (point.vertical()) {
            next = set(state, property, point.side());
            if (next != state) return next;
        }
        return cycle(state, property);
    }

    private static Family family(BlockState state) {
        String id = path(state);
        if (!BlockProperties.id(state).startsWith("minecraft:")) return null;
        String stem;
        if (id.endsWith("_stairs")) stem = id.substring(0, id.length() - 7);
        else if (id.endsWith("_slab")) stem = id.substring(0, id.length() - 5);
        else if (id.endsWith("_planks")) stem = id.substring(0, id.length() - 7);
        else {
            stem = id;
            for (var entry : SPECIAL_BASES.entrySet()) {
                if (entry.getValue().equals(id)) { stem = entry.getKey(); break; }
            }
            if (block(stem + "_stairs") == null && block(stem + "_slab") == null && stem.endsWith("s"))
                stem = stem.substring(0, stem.length() - 1);
        }
        Block stair = block(stem + "_stairs"), slab = block(stem + "_slab");
        if (stair == null && slab == null) return null;
        List<String> bases = new ArrayList<>();
        if (SPECIAL_BASES.containsKey(stem)) bases.add(SPECIAL_BASES.get(stem));
        bases.add(stem + "_planks");
        bases.add(stem);
        bases.add(stem + "s");
        Block full = null;
        for (String base : bases) {
            full = block(base);
            if (full != null) break;
        }
        if (full == null || (state.getBlock() != full && state.getBlock() != stair && state.getBlock() != slab)) return null;
        return new Family(full, stair, slab);
    }

    private static BlockState as(BlockState state, Block block) {
        return block == null ? state : variant(state, BlockProperties.id(block.defaultBlockState()));
    }

    /** Carve an occupied region, or fill the empty half when clicking its exposed interior surface. */
    private static BlockState sculpt(BlockState state, Family family, Point point) {
        if (state.getBlock() == family.full()) {
            String half = point.face() == Direction.DOWN || (point.face() != Direction.UP && !point.upper()) ? "top" : "bottom";
            if (family.slab() != null && ((point.vertical() && point.center()) || (!point.vertical() && point.sideCenter())))
                return set(as(state, family.slab()), "type", half);
            if (family.stair() != null)
                return set(set(set(as(state, family.stair()), "half", half), "facing", point.edge().getOpposite().getName()), "shape", "straight");
            return family.slab() == null ? state : set(as(state, family.slab()), "type", half);
        }
        if (state.getBlock() == family.slab()) {
            String type = get(state, "type");
            if (type.equals("double")) return set(state, "type", point.face() == Direction.DOWN ? "top" : "bottom");
            if (point.vertical() && ((type.equals("bottom") && point.face() == Direction.UP)
                    || (type.equals("top") && point.face() == Direction.DOWN))) return as(state, family.full());
            if (family.stair() != null)
                return set(set(set(as(state, family.stair()), "half", type), "facing", point.edge().getOpposite().getName()), "shape", "straight");
            return set(state, "type", type.equals("bottom") ? "top" : "bottom");
        }
        if (state.getBlock() == family.stair()) {
            String half = get(state, "half");
            if (point.vertical() && point.center()) return family.slab() == null ? as(state, family.full()) : set(as(state, family.slab()), "type", half);
            if (!point.vertical() && point.face().getName().equals(get(state, "facing"))) return as(state, family.full());
            if (point.vertical()) return cycle(state, "shape");
            BlockState rotated = set(state, "facing", point.edge().getOpposite().getName());
            if (rotated != state) return rotated;
            return set(state, "half", half.equals("bottom") ? "top" : "bottom");
        }
        return state;
    }
}

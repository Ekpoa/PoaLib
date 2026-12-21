package poa.poalib.PoaItemEditorSupport.building;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Version-local registry and property access, with no numerical registry IDs on the wire. */
final class BlockProperties {
    private static final class Registry {
        static final Map<String, Block> BLOCKS = create();

        private static Map<String, Block> create() {
            Map<String, Block> map = new HashMap<>();
            for (Block block : BuiltInRegistries.BLOCK)
                map.put(BuiltInRegistries.BLOCK.getKey(block).toString(), block);
            return Map.copyOf(map);
        }
    }

    private BlockProperties() {}

    static String id(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    static String itemId(ItemStack stack) {
        return stack.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    static String path(BlockState state) {
        String name = id(state);
        return name.substring(name.indexOf(':') + 1);
    }

    static Block block(String name) {
        return Registry.BLOCKS.get(name.contains(":") ? name : "minecraft:" + name);
    }

    static BlockState variant(BlockState original, String name) {
        Block target = block(name);
        if (target == null) return original;
        BlockState result = target.defaultBlockState();
        for (Property<?> property : original.getProperties()) {
            String key = property.getName();
            result = set(result, key, get(original, key));
        }
        return result;
    }

    static Property<?> property(BlockState state, String key) {
        return state.getBlock().getStateDefinition().getProperty(key);
    }

    static boolean has(BlockState state, String key) {
        return property(state, key) != null;
    }

    static String get(BlockState state, String key) {
        Property<?> property = property(state, key);
        return property == null ? "" : value(state, property);
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    static BlockState set(BlockState state, String key, String value) {
        Property<?> property = property(state, key);
        return property == null ? state : setValue(state, property, value);
    }

    private static <T extends Comparable<T>> BlockState setValue(BlockState state, Property<T> property, String value) {
        return property.getValue(value).map(v -> state.setValue(property, v)).orElse(state);
    }

    static BlockState cycle(BlockState state, String key) {
        Property<?> property = property(state, key);
        return property == null ? state : cycleValue(state, property);
    }

    private static <T extends Comparable<T>> BlockState cycleValue(BlockState state, Property<T> property) {
        var values = List.copyOf(property.getPossibleValues());
        if (values.isEmpty()) return state;
        int index = values.indexOf(state.getValue(property));
        return state.setValue(property, values.get((index + 1) % values.size()));
    }

    static BlockState cycle(BlockState state, String key, String... values) {
        String current = get(state, key);
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current)) return set(state, key, values[(i + 1) % values.length]);
        }
        return state;
    }

    static BlockState toggle(BlockState state, String key) {
        String current = get(state, key);
        return current.equals("true") ? set(state, key, "false") : current.equals("false") ? set(state, key, "true") : state;
    }
}

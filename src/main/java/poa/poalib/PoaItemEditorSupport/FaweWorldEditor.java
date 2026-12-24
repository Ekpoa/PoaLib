package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.BukkitPlayer;
import com.sk89q.worldedit.extent.AbstractDelegateExtent;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat;
import com.sk89q.worldedit.extent.transform.BlockTransformExtent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.transform.AffineTransform;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockTypes;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.bukkit.Chunk;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.zip.DeflaterOutputStream;

/** Captures Bukkit state on the server thread, then performs bounded FAWE work on the editor worker. */
final class FaweWorldEditor {
    private static final int MAX_VOLUME = 131_072;
    private static final int MAX_PAINT_BATCH = 32_768;
    private static final int MAX_STROKE_SNAPSHOT = 262_144;
    private static final int MAX_SCHEMATIC_BYTES = 8 * 1024 * 1024;
    private static final long MAX_SCHEMATIC_NBT = 32L * 1024 * 1024;
    private static final String COPY = "worldedit.clipboard.copy";
    private static final String PASTE = "worldedit.clipboard.paste";

    private final Plugin fawe;
    private final WorldEditHistory history;
    private final Map<UUID, State> players = new ConcurrentHashMap<>();

    FaweWorldEditor(Plugin fawe, Path folder) {
        this.fawe = fawe;
        history = new WorldEditHistory(folder);
    }

    boolean available() {
        return fawe.isEnabled();
    }

    private static final class State {
        final AtomicBoolean busy = new AtomicBoolean();
        volatile boolean active = true;
        Clipboard clipboard;
        UUID clipboardId;
        boolean imported;
        UUID strokeId;
        final Map<BlockVector3, BaseBlock> originalStroke = new HashMap<>();
        BlockVector3 source;

        void finish() {
            busy.set(false);
            if (!active) close();
        }

        void close() {
            if (busy.compareAndSet(false, true)) {
                if (clipboard != null) clipboard.close();
                clipboard = null;
            }
        }

        void replace(Clipboard replacement, UUID id, BlockVector3 source, boolean imported) {
            if (clipboard != null) clipboard.close();
            clipboard = replacement;
            clipboardId = id;
            this.source = source;
            this.imported = imported;
        }
    }

    void forget(UUID id) {
        State state = players.remove(id);
        if (state != null) {
            state.active = false;
            state.close();
        }
    }

    void clear() {
        players.keySet().forEach(this::forget);
    }

    private record Bounds(BlockVector3 min, BlockVector3 max) {
        static Bounds between(BlockVector3 first, BlockVector3 second) {
            return new Bounds(first.getMinimum(second), first.getMaximum(second));
        }

        BlockVector3 dimensions() {
            return max.subtract(min).add(1, 1, 1);
        }

        int volume() {
            BlockVector3 size = dimensions();
            long volume = (long) size.x() * size.y() * size.z();
            if (size.x() < 1 || size.y() < 1 || size.z() < 1
                    || size.x() > MAX_VOLUME || size.y() > MAX_VOLUME || size.z() > MAX_VOLUME || volume > MAX_VOLUME)
                throw new IllegalArgumentException("Selection exceeds " + MAX_VOLUME + " blocks");
            return (int) volume;
        }
    }

    record Area(UUID worldId, int minY, int maxY, double centerX, double centerZ, double border,
                java.util.Set<Long> sentChunks, int minX, int maxX, int minZ, int maxZ) {
        boolean contains(BlockVector3 point) {
            return insideWorld(point) && sentChunks.contains(Chunk.getChunkKey(point.x() >> 4, point.z() >> 4));
        }

        boolean insideWorld(BlockVector3 point) {
            return point.y() >= minY && point.y() < maxY
                    && Math.abs(point.x() + .5 - centerX) < border && Math.abs(point.z() + .5 - centerZ) < border;
        }

        void require(BlockVector3 point) {
            if (!contains(point)) throw new IllegalArgumentException("Target is outside the chunks sent to your client or world bounds");
        }

        void require(Bounds box) {
            require(box.min());
            require(box.max());
            box.volume();
            for (int x = box.min().x() >> 4; x <= box.max().x() >> 4; x++) {
                for (int z = box.min().z() >> 4; z <= box.max().z() >> 4; z++) {
                    if (!sentChunks.contains(Chunk.getChunkKey(x, z)))
                        throw new IllegalArgumentException("The selected area includes a chunk outside your view");
                }
            }
        }
    }

    EditorRequests.Prepared prepare(JsonObject json) {
        String action = json.get("action").getAsString();
        return switch (action) {
            case "copy", "move_preview" -> {
                Bounds selection = Bounds.between(position(json.get("first")), position(json.get("second")));
                selection.volume();
                boolean move = action.equals("move_preview");
                yield player -> {
                    require(player, COPY);
                    if (move) require(player, "worldedit.clipboard.cut");
                    return work(player, (state, actor, world, area) -> {
                        area.require(selection);
                        return capture(state, actor, world, selection, move);
                    });
                };
            }
            case "load_local" -> {
                byte[] data = schematicBytes(json.get("data").getAsString());
                yield player -> {
                    require(player, "worldedit.schematic.load");
                    return work(player, (state, actor, world, area) -> load(state, data));
                };
            }
            case "save_local" -> {
                UUID clipboardId = clipboardId(json);
                yield player -> {
                    require(player, "worldedit.schematic.save");
                    return work(player, (state, actor, world, area) -> save(state, clipboardId));
                };
            }
            case "paste", "move" -> {
                BlockVector3 target = position(json.get("target"));
                boolean move = action.equals("move");
                boolean includeAir = json.get("air").getAsBoolean();
                boolean flip = json.has("flip") && json.get("flip").getAsBoolean();
                var masks = WorldEditMasks.read(json);
                int turns = json.has("turns") ? json.get("turns").getAsBigDecimal().intValueExact() : 0;
                if (turns < 0 || turns > 3) throw new IllegalArgumentException("Invalid schematic rotation");
                UUID clipboardId = clipboardId(json);
                yield player -> {
                    require(player, PASTE);
                    if (move) require(player, "worldedit.clipboard.cut");
                    boolean pasteImportedNbt = player.hasPermission("worldedit.setnbt");
                    return work(player, (state, actor, world, area) ->
                            place(state, actor, world, area, clipboardId, target, move, includeAir, pasteImportedNbt,
                                    turns, flip, masks));
                };
            }
            case "fill_box", "replace_box", "analyze_box" -> {
                var selection = Bounds.between(position(json.get("first")), position(json.get("second")));
                selection.volume();
                var masks = WorldEditMasks.read(json);
                boolean analyze = action.equals("analyze_box");
                boolean replace = action.equals("replace_box");
                String material = analyze ? "" : WorldBrushes.material(json);
                String from = replace ? json.get("from").getAsString() : "";
                if (replace && !from.matches("[a-z0-9_.-]+:[a-z0-9_/.-]+"))
                    throw new IllegalArgumentException("Invalid source block");
                yield player -> {
                    require(player, analyze ? "worldedit.analysis.distr" : replace ? "worldedit.region.replace" : "worldedit.region.set");
                    return work(player, (state, actor, world, area) -> {
                        area.require(selection);
                        if (analyze) return analyze(actor, world, selection, masks);
                        BaseBlock target = WorldBrushes.editMaterial(actor, world, material);
                        return changed(actor, world, area, replace ? "Quick Replace" : "Quick Fill", edit -> {
                            Map<BlockVector3, BaseBlock> changes = new LinkedHashMap<>();
                            var rules = masks.bind(edit, edit);
                            for (BlockVector3 point : new CuboidRegion(world, selection.min(), selection.max())) {
                                if (replace && !edit.getBlock(point).getBlockType().id().equals(from)) continue;
                                if (rules.source().test(point) && rules.destination().test(point))
                                    changes.put(point.toImmutable(), target);
                            }
                            return changes;
                        });
                    });
                };
            }
            case "delete_box" -> {
                var masks = WorldEditMasks.read(json);
                Bounds box = Bounds.between(position(json.get("first")), position(json.get("second")));
                box.volume();
                yield player -> {
                    require(player, "worldedit.region.set");
                    return work(player, (state, actor, world, area) -> {
                        area.require(box);
                        return changed(actor, world, area, "Clear selection", edit -> {
                            Map<BlockVector3, BaseBlock> blocks = new LinkedHashMap<>();
                            BaseBlock air = BlockTypes.AIR.getDefaultState().toBaseBlock();
                            var rules = masks.bind(edit, edit);
                            for (BlockVector3 pos : new CuboidRegion(world, box.min(), box.max()))
                                if (rules.source().test(pos) && rules.destination().test(pos)) blocks.put(pos.toImmutable(), air);
                            return blocks;
                        });
                    });
                };
            }
            case "brush" -> {
                WorldBrushes.Stroke stroke = WorldBrushes.decode(json);
                var masks = WorldEditMasks.read(json);
                UUID id = UUID.fromString(json.get("strokeId").getAsString());
                boolean finished = json.get("finished").getAsBoolean();
                yield player -> {
                    require(player, stroke.tool().permission);
                    return work(player, (state, actor, world, area) ->
                            brush(state, actor, world, area, stroke, masks, id, finished));
                };
            }
            case "paint_points" -> {
                String material = WorldBrushes.material(json);
                long[] points = paintPoints(json.get("points").getAsString());
                var masks = WorldEditMasks.read(json);
                yield player -> {
                    require(player, WorldBrushes.Tool.PAINT.permission);
                    return work(player, (state, actor, world, area) -> paint(actor, world, area, points, material, masks));
                };
            }
            case "history_replay" -> {
                String token = json.get("token").getAsString();
                boolean undo = json.get("undo").getAsBoolean();
                yield player -> {
                    require(player, undo ? "worldedit.history.undo" : "worldedit.history.redo");
                    return work(player, (state, actor, world, area) -> replay(actor, world, area, token, undo));
                };
            }
            default -> throw new IllegalArgumentException("Unknown world editor action");
        };
    }

    private Supplier<JsonElement> work(Player player, Operation operation) {
        if (!available()) throw new IllegalStateException("FastAsyncWorldEdit is required");
        var bukkitWorld = player.getWorld();
        var border = bukkitWorld.getWorldBorder();
        var center = border.getCenter();
        var sent = java.util.Set.copyOf(player.getSentChunkKeys());
        var pos = player.getLocation();
        int minX = pos.getBlockX(), maxX = minX, minZ = pos.getBlockZ(), maxZ = minZ;
        for (long key : sent) {
            int x = (int) key << 4, z = (int) (key >> 32) << 4;
            minX = Math.min(minX, x);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x + 15);
            maxZ = Math.max(maxZ, z + 15);
        }
        var area = new Area(bukkitWorld.getUID(), bukkitWorld.getMinHeight(), bukkitWorld.getMaxHeight(),
                center.getX(), center.getZ(), border.getSize() / 2, sent, minX, maxX, minZ, maxZ);
        State state = players.computeIfAbsent(player.getUniqueId(), ignored -> new State());
        BukkitPlayer actor = BukkitAdapter.adapt(player);
        World world = BukkitAdapter.adapt(bukkitWorld);
        return () -> {
            if (!state.active || !state.busy.compareAndSet(false, true))
                throw new IllegalStateException("Wait for the previous world edit");
            try {
                if (!state.active) throw new IllegalStateException("World editor session ended");
                return operation.run(state, actor, world, area);
            } catch (IOException error) {
                throw new IllegalStateException(error.getMessage(), error);
            } finally {
                state.finish();
            }
        };
    }

    @FunctionalInterface
    private interface Operation {
        JsonElement run(State state, BukkitPlayer actor, World world, Area area) throws IOException, WorldEditException;
    }

    private static void require(Player player, String permission) {
        if (!player.hasPermission(permission)) throw new IllegalArgumentException("Missing permission " + permission);
    }

    static BlockVector3 position(JsonElement value) {
        JsonArray array = value.getAsJsonArray();
        if (array.size() != 3) throw new IllegalArgumentException("Invalid block position");
        int[] coordinates = new int[3];
        for (int axis = 0; axis < coordinates.length; axis++) {
            int coordinate = array.get(axis).getAsBigDecimal().intValueExact();
            if (Math.abs((long) coordinate) > 30_000_000) throw new IllegalArgumentException("Invalid block position");
            coordinates[axis] = coordinate;
        }
        return BlockVector3.at(coordinates[0], coordinates[1], coordinates[2]);
    }

    private static UUID clipboardId(JsonObject json) {
        return UUID.fromString(json.get("clipboard").getAsString());
    }

    private static JsonElement capture(State state, BukkitPlayer actor, World world, Bounds box, boolean move)
            throws WorldEditException, IOException {
        var selection = new CuboidRegion(world, box.min(), box.max());
        var clipboard = new BlockArrayClipboard(selection);
        clipboard.setOrigin(box.min());
        try {
            try (var edit = editSession(actor, world)) {
                for (BlockVector3 point : selection) clipboard.setBlock(point, edit.getFullBlock(point));
            }
            UUID id = UUID.randomUUID();
            JsonObject preview = preview(clipboard, id);
            state.replace(clipboard, id, move ? box.min() : null, false);
            return preview;
        } catch (RuntimeException | IOException error) {
            clipboard.close();
            throw error;
        }
    }

    private static Clipboard clipboard(State state, UUID id) {
        if (state.clipboard == null || !id.equals(state.clipboardId))
            throw new IllegalArgumentException("Clipboard changed. Copy the selection or load the file again.");
        return state.clipboard;
    }

    private static JsonObject preview(Clipboard clipboard, UUID id) throws IOException {
        BlockVector3 size = clipboard.getDimensions();
        BlockVector3 min = clipboard.getMinimumPoint();
        int volume = new Bounds(min, clipboard.getMaximumPoint()).volume();
        var occupied = new BitSet(volume);
        var palette = new LinkedHashMap<String, Integer>();
        var models = ByteBuffer.allocate(volume * Integer.BYTES);
        for (BlockVector3 point : clipboard.getRegion()) {
            var block = clipboard.getBlock(point);
            if (block.getBlockType().getMaterial().isAir()) continue;
            BlockVector3 offset = point.subtract(min);
            int index = offset.x() + size.x() * (offset.z() + size.z() * offset.y());
            occupied.set(index);
            models.putInt(index * Integer.BYTES, palette.computeIfAbsent(block.getAsString(), ignored -> palette.size() + 1));
        }
        var result = new JsonObject();
        result.addProperty("clipboard", id.toString());
        var dimensions = new JsonArray();
        dimensions.add(size.x());
        dimensions.add(size.y());
        dimensions.add(size.z());
        result.add("size", dimensions);
        result.addProperty("blocks", Base64.getEncoder().encodeToString(occupied.toByteArray()));
        var states = new JsonArray();
        palette.keySet().forEach(states::add);
        result.add("palette", states);
        var compressed = new ByteArrayOutputStream();
        try (var stream = new DeflaterOutputStream(compressed)) {
            stream.write(models.array());
        }
        result.addProperty("models", Base64.getEncoder().encodeToString(compressed.toByteArray()));
        result.addProperty("compressedModels", true);
        return result;
    }

    private static byte[] schematicBytes(String encoded) {
        if (encoded.isEmpty() || encoded.length() > 4 * ((MAX_SCHEMATIC_BYTES + 2) / 3))
            throw new IllegalArgumentException("Schematic exceeds 8 MiB");
        byte[] data = Base64.getDecoder().decode(encoded);
        if (data.length == 0 || data.length > MAX_SCHEMATIC_BYTES)
            throw new IllegalArgumentException("Schematic exceeds 8 MiB");
        return data;
    }

    private static JsonElement save(State state, UUID id) throws IOException {
        Clipboard clipboard = clipboard(state, id);
        var output = new ByteArrayOutputStream();
        var bounded = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                checkSize(1);
                output.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                checkSize(length);
                output.write(bytes, offset, length);
            }

            private void checkSize(int length) throws IOException {
                if (length > MAX_SCHEMATIC_BYTES - output.size()) throw new IOException("Schematic exceeds 8 MiB");
            }
        };
        try (var writer = BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC.getWriter(bounded)) {
            writer.write(clipboard);
        }
        return new JsonPrimitive(Base64.getEncoder().encodeToString(output.toByteArray()));
    }

    private static JsonElement load(State state, byte[] data) throws IOException {
        // Validate the expanded NBT and dimensions before passing an uploaded file to FAWE.
        var root = NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.create(MAX_SCHEMATIC_NBT));
        var schematic = root.getCompound("Schematic").orElse(root);
        var format = switch (schematic.getIntOr("Version", 0)) {
            case 1 -> BuiltInClipboardFormat.SPONGE_V1_SCHEMATIC;
            case 2 -> BuiltInClipboardFormat.FAST_V2;
            case 3 -> BuiltInClipboardFormat.FAST_V3;
            default -> throw new IOException("Unsupported Sponge schematic version");
        };
        var dimensions = BlockVector3.at(schematic.getIntOr("Width", 0), schematic.getIntOr("Height", 0),
                schematic.getIntOr("Length", 0));
        new Bounds(BlockVector3.ZERO, dimensions.subtract(BlockVector3.ONE)).volume();
        UUID id = UUID.randomUUID();
        try (var reader = format.getReader(new ByteArrayInputStream(data))) {
            Clipboard clipboard = reader.read(id, size -> {
                var bounds = new Bounds(BlockVector3.ZERO, size.subtract(BlockVector3.ONE));
                bounds.volume();
                return Clipboard.create(new CuboidRegion(null, bounds.min(), bounds.max(), false), id);
            });
            try {
                JsonObject result = preview(clipboard, id);
                state.replace(clipboard, id, null, true);
                return result;
            } catch (RuntimeException | IOException error) {
                clipboard.close();
                throw error;
            }
        }
    }

    private JsonElement place(State state, BukkitPlayer actor, World world, Area area, UUID id, BlockVector3 target,
                                     boolean move, boolean includeAir, boolean pasteImportedNbt, int turns,
                                     boolean flip, WorldEditMasks masks) throws IOException {
        Clipboard clipboard = clipboard(state, id);
        BlockVector3 min = clipboard.getMinimumPoint();
        BlockVector3 span = clipboard.getDimensions().subtract(1, 1, 1);
        BlockVector3 rotatedSpan = turns % 2 == 0 ? span : BlockVector3.at(span.z(), span.y(), span.x());
        area.require(new Bounds(target, target.add(rotatedSpan)));
        BlockVector3 source = state.source;
        if (move) {
            if (source == null) throw new IllegalArgumentException("Select a build and choose Move first");
            area.require(new Bounds(source, source.add(span)));
            if (source.equals(target) && turns == 0 && !flip) throw new IllegalArgumentException("Move or rotate the preview first");
        }
        String action = move ? "Move" : "Paste";
        var transform = new AffineTransform().rotateY(-90.0 * turns);
        var mirror = new AffineTransform().scale(-1, 1, 1);
        JsonObject result = changed(actor, world, area, action, edit -> {
            var rules = masks.bind(move ? edit : clipboard, edit);
            var strippedNbt = move ? actor.getLimit().STRIP_NBT : null;
            Map<BlockVector3, BaseBlock> changes = new LinkedHashMap<>();
            List<BlockVector3> clear = new ArrayList<>();
            for (BlockVector3 point : clipboard.getRegion()) {
                BaseBlock block = clipboard.getFullBlock(point);
                if (state.imported && !pasteImportedNbt && block.getNbtReference() != null)
                    throw new IllegalArgumentException("Pasting imported block entity data requires worldedit.setnbt");
                BlockVector3 offset = point.subtract(min);
                boolean air = block.getBlockType().getMaterial().isAir();
                if (move) {
                    if (block.getNbtReference() != null && strippedNbt != null && !strippedNbt.isEmpty())
                        throw new IllegalArgumentException("FAWE would strip block entity data from this move");
                    BlockVector3 original = source.add(offset);
                    if (!WorldEditHistory.matches(block, edit.getFullBlock(original)))
                        throw new IllegalArgumentException("The source changed after preview. Select Move again.");
                }
                if (!air || includeAir) {
                    BlockVector3 rotated = switch (turns) {
                        case 1 -> BlockVector3.at(span.z() - offset.z(), offset.y(), offset.x());
                        case 2 -> BlockVector3.at(span.x() - offset.x(), offset.y(), span.z() - offset.z());
                        case 3 -> BlockVector3.at(offset.z(), offset.y(), span.x() - offset.x());
                        default -> offset;
                    };
                    if (flip) rotated = BlockVector3.at(rotatedSpan.x() - rotated.x(), rotated.y(), rotated.z());
                    BlockVector3 destination = target.add(rotated);
                    BlockVector3 sourcePoint = move ? source.add(offset) : point;
                    if (!rules.source().test(sourcePoint) || !rules.destination().test(destination)) continue;
                    BaseBlock oriented = turns == 0 ? block : BlockTransformExtent.transform(block, transform);
                    changes.put(destination, flip ? BlockTransformExtent.transform(oriented, mirror) : oriented);
                    if (move && !air) clear.add(sourcePoint);
                }
            }
            if (move) {
                BaseBlock air = BlockTypes.AIR.getDefaultState().toBaseBlock();
                for (BlockVector3 point : clear) changes.putIfAbsent(point, air);
            }
            return changes;
        });
        if (move) state.source = null;
        return result;
    }

    private JsonObject analyze(BukkitPlayer actor, World world, Bounds selection, WorldEditMasks masks) {
        var counts = new HashMap<String, Integer>();
        try (var edit = editSession(actor, world)) {
            var rules = masks.bind(edit, edit);
            for (BlockVector3 point : new CuboidRegion(world, selection.min(), selection.max())) {
                if (rules.source().test(point) && rules.destination().test(point))
                    counts.merge(edit.getBlock(point).getBlockType().id(), 1, Integer::sum);
            }
        }
        var entries = new JsonArray();
        counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).forEach(entry -> {
                    var row = new JsonObject();
                    row.addProperty("block", entry.getKey());
                    row.addProperty("count", entry.getValue());
                    entries.add(row);
                });
        var result = new JsonObject();
        result.add("entries", entries);
        return result;
    }

    @FunctionalInterface
    private interface EditPlan {
        Map<BlockVector3, BaseBlock> build(EditSession edit);
    }

    private static EditSession editSession(BukkitPlayer actor, World world) {
        // Check region and block restrictions before admitting individual writes to the FAWE queue.
        return WorldEdit.getInstance().newEditSessionBuilder().world(world).actor(actor)
                .fastMode(false).combineStages(false).changeSetNull().build();
    }

    private static long[] paintPoints(String encoded) {
        int bytes = MAX_PAINT_BATCH * Long.BYTES;
        if (encoded.isEmpty() || encoded.length() > 4 * ((bytes + 2) / 3))
            throw new IllegalArgumentException("Invalid paint batch size");
        var data = ByteBuffer.wrap(Base64.getDecoder().decode(encoded));
        if (data.remaining() > bytes || data.remaining() % Long.BYTES != 0)
            throw new IllegalArgumentException("Invalid paint batch");
        var unique = new LongLinkedOpenHashSet(data.remaining() / Long.BYTES);
        while (data.hasRemaining()) unique.add(data.getLong());
        return unique.toLongArray();
    }

    private JsonObject paint(BukkitPlayer actor, World world, Area area, long[] positions, String material, WorldEditMasks masks) throws IOException {
        BaseBlock paint = WorldBrushes.paintMaterial(actor, world, material);
        try (EditSession edit = editSession(actor, world)) {
            var regions = edit.getRegionExtent();
            var changes = new ArrayList<WorldEditHistory.Delta>(positions.length);
            var rules = masks.bind(edit, edit);
            int skipped = 0;
            for (long packed : positions) {
                BlockVector3 point = BlockVector3.at(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
                if (!area.contains(point) || (regions != null && !regions.contains(point))) {
                    skipped++;
                    continue;
                }
                if (!rules.source().test(point) || !rules.destination().test(point)) continue;
                var previous = edit.getFullBlock(point);
                if (previous.getNbtReference() != null || previous.equals(paint)
                        || previous.getBlockType().getMaterial().isAir()) continue;
                changes.add(new WorldEditHistory.Delta(point, previous, paint));
            }
            var result = apply(actor, area, edit, changes, "Paint");
            result.addProperty("skipped", skipped);
            return result;
        }
    }

    private JsonObject changed(BukkitPlayer actor, World world, Area area, String action, EditPlan plan) throws IOException {
        return changed(actor, world, area, action, plan, null);
    }

    private JsonObject changed(BukkitPlayer actor, World world, Area area, String action, EditPlan plan,
                               Map<BlockVector3, BaseBlock> original) throws IOException {
        try (EditSession edit = editSession(actor, world)) {
            var changes = new ArrayList<WorldEditHistory.Delta>();
            var regions = edit.getRegionExtent();
            for (var entry : plan.build(edit).entrySet()) {
                BlockVector3 point = entry.getKey();
                area.require(point);
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("Edit intersects a protected region");
                var before = edit.getFullBlock(point);
                if (original != null && original.size() < MAX_STROKE_SNAPSHOT) original.putIfAbsent(point, before);
                if (!WorldEditHistory.matches(before, entry.getValue()))
                    changes.add(new WorldEditHistory.Delta(point, before, entry.getValue()));
            }
            return apply(actor, area, edit, changes, action);
        }
    }

    private JsonObject brush(State state, BukkitPlayer actor, World world, Area area, WorldBrushes.Stroke brush,
                             WorldEditMasks masks, UUID strokeId, boolean finished) throws IOException {
        if (!strokeId.equals(state.strokeId)) {
            state.originalStroke.clear();
            state.strokeId = strokeId;
        }
        try {
            return changed(actor, world, area, "Brush", edit -> {
                // Read the pre-stroke surface in later batches, including where an earlier batch raised or removed blocks.
                var surface = new AbstractDelegateExtent(edit) {
                    @Override
                    public BaseBlock getFullBlock(BlockVector3 point) {
                        var before = state.originalStroke.get(point);
                        return before == null ? edit.getFullBlock(point) : before;
                    }

                    @Override
                    public com.sk89q.worldedit.world.block.BlockState getBlock(BlockVector3 point) {
                        return getFullBlock(point).toImmutableState();
                    }
                };
                return WorldBrushes.plan(actor, world, surface, area, brush, masks.bind(surface, surface));
            }, state.originalStroke);
        } finally {
            if (finished) {
                state.strokeId = null;
                state.originalStroke.clear();
            }
        }
    }

    private JsonObject apply(BukkitPlayer actor, Area area, EditSession edit, List<WorldEditHistory.Delta> changes,
                             String action) throws IOException {
        checkLimit(actor, changes.size());
        checkHistoryNbt(actor, changes);
        String sealed = history.seal(actor.getUniqueId(), area.worldId(), changes);
        var applied = new ArrayList<WorldEditHistory.Delta>(changes.size());
        for (var delta : changes) {
            if (edit.setBlock(delta.position(), delta.after())) applied.add(delta);
            else break;
        }
        boolean complete = applied.size() == changes.size();
        boolean containerPlaced = applied.stream().anyMatch(delta -> delta.after().getBlockType().getMaterial().hasContainer());
        if (containerPlaced) {
            // A newly placed block entity can receive default data during the FAWE flush.
            edit.flushQueue();
            for (int index = 0; index < applied.size(); index++) {
                var delta = applied.get(index);
                if (delta.after().getBlockType().getMaterial().hasContainer()) {
                    var actual = edit.getFullBlock(delta.position());
                    applied.set(index, new WorldEditHistory.Delta(delta.position(), delta.before(), actual));
                }
            }
        }
        if (!complete || containerPlaced) sealed = history.seal(actor.getUniqueId(), area.worldId(), applied);
        var result = new JsonObject();
        result.addProperty("applied", applied.size());
        result.addProperty("message", action + ": " + applied.size() + " block(s)"
                + (complete ? "" : " ? FAWE stopped the edit"));
        if (sealed != null) result.addProperty("history", sealed);
        return result;
    }

    private JsonObject replay(BukkitPlayer actor, World world, Area area, String token, boolean undo) throws IOException {
        var deltas = history.open(actor, world, area.worldId(), token);
        checkLimit(actor, deltas.size());
        checkHistoryNbt(actor, deltas);
        try (EditSession edit = editSession(actor, world)) {
            var regions = edit.getRegionExtent();
            for (var delta : deltas) {
                var point = delta.position();
                if (!area.insideWorld(point)) throw new IllegalArgumentException("History intersects the world border or build height");
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("History intersects a protected region");
                var expected = undo ? delta.after() : delta.before();
                if (!WorldEditHistory.matches(edit.getFullBlock(point), expected))
                    throw new IllegalArgumentException("The world has changed since this edit");
            }
            var applied = new ArrayList<WorldEditHistory.Delta>();
            try {
                for (var delta : deltas) {
                    if (!edit.setBlock(delta.position(), undo ? delta.before() : delta.after()))
                        throw new IllegalStateException("FAWE rejected the history replay");
                    applied.add(delta);
                }
            } catch (RuntimeException error) {
                for (var delta : applied.reversed()) edit.setBlock(delta.position(), undo ? delta.after() : delta.before());
                throw error;
            }
        }
        var result = new JsonObject();
        result.addProperty("message", (undo ? "Undid " : "Redid ") + deltas.size() + " block(s)");
        return result;
    }

    private static void checkLimit(BukkitPlayer actor, int size) {
        long limit = actor.getLimit().MAX_CHANGES.get();
        if (limit >= 0 && size > limit) throw new IllegalArgumentException("Edit exceeds your FAWE block limit");
    }

    private static void checkHistoryNbt(BukkitPlayer actor, List<WorldEditHistory.Delta> changes) {
        var stripped = actor.getLimit().STRIP_NBT;
        if (stripped == null || stripped.isEmpty()) return;
        for (var change : changes) {
            if (change.before().getBlockType().getMaterial().hasContainer()
                    || change.after().getBlockType().getMaterial().hasContainer()
                    || change.before().getNbtReference() != null || change.after().getNbtReference() != null)
                throw new IllegalArgumentException("FAWE would strip block entity data needed by local history");
        }
    }
}

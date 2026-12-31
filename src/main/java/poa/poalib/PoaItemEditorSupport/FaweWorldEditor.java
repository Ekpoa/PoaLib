package poa.poalib.PoaItemEditorSupport;

import com.fastasyncworldedit.core.configuration.Settings;
import com.fastasyncworldedit.core.extent.clipboard.WorldCopyClipboard;
import com.fastasyncworldedit.core.util.TaskManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.BukkitEntity;
import com.sk89q.worldedit.bukkit.BukkitPlayer;
import com.sk89q.worldedit.entity.BaseEntity;
import com.sk89q.worldedit.entity.Entity;
import com.sk89q.worldedit.extent.AbstractDelegateExtent;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat;
import com.sk89q.worldedit.extent.transform.BlockTransformExtent;
import com.sk89q.worldedit.function.entity.ExtentEntityCopy;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldedit.math.transform.AffineTransform;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.util.Location;
import com.sk89q.worldedit.util.concurrency.LazyReference;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.biome.BiomeTypes;
import com.sk89q.worldedit.world.entity.EntityTypes;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockTypes;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.enginehub.linbus.tree.LinCompoundTag;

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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Captures Bukkit state on the server thread, then performs bounded FAWE work on the editor worker. */
final class FaweWorldEditor {
    private static final int MAX_MAGIC_POINTS = 1_048_576;
    private static final int MAX_MAGIC_CLIPBOARD_VOLUME = 8 * 1024 * 1024;
    private static final int MAX_SELECTION_VOLUME = 131_072;
    private static final int MAX_DETAILED_PREVIEW_VOLUME = 131_072;
    private static final int THUMBNAIL_EDGE = 32;
    private static final int GHOST_SECTION_SIZE = 32;
    private static final int MAX_PAINT_BATCH = 32_768;
    private static final int MAX_STROKE_SNAPSHOT = 262_144;
    private static final int TERRAIN_CHANGE_BYTES = 2 * Long.BYTES + 2 * Integer.BYTES;
    // A Smooth destination and its material source can be on opposite sides of the brush and its Gaussian halo.
    private static final int MAX_TERRAIN_DONOR_OFFSET = 2 * 24 + 20;
    private static final int MAX_SCHEMATIC_BYTES = 8 * 1024 * 1024;
    private static final long MAX_SCHEMATIC_NBT = 32L * 1024 * 1024;
    private static final String COPY = "worldedit.clipboard.copy";
    private static final String PASTE = "worldedit.clipboard.paste";

    private enum TerrainTool {
        SMOOTH("Smooth"), MELT("Melt"), EXPAND("Expand");

        final String label;

        TerrainTool(String label) {
            this.label = label;
        }
    }

    private final Plugin fawe;
    private final WorldEditHistory history;
    private final Map<UUID, State> players = new ConcurrentHashMap<>();
    private final Map<UUID, ServerSchematics.Browser> schematicBrowsers = new ConcurrentHashMap<>();

    FaweWorldEditor(Plugin fawe, Path folder) {
        this.fawe = fawe;
        history = new WorldEditHistory(folder);
    }

    boolean available() {
        return fawe.isEnabled();
    }

    private record RetainedClipboard(Clipboard clipboard, boolean imported, List<BlockVector3> points) {
        RetainedClipboard(Clipboard clipboard, boolean imported) {
            this(clipboard, imported, null);
        }
    }

    private static final class State {
        final AtomicBoolean busy = new AtomicBoolean();
        volatile boolean active = true;
        Clipboard clipboard;
        UUID clipboardId;
        boolean imported;
        final Map<UUID, RetainedClipboard> retained = new HashMap<>();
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
                for (var entry : retained.values()) entry.clipboard().close();
                retained.clear();
            }
        }

        void release(UUID id) {
            var entry = retained.remove(id);
            if (entry != null) entry.clipboard().close();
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
        schematicBrowsers.remove(id);
        State state = players.remove(id);
        if (state != null) {
            state.active = false;
            state.close();
        }
    }

    void clear() {
        players.keySet().forEach(this::forget);
        schematicBrowsers.clear();
    }

    private record Bounds(BlockVector3 min, BlockVector3 max) {
        static Bounds between(BlockVector3 first, BlockVector3 second) {
            return new Bounds(first.getMinimum(second), first.getMaximum(second));
        }

        BlockVector3 dimensions() {
            return max.subtract(min).add(1, 1, 1);
        }

        void requireSelectionLimit() {
            BlockVector3 size = dimensions();
            if (size.x() < 1 || size.y() < 1 || size.z() < 1 || size.x() > MAX_SELECTION_VOLUME
                    || size.y() > MAX_SELECTION_VOLUME || size.z() > MAX_SELECTION_VOLUME
                    || (long) size.x() * size.y() * size.z() > MAX_SELECTION_VOLUME)
                throw new IllegalArgumentException("Selection exceeds " + MAX_SELECTION_VOLUME + " blocks");
        }
    }

    record Area(UUID worldId, int minY, int maxY, double centerX, double centerZ, double border,
                java.util.Set<Long> sentChunks, int minX, int maxX, int minZ, int maxZ) {
        Area withoutViewRestriction() {
            // FAWE loads block chunks as the edit session reads or writes them.
            return new Area(worldId, minY, maxY, centerX, centerZ, border, null, minX, maxX, minZ, maxZ);
        }

        boolean contains(BlockVector3 point) {
            return insideWorld(point) && (sentChunks == null || sentChunks.contains(Chunk.getChunkKey(point.x() >> 4, point.z() >> 4)));
        }

        boolean insideWorld(BlockVector3 point) {
            return point.y() >= minY && point.y() < maxY
                    && Math.abs(point.x() + .5 - centerX) < border && Math.abs(point.z() + .5 - centerZ) < border;
        }

        void require(BlockVector3 point) {
            if (!insideWorld(point)) throw new IllegalArgumentException("Target is outside the world border or build height");
            if (!contains(point)) throw new IllegalArgumentException("Target is outside the chunks sent to your client");
        }

        void require(Bounds box) {
            require(box.min());
            require(box.max());
            if (sentChunks == null) return;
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
                boolean move = action.equals("move_preview");
                boolean retain = !move && json.has("retain") && json.get("retain").getAsBoolean();
                boolean entities = !move && json.has("entities") && json.get("entities").getAsBoolean();
                yield player -> {
                    require(player, COPY);
                    if (move) require(player, "worldedit.clipboard.cut");
                    return work(player, (state, actor, world, area) -> {
                        area.withoutViewRestriction().require(selection);
                        return capture(state, actor, world, selection, move, retain, entities);
                    });
                };
            }
            case "copy_points" -> {
                long[] packed = readPoints(json.get("points").getAsString(), MAX_MAGIC_POINTS, "magic selection");
                boolean entities = json.has("entities") && json.get("entities").getAsBoolean();
                yield player -> {
                    require(player, COPY);
                    return work(player, (state, actor, world, area) -> {
                        var points = new ArrayList<BlockVector3>(packed.length);
                        BlockVector3 min = null, max = null;
                        for (long key : packed) {
                            BlockVector3 point = unpackPoint(key);
                            area.require(point);
                            points.add(point);
                            min = min == null ? point : min.getMinimum(point);
                            max = max == null ? point : max.getMaximum(point);
                        }
                        Bounds box = new Bounds(min, max);
                        if (clipboardVolume(box.dimensions()) > MAX_MAGIC_CLIPBOARD_VOLUME)
                            throw new IllegalArgumentException("Magic selection exceeds the clipboard volume limit");
                        return capture(state, actor, world, box, false, true, entities, points);
                    });
                };
            }
            case "delete_points", "replace_points" -> {
                long[] points = readPoints(json.get("points").getAsString(), MAX_SELECTION_VOLUME, "magic selection");
                boolean replace = action.equals("replace_points");
                String material = replace ? WorldBrushes.material(json) : null;
                yield player -> {
                    require(player, replace ? "worldedit.region.replace" : "worldedit.region.set");
                    return work(player, (state, actor, world, area) -> {
                        BaseBlock target = replace ? WorldBrushes.editMaterial(actor, world, material)
                                : BlockTypes.AIR.getDefaultState().toBaseBlock();
                        return changed(actor, world, area.withoutViewRestriction(),
                                replace ? "Replace magic selection" : "Clear magic selection", edit -> {
                                    Map<BlockVector3, BaseBlock> blocks = new LinkedHashMap<>();
                                    for (long key : points) blocks.put(unpackPoint(key), target);
                                    return blocks;
                                });
                    });
                };
            }
            case "ghost_section" -> {
                UUID id = clipboardId(json);
                BlockVector3 offset = position(json.get("offset"));
                int turns = json.get("turns").getAsBigDecimal().intValueExact();
                if (turns < 0 || turns > 3) throw new IllegalArgumentException("Invalid schematic rotation");
                boolean flip = json.get("flip").getAsBoolean();
                yield player -> work(player, (state, actor, world, area) ->
                        ghostSection(clipboard(state, id), id, offset, turns, flip));
            }
            case "list_server_schems" -> {
                UUID folder = json.has("id") ? UUID.fromString(json.get("id").getAsString()) : null;
                yield serverSchematicRequest(player -> {
                    Path root = schematicRoot(player);
                    var browser = schematicBrowsers.computeIfAbsent(player.getUniqueId(), id -> new ServerSchematics.Browser());
                    return () -> browser.list(root, folder);
                });
            }
            case "open_server_schem" -> {
                UUID entry = UUID.fromString(json.get("id").getAsString());
                boolean retain = json.has("retain") && json.get("retain").getAsBoolean();
                yield serverSchematicRequest(player -> {
                    Path root = schematicRoot(player);
                    var browser = schematicBrowsers.computeIfAbsent(player.getUniqueId(), id -> new ServerSchematics.Browser());
                    return work(player, (state, actor, world, area) -> {
                        byte[] data = browser.download(root, entry, MAX_SCHEMATIC_BYTES);
                        if (data.length == 0 || data.length > MAX_SCHEMATIC_BYTES)
                            throw new IOException("Server schematic must be between 1 byte and 8 MiB");
                        String encoded = Base64.getEncoder().encodeToString(data);
                        var result = new JsonObject();
                        result.add("preview", load(state, data, retain, false));
                        result.addProperty("data", encoded);
                        return result;
                    });
                });
            }
            case "thumbnail_server_schem" -> {
                UUID entry = UUID.fromString(json.get("id").getAsString());
                yield serverSchematicRequest(player -> {
                    Path root = schematicRoot(player);
                    var browser = schematicBrowsers.computeIfAbsent(player.getUniqueId(), id -> new ServerSchematics.Browser());
                    return () -> {
                        try {
                            byte[] data = browser.thumbnail(root, entry, MAX_SCHEMATIC_BYTES);
                            if (data.length == 0 || data.length > MAX_SCHEMATIC_BYTES) return JsonNull.INSTANCE;
                            return schematicThumbnail(data, entry);
                        } catch (IOException error) {
                            throw new IllegalStateException(error.getMessage(), error);
                        }
                    };
                });
            }
            case "load_local" -> {
                byte[] data = schematicBytes(json.get("data").getAsString());
                boolean retain = json.has("retain") && json.get("retain").getAsBoolean();
                yield player -> {
                    require(player, "worldedit.schematic.load");
                    return work(player, (state, actor, world, area) -> load(state, data, retain, true));
                };
            }
            case "discard_preview" -> {
                UUID id = clipboardId(json);
                yield player -> work(player, (state, actor, world, area) -> {
                    state.release(id);
                    return new JsonPrimitive(true);
                });
            }
            case "save_local" -> {
                UUID clipboardId = clipboardId(json);
                boolean entities = !json.has("entities") || json.get("entities").getAsBoolean();
                yield player -> {
                    require(player, "worldedit.schematic.save");
                    return work(player, (state, actor, world, area) -> save(state, clipboardId, entities));
                };
            }
            case "paste", "move" -> {
                BlockVector3 target = position(json.get("target"));
                boolean move = action.equals("move");
                boolean includeAir = json.get("air").getAsBoolean();
                boolean replaceBlocks = move || !json.has("replaceBlocks") || json.get("replaceBlocks").getAsBoolean();
                boolean entities = !move && json.has("entities") && json.get("entities").getAsBoolean();
                boolean consume = json.has("consume") && json.get("consume").getAsBoolean();
                boolean batchHistory = !move && json.has("batchHistory") && json.get("batchHistory").getAsBoolean();
                boolean flip = json.has("flip") && json.get("flip").getAsBoolean();
                var masks = WorldEditMasks.read(json);
                int turns = json.has("turns") ? json.get("turns").getAsBigDecimal().intValueExact() : 0;
                if (turns < 0 || turns > 3) throw new IllegalArgumentException("Invalid schematic rotation");
                BlockVector3 axes = json.has("orientation") ? position(json.get("orientation")) : null;
                BoxOrientation orientation = axes == null ? null : new BoxOrientation(axes.x(), axes.y(), axes.z());
                if (orientation != null && (axes.y() == 2 || turns != 0 || flip))
                    throw new IllegalArgumentException("Invalid tilted clipboard orientation");
                UUID clipboardId = clipboardId(json);
                yield player -> {
                    require(player, PASTE);
                    if (move) require(player, "worldedit.clipboard.cut");
                    boolean pasteImportedNbt = player.hasPermission("worldedit.setnbt");
                    return work(player, (state, actor, world, area) ->
                            place(state, actor, world, area.withoutViewRestriction(), clipboardId, target, move, includeAir, pasteImportedNbt,
                                    replaceBlocks, entities, turns, flip, orientation, masks, consume, batchHistory));
                };
            }
            case "fill_box", "replace_box", "analyze_box" -> {
                var selection = Bounds.between(position(json.get("first")), position(json.get("second")));
                selection.requireSelectionLimit();
                var masks = WorldEditMasks.read(json);
                boolean analyze = action.equals("analyze_box");
                boolean replace = action.equals("replace_box");
                String material = analyze ? "" : WorldBrushes.material(json);
                String from = replace ? json.get("from").getAsString() : "";
                boolean matchState = from.contains("[");
                if (matchState) WorldBrushes.material(from);
                else if (replace && !from.matches("[a-z0-9_.-]+:[a-z0-9_/.-]+"))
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
                                if (replace) {
                                    var before = edit.getBlock(point);
                                    if (matchState ? !ToolMask.stateMatches(before.getAsString(), from)
                                            : !before.getBlockType().id().equals(from)) continue;
                                }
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
                box.requireSelectionLimit();
                yield player -> {
                    require(player, "worldedit.region.set");
                    return work(player, (state, actor, world, area) -> {
                        var editArea = area.withoutViewRestriction();
                        editArea.require(box);
                        return changed(actor, world, editArea, "Clear selection", edit -> {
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
            case "terrain_brush_plan" -> {
                var tool = TerrainTool.valueOf(json.get("tool").getAsString());
                var face = tool == TerrainTool.EXPAND ? Direction.valueOf(json.get("face").getAsString()) : null;
                var masks = WorldEditMasks.read(json);
                var palette = terrainPalette(json.getAsJsonArray("palette"));
                var changes = terrainChanges(json.get("changes").getAsString());
                yield player -> {
                    require(player, WorldBrushes.Tool.SMOOTH.permission);
                    return work(player, (state, actor, world, area) ->
                            applyTerrainPlan(actor, world, area, tool, face, masks, palette, changes));
                };
            }
            case "paint_points" -> {
                String material = WorldBrushes.material(json);
                long[] points = paintPoints(json.get("points").getAsString());
                var palette = paintPalette(json, material, points.length);
                var surfaceChecks = paintSurfaceChecks(json, points.length);
                boolean freehand = json.has("freehand") && json.get("freehand").getAsBoolean();
                boolean copyProperties = json.has("copyProperties") && json.get("copyProperties").getAsBoolean();
                UUID pattern = json.has("patternClipboard") ? UUID.fromString(json.get("patternClipboard").getAsString()) : null;
                boolean stamp = json.has("stampClipboard") && json.get("stampClipboard").getAsBoolean();
                boolean surfaceOnly = json.has("surfaceOnly") && json.get("surfaceOnly").getAsBoolean();
                var masks = WorldEditMasks.read(json);
                yield player -> {
                    require(player, WorldBrushes.Tool.PAINT.permission);
                    if (pattern != null) {
                        require(player, PASTE);
                        return work(player, (state, actor, world, area) ->
                                paintClipboard(actor, world, area.withoutViewRestriction(), clipboard(state, pattern),
                                        points, masks, stamp, surfaceOnly));
                    }
                    return work(player, (state, actor, world, area) ->
                            paint(actor, world, area.withoutViewRestriction(), points, palette, masks, freehand,
                                    copyProperties, surfaceChecks));
                };
            }
            case "paint_biomes" -> {
                String biomeId = json.get("biome").getAsString();
                if (biomeId.length() > 64 || !biomeId.matches("[a-z0-9_.:-]+"))
                    throw new IllegalArgumentException("Invalid biome ID");
                long[] points = paintPoints(json.get("points").getAsString());
                boolean vertical = json.get("vertical").getAsBoolean();
                var masks = WorldEditMasks.read(json);
                yield player -> {
                    require(player, "worldedit.biome.set");
                    return work(player, (state, actor, world, area) -> {
                        var biome = BiomeTypes.get(biomeId);
                        if (biome == null) throw new IllegalArgumentException("Unknown biome " + biomeId);
                        return paintBiomes(actor, world, area, biome, points, vertical, masks);
                    });
                };
            }
            case "flood_fill" -> {
                BlockVector3 start = position(json.get("start"));
                var flood = FloodBrush.Options.read(json);
                var masks = WorldEditMasks.read(json);
                String material = WorldBrushes.material(json);
                yield player -> {
                    require(player, WorldBrushes.Tool.PAINT.permission);
                    return work(player, (state, actor, world, area) -> floodFill(actor, world, area, start, flood, masks, material));
                };
            }
            case "history_replay" -> {
                String token = json.get("token").getAsString();
                boolean undo = json.get("undo").getAsBoolean();
                yield player -> {
                    require(player, undo ? "worldedit.history.undo" : "worldedit.history.redo");
                    return work(player, (state, actor, world, area) -> replay(actor, world, area.withoutViewRestriction(), token, undo));
                };
            }
            default -> throw new IllegalArgumentException("Unknown world editor action");
        };
    }

    boolean serverSchematicsAllowed(Player player) {
        return available() && player.hasPermission(ServerSchematics.PERMISSION)
                && player.hasPermission("worldedit.schematic.load");
    }

    private EditorRequests.Prepared serverSchematicRequest(EditorRequests.Prepared request) {
        return new EditorRequests.Prepared() {
            @Override
            public Supplier<JsonElement> execute(Player player) {
                if (!serverSchematicsAllowed(player))
                    throw new IllegalArgumentException("Server schematic download permission required");
                return request.execute(player);
            }

            @Override
            public Predicate<Player> replyPermission() {
                return FaweWorldEditor.this::serverSchematicsAllowed;
            }

            @Override
            public int framesPerTick() {
                return 2;
            }
        };
    }

    private static Path schematicRoot(Player player) {
        Path root = WorldEdit.getInstance().getSchematicsFolderPath().toAbsolutePath().normalize();
        return Settings.settings().PATHS.PER_PLAYER_SCHEMATICS ? root.resolve(player.getUniqueId().toString()) : root;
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

    private static JsonElement capture(State state, BukkitPlayer actor, World world, Bounds box, boolean move,
                                       boolean retain, boolean entities) throws WorldEditException, IOException {
        return capture(state, actor, world, box, move, retain, entities, null);
    }

    private static JsonElement capture(State state, BukkitPlayer actor, World world, Bounds box, boolean move,
                                       boolean retain, boolean entities, List<BlockVector3> points)
            throws WorldEditException, IOException {
        clipboardVolume(box.dimensions());
        var selection = new CuboidRegion(world, box.min(), box.max());
        var clipboard = new BlockArrayClipboard(selection);
        clipboard.setOrigin(box.min());
        try {
            try (var edit = editSession(actor, world)) {
                Iterable<BlockVector3> source = points == null ? selection : points;
                for (BlockVector3 point : source) clipboard.setBlock(point, edit.getFullBlock(point));
            }
            if (entities) {
                if (points == null) captureEntities(actor, BukkitAdapter.adapt(world), box, selection::contains, null, clipboard);
                else {
                    var selected = new LongOpenHashSet(points.size());
                    var chunks = new LongOpenHashSet();
                    for (BlockVector3 point : points) {
                        selected.add(BlockPos.asLong(point.x(), point.y(), point.z()));
                        chunks.add(Chunk.getChunkKey(point.x() >> 4, point.z() >> 4));
                    }
                    captureEntities(actor, BukkitAdapter.adapt(world), box,
                            point -> selected.contains(BlockPos.asLong(point.x(), point.y(), point.z())), chunks, clipboard);
                }
            }
            UUID id = UUID.randomUUID();
            JsonObject preview = preview(clipboard, id);
            if (retain) state.retained.put(id, new RetainedClipboard(clipboard, false, points));
            else state.replace(clipboard, id, move ? box.min() : null, false);
            return preview;
        } catch (RuntimeException | IOException error) {
            clipboard.close();
            throw error;
        }
    }

    private static void captureEntities(BukkitPlayer actor, org.bukkit.World world, Bounds box,
                                        Predicate<BlockVector3> selected, LongOpenHashSet chunks, Clipboard clipboard) {
        int entityLimit = actor.getLimit().MAX_ENTITIES.get();
        var copied = new HashSet<UUID>();
        for (int x = box.min().x() >> 4; x <= box.max().x() >> 4; x++) {
            for (int z = box.min().z() >> 4; z <= box.max().z() >> 4; z++) {
                if (chunks != null && !chunks.contains(Chunk.getChunkKey(x, z))) continue;
                var chunk = world.getChunkAtAsync(x, z, true).join();
                TaskManager.taskManager().sync(() -> {
                    for (var live : chunk.getEntities()) {
                        if (live instanceof Player) continue;
                        var entity = new BukkitEntity(live);
                        var location = entity.getLocation();
                        if (!selected.test(location.toVector().toBlockPoint()) || copied.contains(live.getUniqueId())) continue;
                        var snapshot = entity.getState();
                        if (snapshot == null) continue;
                        if (entityLimit >= 0 && copied.size() >= entityLimit)
                            throw new IllegalArgumentException("Selection exceeds your FAWE entity limit");
                        copied.add(live.getUniqueId());
                        clipboard.createEntity(new Location(clipboard, location.toVector(),
                                location.getYaw(), location.getPitch()), snapshot);
                    }
                    return null;
                });
            }
        }
    }

    private static Clipboard clipboard(State state, UUID id) {
        var retained = state.retained.get(id);
        if (retained != null) return retained.clipboard();
        if (state.clipboard == null || !id.equals(state.clipboardId))
            throw new IllegalArgumentException("Clipboard changed. Copy the selection or load the file again.");
        return state.clipboard;
    }

    private static JsonObject preview(Clipboard clipboard, UUID id) throws IOException {
        BlockVector3 size = clipboard.getDimensions();
        var result = previewHeader(id, size);
        if (clipboardVolume(size) > MAX_DETAILED_PREVIEW_VOLUME) {
            result.addProperty("outlineOnly", true);
            result.addProperty("ghostSectionSize", GHOST_SECTION_SIZE);
            return result;
        }
        BlockVector3 min = clipboard.getMinimumPoint();
        writeGhostBlocks(result, size, offset -> clipboard.getBlock(min.add(offset)));
        return result;
    }

    private static JsonObject previewHeader(UUID id, BlockVector3 size) {
        var result = new JsonObject();
        result.addProperty("clipboard", id.toString());
        var dimensions = new JsonArray();
        dimensions.add(size.x());
        dimensions.add(size.y());
        dimensions.add(size.z());
        result.add("size", dimensions);
        return result;
    }

    private static JsonObject schematicThumbnail(byte[] data, UUID id) throws IOException {
        var clipboard = readSchematic(data, UUID.randomUUID());
        try {
            var size = clipboard.getDimensions();
            var min = clipboard.getMinimumPoint();
            int longest = Math.max(size.x(), Math.max(size.y(), size.z()));
            int step = Math.ceilDiv(longest, THUMBNAIL_EDGE);
            var sampled = BlockVector3.at(Math.ceilDiv(size.x(), step), Math.ceilDiv(size.y(), step),
                    Math.ceilDiv(size.z(), step));
            var result = previewHeader(id, sampled);
            writeGhostBlocks(result, sampled, offset -> clipboard.getBlock(min.add(
                    sampleCoordinate(offset.x(), size.x(), sampled.x()),
                    sampleCoordinate(offset.y(), size.y(), sampled.y()),
                    sampleCoordinate(offset.z(), size.z(), sampled.z()))));
            return result;
        } finally {
            clipboard.close();
        }
    }

    private static int sampleCoordinate(int index, int size, int samples) {
        return samples == 1 ? (size - 1) / 2 : index * (size - 1) / (samples - 1);
    }

    private static JsonObject ghostSection(Clipboard clipboard, UUID id, BlockVector3 offset, int turns,
                                           boolean flip) throws IOException {
        BlockVector3 span = clipboard.getDimensions().subtract(1, 1, 1);
        BlockVector3 oriented = turns % 2 == 0 ? span : BlockVector3.at(span.z(), span.y(), span.x());
        if (offset.x() < 0 || offset.y() < 0 || offset.z() < 0
                || offset.x() > oriented.x() || offset.y() > oriented.y() || offset.z() > oriented.z())
            throw new IllegalArgumentException("Ghost section is outside the clipboard");
        BlockVector3 size = BlockVector3.at(Math.min(GHOST_SECTION_SIZE, oriented.x() - offset.x() + 1),
                Math.min(GHOST_SECTION_SIZE, oriented.y() - offset.y() + 1),
                Math.min(GHOST_SECTION_SIZE, oriented.z() - offset.z() + 1));
        BlockVector3 min = clipboard.getMinimumPoint();
        var rotation = new AffineTransform().rotateY(-90.0 * turns);
        var mirror = new AffineTransform().scale(-1, 1, 1);
        var result = previewHeader(id, size);
        writeGhostBlocks(result, size, point -> {
            BlockVector3 destination = offset.add(point);
            // Undo the placement mirror and rotation to read the original clipboard position.
            int x = flip ? oriented.x() - destination.x() : destination.x();
            int y = destination.y(), z = destination.z();
            BlockVector3 source = switch (turns) {
                case 1 -> BlockVector3.at(z, y, span.z() - x);
                case 2 -> BlockVector3.at(span.x() - x, y, span.z() - z);
                case 3 -> BlockVector3.at(span.x() - z, y, x);
                default -> BlockVector3.at(x, y, z);
            };
            BlockState block = clipboard.getBlock(min.add(source));
            if (block.getBlockType().getMaterial().isAir()) return block;
            if (turns != 0) block = BlockTransformExtent.transform(block, rotation);
            return flip ? BlockTransformExtent.transform(block, mirror) : block;
        });
        return result;
    }

    private static void writeGhostBlocks(JsonObject result, BlockVector3 size, Function<BlockVector3, BlockState> blockAt)
            throws IOException {
        int volume = clipboardVolume(size);
        var occupied = new BitSet(volume);
        var palette = new LinkedHashMap<String, Integer>();
        var models = ByteBuffer.allocate(volume * Integer.BYTES);
        for (int index = 0; index < volume; index++) {
            var offset = BlockVector3.at(index % size.x(), index / (size.x() * size.z()), index / size.x() % size.z());
            var block = blockAt.apply(offset);
            if (block.getBlockType().getMaterial().isAir()) continue;
            occupied.set(index);
            models.putInt(index * Integer.BYTES, palette.computeIfAbsent(block.getAsString(), ignored -> palette.size() + 1));
        }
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
    }

    private static int clipboardVolume(BlockVector3 size) {
        if (size.x() < 1 || size.y() < 1 || size.z() < 1)
            throw new IllegalArgumentException("Invalid clipboard dimensions");
        long layer = (long) size.x() * size.z();
        // FAWE's clipboard storage indexes positions with an int.
        if (layer > (Integer.MAX_VALUE - 1) / size.y())
            throw new IllegalArgumentException("Clipboard exceeds FAWE's addressable size");
        return (int) (layer * size.y());
    }

    private static byte[] schematicBytes(String encoded) {
        if (encoded.isEmpty() || encoded.length() > 4 * ((MAX_SCHEMATIC_BYTES + 2) / 3))
            throw new IllegalArgumentException("Schematic exceeds 8 MiB");
        byte[] data = Base64.getDecoder().decode(encoded);
        if (data.length == 0 || data.length > MAX_SCHEMATIC_BYTES)
            throw new IllegalArgumentException("Schematic exceeds 8 MiB");
        return data;
    }

    private static JsonElement save(State state, UUID id, boolean entities) throws IOException {
        Clipboard clipboard = clipboard(state, id);
        if (!entities && !clipboard.getEntities().isEmpty()) {
            clipboard.flush();
            var blocks = WorldCopyClipboard.of(clipboard, clipboard.getRegion(), false, clipboard.hasBiomes());
            blocks.setOrigin(clipboard.getOrigin());
            clipboard = blocks;
        }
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

    private static Clipboard readSchematic(byte[] data, UUID id) throws IOException {
        // Validate the expanded NBT and dimensions before passing an uploaded file to FAWE.
        var root = NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.create(MAX_SCHEMATIC_NBT));
        var schematic = root.getCompound("Schematic").orElse(root);
        int version = schematic.getIntOr("Version", 0);
        var format = switch (version) {
            case 1 -> BuiltInClipboardFormat.SPONGE_V1_SCHEMATIC;
            case 2 -> BuiltInClipboardFormat.FAST_V2;
            // The Sponge reader preserves entity Rotation and the world-space clipboard origin.
            case 3 -> schematic.getListOrEmpty("Entities").isEmpty()
                    ? BuiltInClipboardFormat.FAST_V3 : BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC;
            default -> throw new IOException("Unsupported Sponge schematic version");
        };
        var dimensions = BlockVector3.at(schematic.getIntOr("Width", 0) & 0xFFFF,
                schematic.getIntOr("Height", 0) & 0xFFFF, schematic.getIntOr("Length", 0) & 0xFFFF);
        int volume = clipboardVolume(dimensions);
        var blockData = version == 3
                ? schematic.getCompound("Blocks").flatMap(blocks -> blocks.getByteArray("Data"))
                : schematic.getByteArray("BlockData");
        // Each block occupies at least one byte in the palette index array.
        if (blockData.isEmpty() || blockData.get().length < volume)
            throw new IOException("Schematic block data does not cover its dimensions");
        try (var reader = format.getReader(new ByteArrayInputStream(data))) {
            return reader.read(id, size -> {
                if (!size.equals(dimensions)) throw new IllegalArgumentException("Schematic dimensions do not match");
                return Clipboard.create(new CuboidRegion(null, BlockVector3.ZERO, size.subtract(BlockVector3.ONE), false), id);
            });
        }
    }

    private static JsonElement load(State state, byte[] data, boolean retain, boolean detailedPreview) throws IOException {
        UUID id = UUID.randomUUID();
        Clipboard clipboard = readSchematic(data, id);
        try {
            JsonObject result = detailedPreview ? preview(clipboard, id) : previewHeader(id, clipboard.getDimensions());
            if (!detailedPreview) result.addProperty("outlineOnly", true);
            if (retain) state.retained.put(id, new RetainedClipboard(clipboard, true));
            else state.replace(clipboard, id, null, true);
            return result;
        } catch (RuntimeException | IOException error) {
            clipboard.close();
            throw error;
        }
    }

    private JsonElement place(State state, BukkitPlayer actor, World world, Area area, UUID id, BlockVector3 target,
                             boolean move, boolean includeAir, boolean pasteImportedNbt, boolean replaceBlocks,
                             boolean pasteEntities, int turns, boolean flip, BoxOrientation orientation,
                             WorldEditMasks masks, boolean consume, boolean batchHistory) throws IOException, WorldEditException {
        Clipboard clipboard = clipboard(state, id);
        var retained = state.retained.get(id);
        boolean imported = retained == null ? state.imported : retained.imported();
        List<BlockVector3> selectedPoints = retained == null ? null : retained.points();
        if (move && retained != null) throw new IllegalArgumentException("A staged clipboard can only be pasted");
        BlockVector3 min = clipboard.getMinimumPoint();
        BlockVector3 span = clipboard.getDimensions().subtract(1, 1, 1);
        BlockVector3 dimensions = clipboard.getDimensions();
        BlockVector3 rotatedSpan;
        if (orientation == null) {
            rotatedSpan = turns % 2 == 0 ? span : BlockVector3.at(span.z(), span.y(), span.x());
        } else {
            var size = orientation.dimensions(dimensions.x(), dimensions.y(), dimensions.z());
            rotatedSpan = BlockVector3.at(size.getX() - 1, size.getY() - 1, size.getZ() - 1);
        }
        area.require(new Bounds(target, target.add(rotatedSpan)));
        BlockVector3 source = state.source;
        if (move) {
            if (source == null) throw new IllegalArgumentException("Select a build and choose Move first");
            area.require(new Bounds(source, source.add(span)));
            boolean unchanged = orientation == null ? turns == 0 && !flip : orientation.equals(BoxOrientation.IDENTITY);
            if (source.equals(target) && unchanged) throw new IllegalArgumentException("Move or rotate the preview first");
        }
        String action = move ? "Move" : "Paste";
        var transform = new AffineTransform().rotateY(-90.0 * turns);
        var mirror = new AffineTransform().scale(-1, 1, 1);
        EditPlan plan = edit -> {
            var rules = masks.bind(move ? edit : clipboard, edit);
            var strippedNbt = move ? actor.getLimit().STRIP_NBT : null;
            Map<BlockVector3, BaseBlock> changes = new LinkedHashMap<>();
            var orientedStates = new HashMap<BlockState, BlockState>();
            List<BlockVector3> clear = new ArrayList<>();
            Iterable<BlockVector3> sourcePoints = selectedPoints == null ? clipboard.getRegion() : selectedPoints;
            for (BlockVector3 point : sourcePoints) {
                BaseBlock block = clipboard.getFullBlock(point);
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
                    BlockVector3 rotated;
                    if (orientation == null) {
                        rotated = switch (turns) {
                            case 1 -> BlockVector3.at(span.z() - offset.z(), offset.y(), offset.x());
                            case 2 -> BlockVector3.at(span.x() - offset.x(), offset.y(), span.z() - offset.z());
                            case 3 -> BlockVector3.at(offset.z(), offset.y(), span.x() - offset.x());
                            default -> offset;
                        };
                        if (flip) rotated = BlockVector3.at(rotatedSpan.x() - rotated.x(), rotated.y(), rotated.z());
                    } else {
                        var pointInBox = orientation.position(offset.x(), offset.y(), offset.z(),
                                dimensions.x(), dimensions.y(), dimensions.z());
                        rotated = BlockVector3.at(pointInBox.getX(), pointInBox.getY(), pointInBox.getZ());
                    }
                    BlockVector3 destination = target.add(rotated);
                    BlockVector3 sourcePoint = move ? source.add(offset) : point;
                    if (!rules.source().test(sourcePoint) || !rules.destination().test(destination)) continue;
                    if (!replaceBlocks && !edit.getBlock(destination).getBlockType().getMaterial().isAir()) continue;
                    if (imported && !pasteImportedNbt && block.getNbtReference() != null)
                        throw new IllegalArgumentException("Pasting imported block entity data requires worldedit.setnbt");
                    BaseBlock oriented;
                    if (orientation == null) {
                        oriented = turns == 0 ? block : BlockTransformExtent.transform(block, transform);
                        if (flip) oriented = BlockTransformExtent.transform(oriented, mirror);
                    } else {
                        var original = block.toImmutableState();
                        var updated = orientedStates.computeIfAbsent(original, key -> {
                            if (!(BukkitAdapter.adapt(key) instanceof CraftBlockData data)) return key;
                            var nativeState = data.getState();
                            var rotatedState = orientation.state(nativeState);
                            return rotatedState == nativeState ? key : BukkitAdapter.adapt(CraftBlockData.fromData(rotatedState));
                        });
                        oriented = updated == original ? block : updated.toBaseBlock(block.getNbtReference());
                    }
                    changes.put(destination, oriented);
                    if (move && !air) clear.add(sourcePoint);
                }
            }
            if (move) {
                BaseBlock air = BlockTypes.AIR.getDefaultState().toBaseBlock();
                for (BlockVector3 point : clear) changes.putIfAbsent(point, air);
            }
            return changes;
        };
        JsonObject result;
        try (EditSession edit = editSession(actor, world)) {
            var entities = pasteEntities
                    ? planEntities(clipboard, edit, area, masks, target, span,
                            entityTransform(orientation, flip ? mirror.concatenate(transform) : transform),
                            !imported || pasteImportedNbt)
                    : List.<WorldEditHistory.EntityDelta>of();
            result = apply(actor, area, edit, blockChanges(area, edit, plan, null), action, entities, batchHistory);
        }
        if (move) state.source = null;
        if (consume && result.get("complete").getAsBoolean()) state.release(id);
        return result;
    }

    private static AffineTransform entityTransform(BoxOrientation orientation, AffineTransform horizontal) {
        if (orientation == null) return horizontal;
        double[] matrix = new double[9];
        int[] axes = {orientation.x(), orientation.y(), orientation.z()};
        for (int row = 0; row < axes.length; row++) {
            int axis = axes[row];
            matrix[row * 3 + Math.abs(axis) - 1] = Integer.signum(axis);
        }
        return new AffineTransform(matrix);
    }

    private static List<WorldEditHistory.EntityDelta> planEntities(Clipboard clipboard, EditSession edit, Area area,
                                                                 WorldEditMasks masks, BlockVector3 target, BlockVector3 span,
                                                                 AffineTransform transform, boolean allowNbt)
            throws WorldEditException {
        var sourceEntities = clipboard.getEntities();
        if (sourceEntities.isEmpty()) return List.of();
        if (!allowNbt) throw new IllegalArgumentException("Pasting imported entities requires worldedit.setnbt");

        var placements = new ArrayList<WorldEditHistory.EntityDelta>();
        var selection = clipboard.getRegion();
        var rules = masks.bind(clipboard, edit);
        var protectedRegions = edit.getRegionExtent();
        // Use FAWE's entity and hanging NBT transforms, then validate the resulting locations before editing.
        var destination = new AbstractDelegateExtent(edit) {
            @Override
            public Entity createEntity(Location location, BaseEntity state) {
                Vector3 point = location.toVector();
                if (!Double.isFinite(point.x()) || !Double.isFinite(point.y()) || !Double.isFinite(point.z()))
                    throw new IllegalArgumentException("Clipboard contains an invalid entity position");
                var block = point.toBlockPoint();
                area.require(block);
                if (!rules.destination().test(block)) return null;
                if (protectedRegions != null && !protectedRegions.contains(block))
                    throw new IllegalArgumentException("Entity paste intersects a protected region");
                placements.add(new WorldEditHistory.EntityDelta(UUID.randomUUID(), point,
                        location.getYaw(), location.getPitch(), state));
                return null;
            }
        };
        Vector3 transformedSpan = transform.apply(span.toVector3());
        Vector3 anchor = target.toVector3().add(
                Math.max(0, -Math.round(transformedSpan.x())),
                Math.max(0, -Math.round(transformedSpan.y())),
                Math.max(0, -Math.round(transformedSpan.z())));
        var copy = new ExtentEntityCopy(clipboard, selection.getMinimumPoint().toVector3(), destination, anchor, transform);
        for (Entity entity : sourceEntities) {
            var point = entity.getLocation().toVector().toBlockPoint();
            if (selection.contains(point) && rules.source().test(point)) copy.apply(entity);
        }
        int entityLimit = edit.getLimit().MAX_ENTITIES.get();
        long changeLimit = edit.getLimit().MAX_CHANGES.get();
        if ((entityLimit >= 0 && placements.size() > entityLimit)
                || (changeLimit >= 0 && placements.size() > changeLimit))
            throw new IllegalArgumentException("Paste exceeds your FAWE entity limit");
        return placements;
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

    private static BlockVector3 unpackPoint(long packed) {
        return BlockVector3.at(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
    }

    private static long[] paintPoints(String encoded) {
        return readPoints(encoded, MAX_PAINT_BATCH, "paint batch");
    }

    private static long[] readPoints(String encoded, int limit, String label) {
        int bytes = limit * Long.BYTES;
        if (encoded.isEmpty() || encoded.length() > 4 * ((bytes + 2) / 3))
            throw new IllegalArgumentException("Invalid " + label + " size");
        var data = ByteBuffer.wrap(Base64.getDecoder().decode(encoded));
        if (data.remaining() > bytes || data.remaining() % Long.BYTES != 0)
            throw new IllegalArgumentException("Invalid " + label);
        var unique = new LongLinkedOpenHashSet(data.remaining() / Long.BYTES);
        while (data.hasRemaining()) unique.add(data.getLong());
        return unique.toLongArray();
    }

    private static List<String> terrainPalette(JsonArray entries) {
        if (entries == null || entries.isEmpty() || entries.size() > 65_536)
            throw new IllegalArgumentException("Invalid terrain block palette");
        var states = new ArrayList<String>(entries.size());
        for (var entry : entries) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString())
                throw new IllegalArgumentException("Invalid terrain block state");
            String state = entry.getAsString();
            if (state.isEmpty() || state.length() > 512) throw new IllegalArgumentException("Invalid terrain block state");
            states.add(state);
        }
        return states;
    }

    private static ByteBuffer terrainChanges(String encoded) {
        int maxBytes = MAX_STROKE_SNAPSHOT * TERRAIN_CHANGE_BYTES;
        if (encoded.isEmpty() || encoded.length() > 4 * ((maxBytes + 8192 + 2) / 3))
            throw new IllegalArgumentException("Invalid terrain stroke size");
        byte[] changes;
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
            changes = stream.readNBytes(maxBytes + 1);
        } catch (IOException error) {
            throw new IllegalArgumentException("Invalid compressed terrain stroke", error);
        }
        if (changes.length == 0 || changes.length > maxBytes || changes.length % TERRAIN_CHANGE_BYTES != 0)
            throw new IllegalArgumentException("Invalid terrain stroke");
        return ByteBuffer.wrap(changes);
    }

    private JsonObject applyTerrainPlan(BukkitPlayer actor, World world, Area area, TerrainTool tool, Direction face,
                                        WorldEditMasks masks, List<String> palette, ByteBuffer input) throws IOException {
        int count = input.remaining() / TERRAIN_CHANGE_BYTES;
        checkLimit(actor, count);
        var seen = new LongOpenHashSet(count);
        var changes = new ArrayList<WorldEditHistory.Delta>(count);
        var names = new HashMap<BlockState, String>();
        var allowed = new HashSet<String>();
        var air = BlockTypes.AIR.getDefaultState().toBaseBlock();
        try (EditSession edit = editSession(actor, world)) {
            var regions = edit.getRegionExtent();
            var rules = masks.bind(edit, edit);
            while (input.hasRemaining()) {
                long packed = input.getLong();
                var point = terrainPosition(packed);
                var donor = terrainPosition(input.getLong());
                int expected = input.getInt();
                int replacement = input.getInt();
                if (!seen.add(packed) || expected < 0 || expected >= palette.size()
                        || replacement < -1 || replacement >= palette.size())
                    throw new IllegalArgumentException("Invalid terrain block change");
                area.require(point);
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("Terrain stroke intersects a protected region");
                var previous = edit.getFullBlock(point);
                if (previous.getNbtReference() != null
                        || !terrainStateName(names, previous).equals(palette.get(expected)))
                    throw new IllegalArgumentException("Terrain changed after the preview. Try the stroke again.");
                if (!rules.destination().test(point))
                    throw new IllegalArgumentException("Terrain stroke no longer matches the destination mask");
                BaseBlock target = air;
                boolean wasAir = previous.getBlockType().getMaterial().isAir();
                if (replacement >= 0) {
                    if (tool == TerrainTool.MELT || !wasAir
                            || Math.abs(donor.x() - point.x()) > MAX_TERRAIN_DONOR_OFFSET
                            || Math.abs(donor.y() - point.y()) > MAX_TERRAIN_DONOR_OFFSET
                            || Math.abs(donor.z() - point.z()) > MAX_TERRAIN_DONOR_OFFSET)
                        throw new IllegalArgumentException("Invalid terrain material source");
                    if (face != null && !validExtension(donor, point, face))
                        throw new IllegalArgumentException("Invalid Expand direction or depth");
                    area.require(donor);
                    if (regions != null && !regions.contains(donor))
                        throw new IllegalArgumentException("Terrain material source is in a protected region");
                    target = edit.getFullBlock(donor);
                    if (target.getBlockType().getMaterial().isAir() || target.getNbtReference() != null
                            || target.getBlockType().getMaterial().hasContainer() || !rules.source().test(donor)
                            || !terrainStateName(names, target).equals(palette.get(replacement)))
                        throw new IllegalArgumentException("Terrain material changed after the preview. Try the stroke again.");
                    String blockType = target.getBlockType().id();
                    if (allowed.add(blockType)) WorldBrushes.editMaterial(actor, world, blockType);
                } else if (tool == TerrainTool.EXPAND || wasAir || !rules.source().test(point)) {
                    throw new IllegalArgumentException("Terrain stroke no longer matches the source mask");
                }
                changes.add(new WorldEditHistory.Delta(point, previous, target));
            }
            return apply(actor, area, edit, changes, tool.label);
        }
    }

    private static boolean validExtension(BlockVector3 donor, BlockVector3 target, Direction face) {
        int x = target.x() - donor.x(), y = target.y() - donor.y(), z = target.z() - donor.z();
        int length = x * face.getStepX() + y * face.getStepY() + z * face.getStepZ();
        return length >= 1 && length <= 32
                && x == length * face.getStepX() && y == length * face.getStepY() && z == length * face.getStepZ();
    }

    private static BlockVector3 terrainPosition(long packed) {
        return BlockVector3.at(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
    }

    private static String terrainStateName(Map<BlockState, String> names, BaseBlock block) {
        return names.computeIfAbsent(block.toImmutableState(), state -> BukkitAdapter.adapt(state).getAsString());
    }

    private JsonObject paintBiomes(BukkitPlayer actor, World world, Area area, BiomeType biome, long[] packed,
                                   boolean vertical, WorldEditMasks masks) throws IOException {
        try (EditSession edit = editSession(actor, world)) {
            var rules = masks.bind(edit, edit);
            var changes = new LinkedHashMap<BlockVector3, WorldEditHistory.BiomeDelta>();
            int height = area.maxY() - area.minY();
            if (vertical && (long) packed.length * (height / 4 + 1) > MAX_STROKE_SNAPSHOT)
                throw new IllegalArgumentException("Biome brush batch is too large");
            for (long point : packed) {
                int x = BlockPos.getX(point) & ~3, z = BlockPos.getZ(point) & ~3;
                int start = vertical ? (area.minY() + 3) & ~3 : BlockPos.getY(point) & ~3;
                int end = vertical ? area.maxY() - 3 : start + 1;
                for (int y = start; y < end; y += 4) {
                    var cell = BlockVector3.at(x, y, z);
                    if (!area.contains(cell) || !area.contains(cell.add(3, 3, 3)) || changes.containsKey(cell)) continue;
                    if (!rules.source().test(cell) || !rules.destination().test(cell)) continue;
                    var before = edit.getBiome(cell);
                    if (!biome.equals(before)) changes.put(cell, new WorldEditHistory.BiomeDelta(cell, before, biome));
                }
            }
            var deltas = List.copyOf(changes.values());
            checkLimit(actor, deltas.size());
            String token = history.sealBiomes(actor.getUniqueId(), area.worldId(), deltas);
            applyBiomes(edit, area, deltas, false);
            var result = new JsonObject();
            result.addProperty("message", "Painted " + deltas.size() + " biome cell(s)");
            result.addProperty("applied", deltas.size());
            if (token != null) result.addProperty("history", token);
            return result;
        }
    }

    private static void applyBiomes(EditSession edit, Area area, List<WorldEditHistory.BiomeDelta> deltas, boolean undo) {
        var regions = edit.getRegionExtent();
        for (var delta : deltas) {
            var cell = delta.position();
            if (!area.insideWorld(cell) || !area.insideWorld(cell.add(3, 3, 3)))
                throw new IllegalArgumentException("Biome edit intersects the world border or build height");
            if (regions != null) {
                for (int x = 0; x < 4; x++) {
                    for (int y = 0; y < 4; y++) {
                        for (int z = 0; z < 4; z++) {
                            if (!regions.contains(cell.add(x, y, z)))
                                throw new IllegalArgumentException("Biome edit intersects a protected region");
                        }
                    }
                }
            }
            if (!edit.getBiome(cell).equals(undo ? delta.after() : delta.before()))
                throw new IllegalArgumentException("The biome has changed since this edit");
        }
        var applied = new ArrayList<WorldEditHistory.BiomeDelta>();
        try {
            for (var delta : deltas) {
                if (!edit.setBiome(delta.position(), undo ? delta.before() : delta.after()))
                    throw new IllegalStateException("FAWE rejected the biome edit");
                applied.add(delta);
            }
        } catch (RuntimeException error) {
            for (var delta : applied.reversed()) edit.setBiome(delta.position(), undo ? delta.after() : delta.before());
            throw error;
        }
    }

    private JsonObject floodFill(BukkitPlayer actor, World world, Area area, BlockVector3 start, FloodBrush.Options options,
                                 WorldEditMasks masks, String material) throws IOException {
        area.require(start);
        if (options.detectLeaks()) {
            try (EditSession edit = editSession(actor, world)) {
                var result = FloodBrush.find(edit, area, masks.bind(edit, edit).destination(), start, options);
                var path = new JsonArray();
                for (var point : result.path()) {
                    var coordinates = new JsonArray(3);
                    coordinates.add(point.x());
                    coordinates.add(point.y());
                    coordinates.add(point.z());
                    path.add(coordinates);
                }
                var response = new JsonObject();
                response.addProperty("message", path.size() > 0 ? "Found a leak to the edge of the editable area"
                        : result.limitReached() ? "Leak search reached its block limit" : "The fill area is enclosed");
                response.add("path", path);
                return response;
            }
        }
        var target = WorldBrushes.paintMaterial(actor, world, material);
        return changed(actor, world, area, "Flood Fill", edit -> {
            var rules = masks.bind(edit, edit);
            var result = FloodBrush.find(edit, area, point -> rules.source().test(point) && rules.destination().test(point),
                    start, options);
            var changes = new LinkedHashMap<BlockVector3, BaseBlock>();
            for (var point : result.points()) changes.put(point, target);
            return changes;
        });
    }

    private JsonObject paintClipboard(BukkitPlayer actor, World world, Area area, Clipboard pattern, long[] positions,
                                      WorldEditMasks masks, boolean stamp, boolean surfaceOnly) throws IOException {
        var size = pattern.getDimensions();
        var min = pattern.getMinimumPoint();
        if (stamp && (long) clipboardVolume(size) * positions.length > MAX_STROKE_SNAPSHOT)
            throw new IllegalArgumentException("Clipboard stamp batch is too large");
        return changed(actor, world, area, stamp ? "Stamp Clipboard" : "Tile Clipboard", edit -> {
            var rules = masks.bind(edit, edit);
            var changes = new LinkedHashMap<BlockVector3, BaseBlock>();
            for (long packed : positions) {
                var point = BlockVector3.at(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
                if (!stamp) {
                    var source = min.add(Math.floorMod(point.x(), size.x()), Math.floorMod(point.y(), size.y()),
                            Math.floorMod(point.z(), size.z()));
                    paintPatternBlock(edit, area, rules, changes, point, pattern.getFullBlock(source), surfaceOnly);
                } else {
                    for (BlockVector3 source : pattern.getRegion()) {
                        var target = point.add(source.subtract(pattern.getOrigin()));
                        paintPatternBlock(edit, area, rules, changes, target, pattern.getFullBlock(source), surfaceOnly);
                    }
                }
            }
            return changes;
        });
    }

    private static void paintPatternBlock(Extent edit, Area area, WorldEditMasks.Bound masks,
                                          Map<BlockVector3, BaseBlock> changes, BlockVector3 point,
                                          BaseBlock pattern, boolean surfaceOnly) {
        if (!area.contains(point) || pattern.getBlockType().getMaterial().isAir() || pattern.getNbtReference() != null) return;
        var current = edit.getFullBlock(point);
        if (current.getNbtReference() != null || current.getBlockType().getMaterial().isAir()
                || !masks.source().test(point) || !masks.destination().test(point)) return;
        if (!surfaceOnly || WorldBrushes.hasExposedFace(edit, area, point)) changes.put(point, pattern);
    }

    private record PaintPalette(List<String> materials, byte[] indices) {}

    private static PaintPalette paintPalette(JsonObject json, String material, int points) {
        if (!json.has("palette")) return new PaintPalette(List.of(material), null);
        var values = json.getAsJsonArray("palette");
        if (values.isEmpty() || values.size() > 16) throw new IllegalArgumentException("Invalid paint palette size");
        var palette = new ArrayList<String>();
        for (var value : values) palette.add(WorldBrushes.material(value.getAsString()));
        String encoded = json.get("paletteIndices").getAsString();
        if (encoded.length() > 4 * ((points + 2) / 3)) throw new IllegalArgumentException("Invalid paint palette indices");
        byte[] indices = Base64.getDecoder().decode(encoded);
        if (indices.length != points) throw new IllegalArgumentException("Paint palette does not match the stroke");
        for (byte index : indices) {
            if (index < 0 || index >= palette.size()) throw new IllegalArgumentException("Invalid paint palette index");
        }
        return new PaintPalette(palette, indices);
    }

    private static BitSet paintSurfaceChecks(JsonObject json, int points) {
        if (!json.has("surfaceChecks")) return new BitSet();
        String encoded = json.get("surfaceChecks").getAsString();
        if (encoded.length() > 4 * ((points + 23) / 24))
            throw new IllegalArgumentException("Invalid paint surface checks");
        var checks = BitSet.valueOf(Base64.getDecoder().decode(encoded));
        if (checks.length() > points) throw new IllegalArgumentException("Paint surface checks do not match the stroke");
        return checks;
    }

    private JsonObject paint(BukkitPlayer actor, World world, Area area, long[] positions, PaintPalette palette,
                             WorldEditMasks masks, boolean freehand, boolean copyProperties,
                             BitSet surfaceChecks) throws IOException {
        var paints = new ArrayList<BaseBlock>();
        var matchedStates = new ArrayList<Map<com.sk89q.worldedit.world.block.BlockState, BaseBlock>>();
        for (String material : palette.materials()) {
            paints.add(freehand ? WorldBrushes.editMaterial(actor, world, material) : WorldBrushes.paintMaterial(actor, world, material));
            matchedStates.add(new HashMap<>());
        }
        try (EditSession edit = editSession(actor, world)) {
            var regions = edit.getRegionExtent();
            var changes = new ArrayList<WorldEditHistory.Delta>(positions.length);
            var rules = masks.bind(edit, edit);
            int skipped = 0;
            for (int i = 0; i < positions.length; i++) {
                long packed = positions[i];
                int index = palette.indices() == null ? 0 : palette.indices()[i];
                BaseBlock paint = paints.get(index);
                boolean affectsAir = freehand && !paint.getBlockType().getMaterial().isAir();
                BlockVector3 point = BlockVector3.at(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
                if (!area.contains(point) || (regions != null && !regions.contains(point))) {
                    skipped++;
                    continue;
                }
                if (!rules.source().test(point) || !rules.destination().test(point)) continue;
                var previous = edit.getFullBlock(point);
                if (previous.getNbtReference() != null || (!affectsAir && previous.getBlockType().getMaterial().isAir())) continue;
                if (surfaceChecks.get(i) && !WorldBrushes.hasExposedFace(edit, area, point)) continue;
                var target = copyProperties && !palette.materials().get(index).contains("[")
                        ? matchedStates.get(index).computeIfAbsent(previous.toImmutableState(), source -> copyPaintProperties(paint, source))
                        : paint;
                if (!WorldEditHistory.matches(previous, target))
                    changes.add(new WorldEditHistory.Delta(point, previous, target));
            }
            var result = apply(actor, area, edit, changes, freehand ? "Freehand Draw" : "Paint");
            result.addProperty("skipped", skipped);
            return result;
        }
    }

    private static BaseBlock copyPaintProperties(BaseBlock paint, com.sk89q.worldedit.world.block.BlockState source) {
        if (!(BukkitAdapter.adapt(paint.toImmutableState()) instanceof CraftBlockData targetData)
                || !(BukkitAdapter.adapt(source) instanceof CraftBlockData sourceData)) return paint;
        var original = targetData.getState();
        var target = original;
        var sourceState = sourceData.getState();
        for (var property : sourceState.getProperties()) {
            var key = original.getBlock().getStateDefinition().getProperty(property.getName());
            if (key != null) target = copyPaintProperty(target, key, propertyValue(sourceState, property));
        }
        return target == original ? paint : BukkitAdapter.adapt(CraftBlockData.fromData(target)).toBaseBlock(paint.getNbtReference());
    }

    private static <T extends Comparable<T>> String propertyValue(net.minecraft.world.level.block.state.BlockState state,
                                                                   net.minecraft.world.level.block.state.properties.Property<T> property) {
        return property.getName(state.getValue(property));
    }

    private static <T extends Comparable<T>> net.minecraft.world.level.block.state.BlockState copyPaintProperty(
            net.minecraft.world.level.block.state.BlockState state, net.minecraft.world.level.block.state.properties.Property<T> property,
            String value) {
        return property.getValue(value).map(parsed -> state.setValue(property, parsed)).orElse(state);
    }

    private JsonObject changed(BukkitPlayer actor, World world, Area area, String action, EditPlan plan) throws IOException {
        return changed(actor, world, area, action, plan, null);
    }

    private JsonObject changed(BukkitPlayer actor, World world, Area area, String action, EditPlan plan,
                               Map<BlockVector3, BaseBlock> original) throws IOException {
        try (EditSession edit = editSession(actor, world)) {
            return changed(actor, area, edit, action, plan, original);
        }
    }

    private JsonObject changed(BukkitPlayer actor, Area area, EditSession edit, String action, EditPlan plan,
                               Map<BlockVector3, BaseBlock> original) throws IOException {
        return apply(actor, area, edit, blockChanges(area, edit, plan, original), action);
    }

    private static List<WorldEditHistory.Delta> blockChanges(Area area, EditSession edit, EditPlan plan,
                                                            Map<BlockVector3, BaseBlock> original) {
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
        return changes;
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
        return apply(actor, area, edit, changes, action, List.of(), false);
    }

    private JsonObject apply(BukkitPlayer actor, Area area, EditSession edit, List<WorldEditHistory.Delta> changes,
                             String action, List<WorldEditHistory.EntityDelta> entities, boolean batchHistory) throws IOException {
        checkLimit(actor, changes.size() + entities.size());
        checkHistoryNbt(actor, changes);
        boolean batched = batchHistory && entities.isEmpty() && changes.size() > WorldEditHistory.MAX_POINTS;
        var sealed = sealHistory(actor, area, changes, entities, batched);
        var applied = new ArrayList<WorldEditHistory.Delta>(changes.size());
        var spawned = new ArrayList<WorldEditHistory.EntityDelta>();
        boolean complete;
        try {
            for (var delta : changes) {
                if (edit.setBlock(delta.position(), delta.after())) applied.add(delta);
                else break;
            }
            complete = applied.size() == changes.size();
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
            if (complete && !entities.isEmpty()) spawnEntities(edit, entities, spawned);
            if (!complete || containerPlaced || spawned.size() != entities.size())
                sealed = sealHistory(actor, area, applied, spawned, batched);
        } catch (IOException | RuntimeException error) {
            if (batched || !entities.isEmpty()) {
                rollbackSpawned(edit, spawned, area.worldId());
                for (var delta : applied.reversed()) edit.setBlock(delta.position(), delta.before());
            }
            throw error;
        }
        var result = new JsonObject();
        result.addProperty("applied", applied.size());
        result.addProperty("complete", complete);
        String message = action + ": " + applied.size() + " block(s)" + (complete ? "" : " ? FAWE stopped the edit");
        if (complete && !entities.isEmpty()) {
            message += ", " + spawned.size() + " entity(s)";
            if (spawned.size() < entities.size()) message += " (" + (entities.size() - spawned.size()) + " rejected by FAWE)";
        }
        result.addProperty("message", message);
        if (sealed.size() == 1) result.add("history", sealed.get(0));
        else if (!sealed.isEmpty()) result.add("histories", sealed);
        return result;
    }

    private JsonArray sealHistory(BukkitPlayer actor, Area area, List<WorldEditHistory.Delta> changes,
                                  List<WorldEditHistory.EntityDelta> entities, boolean batched) throws IOException {
        var tokens = new JsonArray();
        if (!batched) {
            String token = history.seal(actor.getUniqueId(), area.worldId(), changes, entities);
            if (token != null) tokens.add(token);
            return tokens;
        }

        // Leave room for JSON framing and the rest of the paste response.
        long bytes = 1024;
        for (int start = 0; start < changes.size(); start += WorldEditHistory.MAX_POINTS) {
            int end = Math.min(changes.size(), start + WorldEditHistory.MAX_POINTS);
            String token = history.seal(actor.getUniqueId(), area.worldId(), changes.subList(start, end), List.of());
            bytes += token.length() + 3L;
            if (bytes > LargeMessage.MAX_BYTES) throw new IOException("Paste history exceeds the response size limit");
            tokens.add(token);
        }
        return tokens;
    }

    private static void spawnEntities(EditSession edit, List<WorldEditHistory.EntityDelta> entities,
                                      List<WorldEditHistory.EntityDelta> spawned) {
        edit.flushQueue();
        for (var entity : entities) {
            var location = new Location(edit, entity.position(), entity.yaw(), entity.pitch());
            var state = entity.state();
            if (state.getNbt() == null)
                state = new BaseEntity(state.getType(), LazyReference.computed(LinCompoundTag.builder().build()));
            // Reuse the recorded UUID on redo so the same history entry can undo it again.
            if (edit.createEntity(location, state, entity.id()) != null) spawned.add(entity);
        }
        edit.flushQueue();
        TaskManager.taskManager().sync(() -> {
            spawned.removeIf(entity -> Bukkit.getEntity(entity.id()) == null);
            return null;
        });
    }

    private static void loadEntityHistoryChunks(org.bukkit.World world, List<WorldEditHistory.EntityDelta> entities) {
        var chunks = new LongOpenHashSet();
        for (var entity : entities) {
            var point = entity.position().toBlockPoint();
            int x = point.x() >> 4, z = point.z() >> 4;
            if (!chunks.add(Chunk.getChunkKey(x, z))) continue;
            var chunk = world.getChunkAtAsync(x, z, false).join();
            if (chunk != null) TaskManager.taskManager().sync(() -> {
                chunk.getEntities();
                return null;
            });
        }
    }

    private static List<WorldEditHistory.EntityDelta> removeEntities(List<WorldEditHistory.EntityDelta> entities,
                                                                    Area area, EditSession edit) {
        return TaskManager.taskManager().sync(() -> {
            var live = new ArrayList<org.bukkit.entity.Entity>(entities.size());
            var removed = new ArrayList<WorldEditHistory.EntityDelta>(entities.size());
            var regions = edit.getRegionExtent();
            for (var delta : entities) {
                var entity = Bukkit.getEntity(delta.id());
                if (entity == null || !entity.isValid() || !entity.getWorld().getUID().equals(area.worldId())
                        || !delta.state().getType().equals(BukkitAdapter.adapt(entity.getType())))
                    throw new IllegalArgumentException("A pasted entity is missing or unloaded");
                var location = entity.getLocation();
                var point = BlockVector3.at(location.getBlockX(), location.getBlockY(), location.getBlockZ());
                area.require(point);
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("A pasted entity is in a protected region");
                var state = new BukkitEntity(entity).getState();
                if (state == null) throw new IllegalArgumentException("Could not snapshot a pasted entity before undo");
                var snapshot = new BaseEntity(state.getType(), LazyReference.computed(state.getNbt()));
                removed.add(new WorldEditHistory.EntityDelta(delta.id(), Vector3.at(location.getX(), location.getY(), location.getZ()),
                        location.getYaw(), location.getPitch(), snapshot));
                live.add(entity);
            }
            live.forEach(org.bukkit.entity.Entity::remove);
            return removed;
        });
    }

    private static void rollbackSpawned(EditSession edit, List<WorldEditHistory.EntityDelta> spawned, UUID world) {
        if (spawned.isEmpty()) return;
        edit.flushQueue();
        TaskManager.taskManager().sync(() -> {
            for (var delta : spawned) {
                var entity = Bukkit.getEntity(delta.id());
                if (entity != null && entity.getWorld().getUID().equals(world)) entity.remove();
            }
            return null;
        });
    }

    private JsonObject replay(BukkitPlayer actor, World world, Area area, String token, boolean undo) throws IOException {
        var changes = history.open(actor, world, area.worldId(), token);
        if (!changes.biomes().isEmpty()) {
            var biomes = changes.biomes();
            checkLimit(actor, biomes.size());
            try (EditSession edit = editSession(actor, world)) {
                applyBiomes(edit, area, biomes, undo);
            }
            var result = new JsonObject();
            result.addProperty("message", (undo ? "Undid " : "Redid ") + biomes.size() + " biome cell(s)");
            return result;
        }
        var deltas = changes.blocks();
        var entities = changes.entities();
        checkLimit(actor, deltas.size() + entities.size());
        if (!undo) {
            int limit = actor.getLimit().MAX_ENTITIES.get();
            if (limit >= 0 && entities.size() > limit) throw new IllegalArgumentException("History exceeds your FAWE entity limit");
        }
        checkHistoryNbt(actor, deltas);
        try (EditSession edit = editSession(actor, world)) {
            var regions = edit.getRegionExtent();
            for (var delta : deltas) {
                var point = delta.position();
                if (!area.insideWorld(point)) throw new IllegalArgumentException("History intersects the world border or build height");
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("History intersects a protected region");
                if (!undo && !WorldEditHistory.matches(edit.getFullBlock(point), delta.before()))
                    throw new IllegalArgumentException("The world has changed since this edit");
            }
            for (var entity : entities) {
                var point = entity.position().toBlockPoint();
                area.require(point);
                if (regions != null && !regions.contains(point))
                    throw new IllegalArgumentException("Entity history intersects a protected region");
            }
            if (!undo && !entities.isEmpty()) TaskManager.taskManager().sync(() -> {
                for (var entity : entities) {
                    if (Bukkit.getEntity(entity.id()) != null)
                        throw new IllegalArgumentException("A pasted entity from this edit already exists");
                }
                return null;
            });
            if (undo) loadEntityHistoryChunks(BukkitAdapter.adapt(world), entities);
            var removed = undo && !entities.isEmpty() ? removeEntities(entities, area, edit) : List.<WorldEditHistory.EntityDelta>of();
            var spawned = new ArrayList<WorldEditHistory.EntityDelta>();
            var applied = new ArrayList<WorldEditHistory.Delta>();
            try {
                for (var delta : deltas) {
                    var point = delta.position();
                    var target = undo ? delta.before() : delta.after();
                    var previous = undo ? edit.getFullBlock(point) : delta.before();
                    if (undo && WorldEditHistory.matches(previous, target)) continue;
                    if (!edit.setBlock(point, target))
                        throw new IllegalStateException("FAWE rejected the history replay");
                    applied.add(undo ? new WorldEditHistory.Delta(point, previous, target) : delta);
                }
                if (!undo && !entities.isEmpty()) {
                    spawnEntities(edit, entities, spawned);
                    if (spawned.size() != entities.size()) throw new IllegalStateException("FAWE rejected the entity history replay");
                }
            } catch (RuntimeException error) {
                rollbackSpawned(edit, spawned, area.worldId());
                for (var delta : applied.reversed()) edit.setBlock(delta.position(), delta.before());
                if (!removed.isEmpty()) spawnEntities(edit, removed, new ArrayList<>());
                throw error;
            }
        }
        var result = new JsonObject();
        result.addProperty("message", (undo ? "Undid " : "Redid ") + deltas.size() + " block(s)"
                + (entities.isEmpty() ? "" : ", " + entities.size() + " entity(s)"));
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

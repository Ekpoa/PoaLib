package poa.poalib.PoaItemEditorSupport;

import com.mojang.math.Transformation;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** All authoritative entity access occurs on the Paper server thread. */
final class ServerDisplayBackend implements DisplayBackend {
    private final org.bukkit.entity.Player player;
    private final ServerLevel level;
    private final DisplayGroup.ViewAngles view;
    private static final double MAX_DISTANCE = 256;

    ServerDisplayBackend(org.bukkit.entity.Player player, DisplayGroup.ViewAngles view) {
        this.player = player;
        this.level = ((org.bukkit.craftbukkit.CraftWorld) player.getWorld()).getHandle();
        this.view = view;
    }

    private <T> CompletableFuture<T> submit(Function<ServerLevel, T> work) {
        try {
            if (!player.isOnline() || player.getGameMode() != org.bukkit.GameMode.CREATIVE)
                throw new IllegalStateException("Creative mode is required");
            return CompletableFuture.completedFuture(work.apply(level));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private void requireNear(Vec3 position) {
        org.bukkit.Location p = player.getLocation();
        double dx = p.getX() - position.x, dy = p.getY() - position.y, dz = p.getZ() - position.z;
        if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE * MAX_DISTANCE)
            throw new IllegalArgumentException("Display is outside the 256-block edit range");
    }

    private Display find(ServerLevel level, UUID id) {
        if (!(level.getEntity(id) instanceof Display display) || display.isRemoved())
            throw new IllegalStateException("Display is no longer loaded");
        requireNear(display.position());
        return display;
    }

    @Override
    public CompletableFuture<DisplayState> read(UUID id) {
        return submit(level -> DisplayState.capture(find(level, id)));
    }

    @Override
    public CompletableFuture<Change> patch(UUID id, CompoundTag fields, Set<String> removals,
                                           DisplayGroup gestureBaseline) {
        CompoundTag detached = fields.copy();
        var removed = java.util.Set.copyOf(removals);
        return submit(level -> {
            Display display = find(level, id);
            if (display.isPassenger()) throw new IllegalArgumentException("Select the root of this group");
            DisplayState before = DisplayState.capture(display);
            if (detached.isEmpty() && removed.isEmpty()) return new Change(before, before);
            CompoundTag merged = before.data();
            for (String key : detached.keySet()) {
                if (!DisplayState.EDITABLE.contains(key))
                    throw new IllegalArgumentException("Unsupported display property: " + key);
                merged.put(key, detached.get(key).copy());
            }
            for (String key : removed) {
                if (!DisplayState.EDITABLE.contains(key))
                    throw new IllegalArgumentException("Unsupported display property: " + key);
                merged.remove(key);
            }
            if (display.isVehicle()) {
                DisplayGroup previous = DisplayGroup.capture(List.of(display));
                DisplayState replacement = new DisplayState(id, before.kind(), merged);
                DisplayGroup reference = gestureBaseline == null ? previous : gestureBaseline;
                if (!reference.index().keySet().equals(previous.index().keySet()))
                    throw new IllegalStateException("Display group changed during drag");
                var previousMembers = previous.index();
                for (var member : reference.members()) {
                    if (!Objects.equals(member.parent(), previousMembers.get(member.id()).parent()))
                        throw new IllegalStateException("Display group changed during drag");
                }
                DisplayGroup target = reference.transformRoot(replacement, view);
                if (gestureBaseline != null) target = target.withCurrentProperties(previous, id);
                transact(level, previous, target);
                return Change.group(before, target.state(id), previous, target);
            }
            if (gestureBaseline != null)
                throw new IllegalStateException("Display group changed during drag");
            if (removed.isEmpty() && detached.keySet().equals(java.util.Set.of("Pos"))) {
                var position = new DisplayState(id, before.kind(), merged).position();
                validatePosition(position);
                requireLoaded(level, position);
                if (display.isPassenger() || display.isVehicle())
                    throw new IllegalArgumentException("Detach passengers before moving this display");
                display.teleportTo(position.x, position.y, position.z);
            } else apply(display, merged);
            return new Change(before, DisplayState.capture(display));
        });
    }

    @Override
    public CompletableFuture<Change> restore(DisplayState state, boolean recreate) {
        return submit(level -> {
            var existing = level.getEntity(state.id());
            if (existing == null) {
                if (!recreate || !level.hasChunkAt(BlockPos.containing(state.position())))
                    throw new IllegalStateException("Display is not loaded");
                Display display = newEntity(level, state.kind());
                display.setUUID(state.id());
                // Only a detached display is recreated; do not spawn or duplicate passengers.
                CompoundTag data = state.data();
                data.remove("Passengers");
                apply(display, data);
                display.setUUID(state.id());
                if (!level.addFreshEntity(display)) throw new IllegalStateException("Could not recreate display");
                return new Change(null, DisplayState.capture(display));
            }
            if (recreate || !(existing instanceof Display display))
                throw new IllegalStateException("Entity identity conflict");
            if (display.isPassenger() || display.isVehicle())
                throw new IllegalStateException("Display joined a group outside the editor");
            requireNear(display.position());
            DisplayState before = DisplayState.capture(display);
            if (before.kind() != state.kind()) throw new IllegalStateException("Display type changed");
            CompoundTag merged = before.data();
            CompoundTag desired = state.data();
            for (String key : DisplayState.EDITABLE) {
                if (desired.contains(key)) merged.put(key, desired.get(key).copy());
                else merged.remove(key);
            }
            apply(display, merged);
            return new Change(before, DisplayState.capture(display));
        });
    }

    @Override
    public CompletableFuture<Change> create(DisplayState.Kind kind, Vec3 position, CompoundTag fields) {
        CompoundTag detached = fields.copy();
        return submit(level -> {
            validatePosition(position);
            requireLoaded(level, position);
            Display display = newEntity(level, kind);
            CompoundTag data = DisplayState.capture(display).data();
            for (String key : detached.keySet()) {
                if (DisplayState.EDITABLE.contains(key)) data.put(key, detached.get(key).copy());
            }
            data.put("Pos", DisplayState.positionTag(position));
            apply(display, data);
            if (!level.addFreshEntity(display)) throw new IllegalStateException("Could not spawn display");
            return new Change(null, DisplayState.capture(display));
        });
    }

    @Override
    public CompletableFuture<Change> delete(UUID id) {
        return submit(level -> {
            Display display = find(level, id);
            if (display.isPassenger())
                throw new IllegalStateException("Select the root of this group");
            DisplayState before = DisplayState.capture(display);
            if (display.isVehicle()) {
                DisplayGroup previous = DisplayGroup.capture(List.of(display));
                DisplayGroup target = DisplayGroup.empty();
                transact(level, previous, target);
                return Change.group(before, null, previous, target);
            }
            display.discard();
            return new Change(before, null);
        });
    }

    @Override
    public CompletableFuture<Change> groupNearby(UUID root, double range) {
        return submit(level -> {
            if (!Double.isFinite(range) || range < 0 || range > DisplayGroup.MAX_RANGE)
                throw new IllegalArgumentException("Invalid grouping range");
            Display pivot = find(level, root);
            Vec3 pos = pivot.position();
            // Axis-aligned range, with a small boundary allowance for coincident origins.
            double radius = range + .01;
            AABB bounds = new AABB(pos.x - radius, pos.y - radius, pos.z - radius,
                    pos.x + radius, pos.y + radius, pos.z + radius);
            List<Display> roots = new ArrayList<>();
            roots.add(pivot);
            for (Display nearby : level.getEntitiesOfClass(Display.class, bounds)) {
                if (nearby != pivot && !nearby.isPassenger() && !nearby.isRemoved())
                    roots.add(nearby);
            }
            if (roots.size() == 1) throw new IllegalArgumentException("No other root displays in range");
            DisplayGroup before = DisplayGroup.capture(roots);
            DisplayGroup after = before.attachTo(root);
            transact(level, before, after);
            return Change.group(before.state(root), after.state(root), before, after);
        });
    }

    @Override
    public CompletableFuture<Change> ungroup(UUID root) {
        return submit(level -> {
            Display pivot = find(level, root);
            DisplayGroup before = DisplayGroup.capture(List.of(pivot));
            DisplayGroup after = before.detachChildren(root);
            transact(level, before, after);
            return Change.group(before.state(root), after.state(root), before, after);
        });
    }

    @Override
    public CompletableFuture<Change> duplicate(DisplayState state) {
        return submit(level -> {
            Display pivot = find(level, state.id());
            DisplayGroup source = DisplayGroup.capture(List.of(pivot));
            DisplayGroup target = source.duplicate(state);
            DisplayGroup empty = DisplayGroup.empty();
            transact(level, empty, target);
            DisplayState newRoot = target.members().getFirst().state();
            return Change.group(null, newRoot, empty, target);
        });
    }

    @Override
    public CompletableFuture<DisplayGroup> captureTemplate(DisplayState draft) {
        return submit(level -> {
            DisplayGroup source = DisplayGroup.capture(List.of(find(level, draft.id())));
            DisplayState original = source.state(draft.id());
            if (original.kind() != draft.kind()) throw new IllegalArgumentException("Display type changed");
            CompoundTag merged = original.data();
            CompoundTag edited = draft.editable();
            for (String key : DisplayState.EDITABLE) {
                if (edited.contains(key)) merged.put(key, edited.get(key).copy());
                else merged.remove(key);
            }
            DisplayGroup snapshot = source.transformRoot(new DisplayState(draft.id(), draft.kind(), merged), view);
            for (DisplayGroup.Member member : snapshot.members()) validateTemplateMember(level, member.state());
            return snapshot;
        });
    }

    @Override
    public CompletableFuture<Change> spawnTemplate(DisplayGroup template) {
        return submit(level -> {
            if (template.members().isEmpty()) throw new IllegalArgumentException("Display template is empty");
            if (template.members().getFirst().parent() != null
                    || template.members().stream().filter(member -> member.parent() == null).count() != 1)
                throw new IllegalArgumentException("A saved display must have exactly one root");
            for (DisplayGroup.Member member : template.members()) validateTemplateMember(level, member.state());
            DisplayGroup empty = DisplayGroup.empty();
            transact(level, empty, template);
            return Change.group(null, template.members().getFirst().state(), empty, template);
        });
    }

    /** Validate registry-backed content before spawning any part of the saved group. */
    private void validateTemplateMember(ServerLevel level, DisplayState state) {
        var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        CompoundTag data = state.data();
        try {
            switch (state.kind()) {
                case ITEM -> {
                    if (data.contains("item")) {
                        var stack = net.minecraft.world.item.ItemStack.OPTIONAL_CODEC.parse(ops, data.get("item")).getOrThrow();
                        if (!stack.isEmpty()) {
                            net.minecraft.world.item.ItemStack.validateStrict(stack).getOrThrow();
                            if (!stack.isItemEnabled(level.enabledFeatures()))
                                throw new IllegalArgumentException("Item is disabled in this world");
                        }
                    }
                }
                case BLOCK -> {
                    if (data.contains("block_state"))
                        net.minecraft.world.level.block.state.BlockState.CODEC.parse(ops, data.get("block_state")).getOrThrow();
                }
                case TEXT -> {
                    if (data.contains("text"))
                        net.minecraft.network.chat.ComponentSerialization.CODEC.parse(ops, data.get("text")).getOrThrow();
                }
            }
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("Invalid " + state.kind().name().toLowerCase(Locale.ROOT)
                    + " display " + state.id() + ": " + error.getMessage(), error);
        }
        if (!state.transformation().getMatrix().isFinite())
            throw new IllegalArgumentException("Invalid display transformation");
    }

    @Override
    public CompletableFuture<Void> replayGroup(DisplayGroup expected, DisplayGroup target) {
        return submit(level -> {
            transact(level, expected, target);
            return null;
        });
    }

    /**
     * Validate the entire affected forest before touching the world. On an
     * unexpected mutation failure, restore the actual pre-operation snapshots.
     * Existing, unrelated entities are never replaced or dismounted.
     */
    private void transact(ServerLevel level, DisplayGroup expected, DisplayGroup target) {
        Map<UUID, DisplayGroup.Member> previous = expected.index();
        Map<UUID, DisplayGroup.Member> desired = target.index();
        Set<UUID> affected = new LinkedHashSet<>(previous.keySet());
        affected.addAll(desired.keySet());
        validateForest(level, expected);
        validateForest(level, target);

        List<DisplayGroup.Member> actual = new ArrayList<>();
        for (UUID id : affected) {
            Entity entity = level.getEntity(id);
            DisplayGroup.Member entry = previous.get(id);
            if (entry == null) {
                if (entity != null) throw new IllegalStateException("Display identity conflict");
                continue;
            }
            if (!(entity instanceof Display display) || display.isRemoved())
                throw new IllegalStateException("A group member is no longer loaded");
            requireNear(display.position());
            DisplayState state = DisplayState.capture(display);
            var replacement = desired.get(id);
            if (replacement != null && replacement.state().kind() != state.kind())
                throw new IllegalStateException("Display type changed");
            UUID parent = display.getVehicle() == null ? null : display.getVehicle().getUUID();
            if (!Objects.equals(parent, entry.parent()) || state.kind() != entry.state().kind())
                throw new IllegalStateException("Display group changed outside the editor");
            for (Entity child : display.getPassengers()) {
                DisplayGroup.Member childEntry = previous.get(child.getUUID());
                if (!(child instanceof Display) || childEntry == null || !id.equals(childEntry.parent()))
                    throw new IllegalStateException("Display group has an unexpected passenger");
            }
            actual.add(new DisplayGroup.Member(state, parent));
        }
        DisplayGroup rollback = new DisplayGroup(actual);
        try {
            installForest(level, affected, target);
        } catch (RuntimeException error) {
            try {
                installForest(level, affected, rollback);
            } catch (RuntimeException rollbackError) {
                error.addSuppressed(rollbackError);
                throw new IllegalStateException("Group edit failed and could not be fully reverted", error);
            }
            throw error;
        }
    }

    private void validateForest(ServerLevel level, DisplayGroup group) {
        if (group.members().size() > DisplayGroup.MAX_MEMBERS)
            throw new IllegalArgumentException("Too many displays in a group");
        Map<UUID, DisplayGroup.Member> entries = group.index();
        for (DisplayGroup.Member member : group.members()) {
            validatePosition(member.state().position());
            requireLoaded(level, member.state().position());
            if (!member.state().transformation().getMatrix().isFinite())
                throw new IllegalArgumentException("Invalid group transformation");
            validateTemplateMember(level, member.state());
            Set<UUID> visited = new HashSet<>();
            DisplayGroup.Member cursor = member;
            while (cursor != null) {
                if (!visited.add(cursor.id()))
                    throw new IllegalArgumentException("Circular display group");
                UUID parent = cursor.parent();
                cursor = parent == null ? null : entries.get(parent);
                if (parent != null && cursor == null)
                    throw new IllegalArgumentException("Incomplete display group");
            }
        }
    }

    private void installForest(ServerLevel level, Set<UUID> affected, DisplayGroup target) {
        Map<UUID, DisplayGroup.Member> desired = target.index();
        // Disconnect changed edges only. Live transforms keep the existing mounts.
        for (UUID id : affected) {
            if (!(level.getEntity(id) instanceof Display display)) continue;
            var member = desired.get(id);
            UUID currentParent = display.getVehicle() == null ? null : display.getVehicle().getUUID();
            if (currentParent != null && (member == null || !currentParent.equals(member.parent())))
                display.stopRiding();
        }
        for (UUID id : affected) {
            if (!desired.containsKey(id) && level.getEntity(id) instanceof Display display) {
                if (display.isVehicle()) throw new IllegalStateException("Unexpected passenger during group removal");
                display.discard();
            }
        }
        // Create all members before establishing any passenger relationship.
        for (var member : target.members()) {
            if (level.getEntity(member.id()) == null) {
                Display display = newEntity(level, member.state().kind());
                display.setUUID(member.id());
                loadGroupState(display, member.state(), true);
                if (!level.addFreshEntity(display))
                    throw new IllegalStateException("Could not create group member");
            } else {
                loadGroupState(find(level, member.id()), member.state(), false);
            }
        }
        for (var member : target.members()) {
            if (member.parent() == null) continue;
            Display child = find(level, member.id());
            Display parent = find(level, member.parent());
            if (child.getVehicle() != parent && !child.startRiding(parent, true, false))
                throw new IllegalStateException("Could not attach display passenger");
        }
    }

    private void loadGroupState(Display display, DisplayState target, boolean fresh) {
        DisplayState current = fresh ? null : DisplayState.capture(display);
        if (current != null) {
            CompoundTag previous = current.editable();
            CompoundTag desired = target.editable();
            if (previous.equals(desired)) return;
            previous.remove("Pos");
            desired.remove("Pos");
            if (previous.equals(desired)) {
                Vec3 position = target.position();
                display.setPos(position.x, position.y, position.z);
                return;
            }
        }
        CompoundTag data = fresh ? target.data() : current.data();
        if (!fresh) {
            CompoundTag edited = target.editable();
            for (String key : DisplayState.EDITABLE) {
                if (edited.contains(key)) data.put(key, edited.get(key).copy());
                else data.remove(key);
            }
        }
        data.remove("Passengers");
        UUID id = target.id();
        // Preserve the identity and riding graph; explicitly move the entity rather than
        // teleporting (which may detach riders or require cross-dimension logic).
        display.load(TagValueInput.create(ProblemReporter.DISCARDING, display.registryAccess(), data));
        display.setUUID(id);
        display.setPos(target.position().x, target.position().y, target.position().z);
    }

    private Display newEntity(ServerLevel level, DisplayState.Kind kind) {
        Display display = switch (kind) {
            case ITEM -> EntityType.ITEM_DISPLAY.create(level, EntitySpawnReason.COMMAND);
            case BLOCK -> EntityType.BLOCK_DISPLAY.create(level, EntitySpawnReason.COMMAND);
            case TEXT -> EntityType.TEXT_DISPLAY.create(level, EntitySpawnReason.COMMAND);
        };
        if (display == null) throw new IllegalStateException("Failed to create display");
        return display;
    }

    private void requireLoaded(ServerLevel level, Vec3 position) {
        requireNear(position);
        if (!level.hasChunkAt(BlockPos.containing(position)))
            throw new IllegalArgumentException("The destination chunk must be loaded");
    }

    private void validatePosition(Vec3 position) {
        if (!Double.isFinite(position.x) || !Double.isFinite(position.y) || !Double.isFinite(position.z)
                || Math.abs(position.x) > 29_999_984 || Math.abs(position.z) > 29_999_984
                || Math.abs(position.y) > 20_000_000) throw new IllegalArgumentException("Position outside world bounds");
    }

    private void apply(Display display, CompoundTag data) {
        var state = new DisplayState(display.getUUID(), DisplayState.capture(display).kind(), data);
        data = state.data();
        var position = state.position();
        validatePosition(position);
        if (display.level() instanceof ServerLevel level) requireLoaded(level, position);
        if (display.level() instanceof ServerLevel serverLevel) validateTemplateMember(serverLevel, state);
        Transformation transform = state.transformation();
        if (!transform.getMatrix().isFinite()) throw new IllegalArgumentException("Invalid transformation");
        if ((display.isPassenger() || display.isVehicle()) && !display.position().equals(position))
            throw new IllegalArgumentException("Detach passengers before moving this display");
        // Merge into the server's current tag, preserving non-editor fields and identity.
        UUID id = display.getUUID();
        boolean moved = !display.position().equals(position);
        display.load(TagValueInput.create(ProblemReporter.DISCARDING, display.registryAccess(), data));
        display.setUUID(id);
        if (moved && display.level() instanceof ServerLevel level && level.getEntity(id) == display)
            display.teleportTo(position.x, position.y, position.z);
    }
}

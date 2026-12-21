package poa.poalib.PoaItemEditorSupport;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** World mutation boundary; a later multiplayer implementation can use a negotiated channel. */
public interface DisplayBackend {
    record Change(DisplayState before, DisplayState after, DisplayGroup beforeGroup, DisplayGroup afterGroup) {
        Change(DisplayState before, DisplayState after) {
            this(before, after, null, null);
        }

        static Change group(DisplayState before, DisplayState after, DisplayGroup previous, DisplayGroup next) {
            return new Change(before, after, previous, next);
        }

        boolean grouped() {
            return beforeGroup != null;
        }
    }

    CompletableFuture<DisplayState> read(UUID id);

    default CompletableFuture<Change> patch(UUID id, CompoundTag fields) {
        return patch(id, fields, java.util.Set.of());
    }

    default CompletableFuture<Change> patch(UUID id, CompoundTag fields, java.util.Set<String> removals) {
        return patch(id, fields, removals, null);
    }

    CompletableFuture<Change> patch(UUID id, CompoundTag fields, java.util.Set<String> removals,
                                    DisplayGroup gestureBaseline);

    CompletableFuture<Change> restore(DisplayState state, boolean recreate);

    CompletableFuture<Change> create(DisplayState.Kind kind, Vec3 position, CompoundTag fields);

    CompletableFuture<Change> delete(UUID id);

    CompletableFuture<Change> groupNearby(UUID root, double range);

    CompletableFuture<Change> ungroup(UUID root);

    CompletableFuture<Change> duplicate(DisplayState state);

    CompletableFuture<DisplayGroup> captureTemplate(DisplayState draft);

    CompletableFuture<Change> spawnTemplate(DisplayGroup template);

    CompletableFuture<Void> replayGroup(DisplayGroup expected, DisplayGroup target);
}

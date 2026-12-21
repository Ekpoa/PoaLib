package poa.poalib.PoaItemEditorSupport;

import com.mojang.math.Transformation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Detached passenger forest and affine group operations. No world mutation occurs here. */
record DisplayGroup(List<Member> members) {
    static final int MAX_MEMBERS = 512;
    static final double MAX_RANGE = 16;

    record Member(DisplayState state, UUID parent) {
        UUID id() {
            return state.id();
        }
    }

    record ViewAngles(float yaw, float pitch) {}

    DisplayGroup {
        members = List.copyOf(members);
    }

    static DisplayGroup empty() {
        return new DisplayGroup(List.of());
    }

    Map<UUID, Member> index() {
        Map<UUID, Member> result = new LinkedHashMap<>();
        for (Member member : members) {
            if (result.put(member.id(), member) != null)
                throw new IllegalArgumentException("Duplicate display in group");
        }
        return result;
    }

    DisplayState state(UUID id) {
        for (Member member : members) {
            if (member.id().equals(id)) return member.state();
        }
        return null;
    }

    static DisplayGroup capture(List<Display> roots) {
        List<Member> result = new ArrayList<>();
        for (Display root : roots) {
            if (root.isPassenger()) throw new IllegalArgumentException("Select a root display");
            captureTree(root, null, result);
        }
        return new DisplayGroup(result);
    }

    private static void captureTree(Display display, UUID parent, List<Member> result) {
        if (display.isRemoved() || result.size() >= MAX_MEMBERS)
            throw new IllegalArgumentException("Display group is unloaded or exceeds " + MAX_MEMBERS + " members");
        DisplayState captured = DisplayState.capture(display);
        CompoundTag data = captured.data();
        data.remove("Passengers");
        result.add(new Member(new DisplayState(captured.id(), captured.kind(), data), parent));
        for (Entity child : display.getPassengers()) {
            if (!(child instanceof Display passenger))
                throw new IllegalArgumentException("Grouping cannot modify non-display passengers");
            captureTree(passenger, display.getUUID(), result);
        }
    }

    /** Static orientation is baked into the transform on mount/dismount. */
    static Quaternionf orientation(DisplayState state, ViewAngles camera) {
        var angles = state.data().getListOrEmpty("Rotation");
        float yaw = angles.size() > 0 ? (float) DisplayState.number(angles.get(0)) : 0;
        float pitch = angles.size() > 1 ? (float) DisplayState.number(angles.get(1)) : 0;
        String billboard = state.data().getStringOr("billboard", "fixed");
        if (billboard.equals("vertical") || billboard.equals("center"))
            yaw = camera == null ? 0 : camera.yaw() - 180;
        if (billboard.equals("horizontal") || billboard.equals("center"))
            pitch = camera == null ? 0 : -camera.pitch();
        return new Quaternionf().rotateY((float) Math.toRadians(-yaw))
                .rotateX((float) Math.toRadians(pitch));
    }

    private static Matrix4f oriented(DisplayState state, ViewAngles camera) {
        return new Matrix4f().rotate(orientation(state, camera))
                .mul(state.transformation().getMatrix());
    }

    private static Vector3f offset(Vec3 vector) {
        return new Vector3f((float) vector.x, (float) vector.y, (float) vector.z);
    }

    private static void putMatrix(CompoundTag data, Matrix4f matrix) {
        if (!matrix.isFinite()) throw new IllegalArgumentException("Non-finite group transformation");
        Transformation transformation = new Transformation(matrix);
        // Decompose before encoding, including shear resulting from nonuniform scale.
        transformation.getLeftRotation();
        data.put("transformation", Transformation.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, transformation).getOrThrow());
    }

    private static DisplayState reanchor(DisplayState state, Vec3 anchor) {
        CompoundTag data = state.data();
        Matrix4f adjusted = new Matrix4f().translation(offset(state.position().subtract(anchor)))
                .mul(oriented(state, null));
        putMatrix(data, adjusted);
        ListTag angles = new ListTag();
        angles.add(FloatTag.valueOf(0));
        angles.add(FloatTag.valueOf(0));
        data.put("Rotation", angles);
        data.put("Pos", DisplayState.positionTag(anchor));
        return new DisplayState(state.id(), state.kind(), data);
    }

    DisplayGroup attachTo(UUID root) {
        DisplayState pivot = state(root);
        if (pivot == null) throw new IllegalArgumentException("Missing group root");
        List<Member> result = new ArrayList<>();
        for (Member member : members) {
            UUID parent = member.parent() == null && !member.id().equals(root) ? root : member.parent();
            result.add(new Member(reanchor(member.state(), pivot.position()), parent));
        }
        return new DisplayGroup(result);
    }

    /** Detach direct branches, leaving nested child relationships intact. */
    DisplayGroup detachChildren(UUID root) {
        Map<UUID, Member> byId = index();
        if (!byId.containsKey(root)) throw new IllegalArgumentException("Missing group root");
        Map<UUID, Vec3> anchors = new LinkedHashMap<>();
        for (Member member : members) {
            if (!root.equals(member.parent())) continue;
            DisplayState child = member.state();
            Matrix4f matrix = oriented(child, null);
            Vector3f point = child.kind() == DisplayState.Kind.BLOCK
                    ? matrix.transformPosition(new Vector3f(.5f, .5f, .5f))
                    : matrix.getTranslation(new Vector3f());
            anchors.put(child.id(), child.position().add(point.x, point.y, point.z));
        }
        if (anchors.isEmpty()) throw new IllegalArgumentException("This display has no grouped children");

        List<Member> result = new ArrayList<>();
        for (Member member : members) {
            if (member.id().equals(root)) {
                result.add(new Member(reanchor(member.state(), member.state().position()), null));
                continue;
            }
            Member branch = member;
            while (branch.parent() != null && !branch.parent().equals(root)) {
                branch = byId.get(branch.parent());
                if (branch == null) throw new IllegalArgumentException("Incomplete display group");
            }
            Vec3 anchor = anchors.get(branch.id());
            if (anchor == null) throw new IllegalArgumentException("Incomplete display group branch");
            result.add(new Member(reanchor(member.state(), anchor), root.equals(member.parent()) ? null : member.parent()));
        }
        return new DisplayGroup(result);
    }

    /**
     * Parent affine delta = new parent matrix × old parent matrix inverse.
     * Each descendant receives that delta precisely once, in world orientation.
     */
    DisplayGroup transformRoot(DisplayState replacement, ViewAngles camera) {
        DisplayState oldRoot = state(replacement.id());
        if (oldRoot == null) throw new IllegalArgumentException("Missing group root");
        boolean transformChanged = !oldRoot.transformation().getMatrix().equals(replacement.transformation().getMatrix())
                || !orientation(oldRoot, camera).equals(orientation(replacement, camera));
        Matrix4f delta = new Matrix4f();
        if (transformChanged && members.size() > 1) {
            Matrix4f previous = oriented(oldRoot, camera);
            float determinant = previous.determinant();
            if (!Float.isFinite(determinant) || Math.abs(determinant) < 1e-20f)
                throw new IllegalArgumentException("Group root has a singular transformation; ungroup before editing it");
            delta = oriented(replacement, camera).mul(previous.invert());
            if (!delta.isFinite()) throw new IllegalArgumentException("Invalid group transformation delta");
        }
        Vec3 movement = replacement.position().subtract(oldRoot.position());
        List<Member> result = new ArrayList<>();
        for (Member member : members) {
            if (member.id().equals(replacement.id())) {
                CompoundTag data = replacement.data();
                data.remove("Passengers");
                result.add(new Member(new DisplayState(replacement.id(), replacement.kind(), data), member.parent()));
                continue;
            }
            DisplayState child = member.state();
            CompoundTag data = child.data();
            // Keep entity origins together; the visible offsets live in the matrices.
            Vec3 newPosition = child.position().add(movement);
            data.put("Pos", DisplayState.positionTag(newPosition));
            if (transformChanged) {
                // Transform about the root entity origin even if a riding offset is present.
                Vec3 relative = child.position().subtract(oldRoot.position());
                Matrix4f matrix = new Matrix4f().translation(offset(relative.scale(-1)))
                        .mul(delta)
                        .mul(new Matrix4f().translation(offset(relative)))
                        .mul(oriented(child, camera));
                matrix = new Matrix4f().rotate(orientation(child, camera).invert()).mul(matrix);
                putMatrix(data, matrix);
            }
            result.add(new Member(new DisplayState(child.id(), child.kind(), data), member.parent()));
        }
        return new DisplayGroup(result);
    }

    /** Preserve non-geometric properties changed elsewhere during a live gesture. */
    DisplayGroup withCurrentProperties(DisplayGroup current, UUID root) {
        Map<UUID, Member> byId = current.index();
        List<Member> result = new ArrayList<>();
        for (Member member : members) {
            if (member.id().equals(root)) {
                result.add(member);
                continue;
            }
            CompoundTag merged = byId.get(member.id()).state().data();
            CompoundTag geometry = member.state().data();
            for (String key : List.of("Pos", "transformation")) {
                if (geometry.contains(key)) merged.put(key, geometry.get(key).copy());
                else merged.remove(key);
            }
            result.add(new Member(new DisplayState(member.id(), member.state().kind(), merged), member.parent()));
        }
        return new DisplayGroup(result);
    }

    DisplayGroup duplicate(DisplayState replacement) {
        Map<UUID, UUID> ids = new LinkedHashMap<>();
        for (Member member : members) ids.put(member.id(), UUID.randomUUID());
        DisplayGroup adjusted = transformRoot(replacement, null);
        List<Member> result = new ArrayList<>();
        for (Member member : adjusted.members()) {
            UUID id = ids.get(member.id());
            CompoundTag data = member.state().data();
            data.remove("UUID");
            data.remove("Passengers");
            result.add(new Member(new DisplayState(id, member.state().kind(), data),
                    member.parent() == null ? null : ids.get(member.parent())));
        }
        return new DisplayGroup(result);
    }
}

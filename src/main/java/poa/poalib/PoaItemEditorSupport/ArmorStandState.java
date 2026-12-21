package poa.poalib.PoaItemEditorSupport;

import net.minecraft.nbt.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.Rotations;

import java.util.List;
import java.util.UUID;

/** Native, detached snapshot; UUID and riding relationships are never copied into a template. */
record ArmorStandState(UUID id, CompoundTag data, double scale) {
    static final double MIN_SCALE = 0.0625, MAX_SCALE = 16;
    static final List<String> EDITABLE = List.of("Pos", "Rotation", "Pose", "equipment",
            "ShowArms", "NoGravity", "Marker", "Invisible", "NoBasePlate", "Small",
            "Invulnerable", "Glowing", "Silent", "CustomName", "CustomNameVisible", "DisabledSlots");

    ArmorStandState {
        data = editable(data);
    }

    private static CompoundTag editable(CompoundTag source) {
        var result = new CompoundTag();
        for (String key : EDITABLE) if (source.contains(key)) result.put(key, source.get(key).copy());
        return result;
    }

    @Override
    public CompoundTag data() { return data.copy(); }

    static ArmorStandState capture(ArmorStand stand) {
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, stand.registryAccess());
        stand.saveWithoutId(output);
        var data = output.buildResult();
        data.put("Pos", DisplayState.positionTag(stand.position()));
        data.put("Rotation", rotationTag(stand.getYRot()));
        var pose = new CompoundTag();
        for (Joint joint : Joint.values()) {
            if (joint == Joint.BASE) continue;
            pose.put(joint.key, anglesTag(joint.read(stand)));
        }
        data.put("Pose", pose);
        var attribute = stand.getAttribute(Attributes.SCALE);
        return new ArmorStandState(stand.getUUID(), data, attribute == null ? 1 : attribute.getBaseValue());
    }

    Vec3 position() { return vector(data.getListOrEmpty("Pos")); }

    float yaw() {
        var rotation = data.getListOrEmpty("Rotation");
        return rotation.isEmpty() ? 0 : (float) DisplayState.number(rotation.get(0));
    }

    Vec3 angles(Joint joint) {
        return vector(data.getCompoundOrEmpty("Pose").getListOrEmpty(joint.key));
    }

    static Vec3 vector(ListTag tag) {
        if (tag.size() != 3) throw new IllegalArgumentException("Expected three coordinates");
        return new Vec3(DisplayState.number(tag.get(0)), DisplayState.number(tag.get(1)), DisplayState.number(tag.get(2)));
    }

    static ListTag anglesTag(Vec3 value) {
        var list = new ListTag();
        list.add(FloatTag.valueOf((float) value.x));
        list.add(FloatTag.valueOf((float) value.y));
        list.add(FloatTag.valueOf((float) value.z));
        return list;
    }

    static ListTag rotationTag(float yaw) {
        var list = new ListTag();
        list.add(FloatTag.valueOf(yaw));
        list.add(FloatTag.valueOf(0));
        return list;
    }

    enum Joint {
        BASE(""), HEAD("Head"), BODY("Body"), LEFT_ARM("LeftArm"),
        RIGHT_ARM("RightArm"), LEFT_LEG("LeftLeg"), RIGHT_LEG("RightLeg");

        final String key;

        Joint(String key) { this.key = key; }

        Vec3 read(ArmorStand stand) {
            Rotations pose = switch (this) {
                case HEAD -> stand.getHeadPose();
                case BODY -> stand.getBodyPose();
                case LEFT_ARM -> stand.getLeftArmPose();
                case RIGHT_ARM -> stand.getRightArmPose();
                case LEFT_LEG -> stand.getLeftLegPose();
                case RIGHT_LEG -> stand.getRightLegPose();
                case BASE -> throw new IllegalArgumentException("Base rotation uses entity yaw");
            };
            return new Vec3(pose.x(), pose.y(), pose.z());
        }

        void write(ArmorStand stand, Vec3 angles) {
            var pose = new Rotations((float) angles.x, (float) angles.y, (float) angles.z);
            switch (this) {
                case HEAD -> stand.setHeadPose(pose);
                case BODY -> stand.setBodyPose(pose);
                case LEFT_ARM -> stand.setLeftArmPose(pose);
                case RIGHT_ARM -> stand.setRightArmPose(pose);
                case LEFT_LEG -> stand.setLeftLegPose(pose);
                case RIGHT_LEG -> stand.setRightLegPose(pose);
                case BASE -> throw new IllegalArgumentException("Base rotation uses entity yaw");
            }
        }
    }
}

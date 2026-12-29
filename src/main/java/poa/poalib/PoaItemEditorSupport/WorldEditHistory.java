package poa.poalib.PoaItemEditorSupport;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitPlayer;
import com.sk89q.worldedit.entity.BaseEntity;
import com.sk89q.worldedit.extension.input.ParserContext;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldedit.util.concurrency.LazyReference;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.biome.BiomeTypes;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.entity.EntityTypes;
import org.enginehub.linbus.stream.LinBinaryIO;
import org.enginehub.linbus.tree.LinRootEntry;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Axiom-style forward/backward history files. Only the server can mint a replay record. */
final class WorldEditHistory {
    record Delta(BlockVector3 position, BaseBlock before, BaseBlock after) {}
    record BiomeDelta(BlockVector3 position, BiomeType before, BiomeType after) {}
    record EntityDelta(UUID id, Vector3 position, float yaw, float pitch, BaseEntity state) {}
    record Changes(List<Delta> blocks, List<BiomeDelta> biomes, List<EntityDelta> entities) {}

    private static final int MAX_POINTS = 262_144;
    private static final int MAX_BINARY = 12 * 1024 * 1024;
    private static final int MAX_TAG = 4 * 1024 * 1024;
    private static final int IV_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final Path keyPath;
    private SecretKeySpec key;

    WorldEditHistory(Path folder) {
        keyPath = folder.resolve("world-editor-history.key");
    }

    private synchronized SecretKeySpec key() throws IOException {
        if (key != null) return key;
        Files.createDirectories(keyPath.getParent());
        if (!Files.exists(keyPath)) {
            byte[] value = new byte[32];
            random.nextBytes(value);
            try {
                Files.write(keyPath, value, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException ignored) {
                // Another editor initialized the key first.
            } finally {
                Arrays.fill(value, (byte) 0);
            }
        }
        byte[] value = Files.readAllBytes(keyPath);
        if (value.length != 32) throw new IOException("Invalid PoaLib history key");
        key = new SecretKeySpec(value, "AES");
        Arrays.fill(value, (byte) 0);
        return key;
    }

    private Cipher cipher(int mode, byte[] iv, UUID player, UUID world) throws IOException, GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key(), new GCMParameterSpec(128, iv));
        cipher.updateAAD(ByteBuffer.allocate(32)
                .putLong(player.getMostSignificantBits()).putLong(player.getLeastSignificantBits())
                .putLong(world.getMostSignificantBits()).putLong(world.getLeastSignificantBits()).array());
        return cipher;
    }

    String seal(UUID player, UUID world, List<Delta> deltas, List<EntityDelta> entities) throws IOException {
        if (deltas.isEmpty() && entities.isEmpty()) return null;
        if ((long) deltas.size() + entities.size() > MAX_POINTS)
            throw new IOException("Edit exceeds the history volume limit");
        var palette = new LinkedHashMap<BaseBlock, Integer>();
        for (var delta : deltas) {
            palette.computeIfAbsent(delta.before(), ignored -> palette.size());
            palette.computeIfAbsent(delta.after(), ignored -> palette.size());
        }
        var data = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(data))) {
            out.writeInt(entities.isEmpty() ? 1 : 3);
            out.writeInt(palette.size());
            for (var block : palette.keySet()) {
                out.writeUTF(block.toImmutableState().getAsString());
                var tag = block.getNbt();
                if (tag == null) {
                    out.writeInt(0);
                } else {
                    var bytes = new ByteArrayOutputStream();
                    LinBinaryIO.write(new DataOutputStream(bytes), new LinRootEntry("", tag));
                    if (bytes.size() > MAX_TAG) throw new IOException("A block entity exceeds the history size limit");
                    out.writeInt(bytes.size());
                    bytes.writeTo(out);
                }
                if (data.size() > MAX_BINARY) throw new IOException("Edit exceeds the history size limit");
            }
            out.writeInt(deltas.size());
            for (var delta : deltas) {
                var pos = delta.position();
                out.writeInt(pos.x());
                out.writeInt(pos.y());
                out.writeInt(pos.z());
                out.writeInt(palette.get(delta.before()));
                out.writeInt(palette.get(delta.after()));
            }
            if (!entities.isEmpty()) {
                out.writeInt(entities.size());
                for (var entity : entities) {
                    out.writeLong(entity.id().getMostSignificantBits());
                    out.writeLong(entity.id().getLeastSignificantBits());
                    out.writeDouble(entity.position().x());
                    out.writeDouble(entity.position().y());
                    out.writeDouble(entity.position().z());
                    out.writeFloat(entity.yaw());
                    out.writeFloat(entity.pitch());
                    out.writeUTF(entity.state().getType().id());
                    var tag = entity.state().getNbt();
                    if (tag == null) {
                        out.writeInt(0);
                    } else {
                        var bytes = new ByteArrayOutputStream();
                        LinBinaryIO.write(new DataOutputStream(bytes), new LinRootEntry("", tag));
                        if (bytes.size() > MAX_TAG) throw new IOException("An entity exceeds the history size limit");
                        out.writeInt(bytes.size());
                        bytes.writeTo(out);
                    }
                    if (data.size() > MAX_BINARY) throw new IOException("Edit exceeds the history size limit");
                }
            }
        }
        return sealPayload(player, world, data);
    }

    String sealBiomes(UUID player, UUID world, List<BiomeDelta> deltas) throws IOException {
        if (deltas.isEmpty()) return null;
        if (deltas.size() > MAX_POINTS) throw new IOException("Edit exceeds the history volume limit");
        var data = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(data))) {
            out.writeInt(2);
            out.writeInt(deltas.size());
            for (var delta : deltas) {
                var point = delta.position();
                out.writeInt(point.x());
                out.writeInt(point.y());
                out.writeInt(point.z());
                out.writeUTF(delta.before().id());
                out.writeUTF(delta.after().id());
            }
        }
        return sealPayload(player, world, data);
    }

    private String sealPayload(UUID player, UUID world, ByteArrayOutputStream data) throws IOException {
        if (data.size() > MAX_BINARY) throw new IOException("Edit exceeds the history size limit");
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, player, world).doFinal(data.toByteArray());
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException error) {
            throw new IOException("Could not protect editor history", error);
        }
    }

    Changes open(BukkitPlayer actor, World world, UUID worldId, String token) throws IOException {
        int maximum = MAX_BINARY + IV_BYTES + 16;
        if (token.isEmpty() || token.length() > 4 * ((maximum + 2) / 3))
            throw new IOException("Invalid history record size");
        var source = ByteBuffer.wrap(Base64.getDecoder().decode(token));
        if (source.remaining() <= IV_BYTES + 16 || source.remaining() > maximum)
            throw new IOException("Invalid history record size");
        byte[] iv = new byte[IV_BYTES];
        source.get(iv);
        byte[] ciphertext = new byte[source.remaining()];
        source.get(ciphertext);
        byte[] decoded;
        try {
            decoded = cipher(Cipher.DECRYPT_MODE, iv, actor.getUniqueId(), worldId).doFinal(ciphertext);
        } catch (GeneralSecurityException error) {
            throw new IOException("History belongs to another player, world, or server", error);
        }
        var manager = WorldEdit.getInstance();
        var context = new ParserContext();
        context.setActor(actor);
        context.setWorld(world);
        context.setRestricted(false);
        try (var in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(decoded)))) {
            int version = in.readInt();
            if (version == 2) return new Changes(List.of(), readBiomes(in), List.of());
            if (version != 1 && version != 3) throw new IOException("Unsupported history version");
            int minimum = version == 3 ? 0 : 1;
            int paletteSize = in.readInt();
            if (paletteSize < minimum || paletteSize > MAX_POINTS * 2) throw new IOException("Invalid history palette");
            var palette = new ArrayList<BaseBlock>(paletteSize);
            for (int index = 0; index < paletteSize; index++) {
                var block = manager.getBlockFactory().parseFromInput(in.readUTF(), context);
                int size = in.readInt();
                if (size < 0 || size > MAX_TAG) throw new IOException("Invalid history block entity");
                if (size > 0) {
                    var bytes = in.readNBytes(size);
                    if (bytes.length != size) throw new IOException("Truncated history block entity");
                    var tag = LinRootEntry.readFrom(LinBinaryIO.read(new DataInputStream(new ByteArrayInputStream(bytes)))).value();
                    block = block.toBaseBlock(LazyReference.computed(tag));
                }
                palette.add(block);
            }
            int total = in.readInt();
            if (total < minimum || total > MAX_POINTS) throw new IOException("Invalid history volume");
            var result = new ArrayList<Delta>(total);
            for (int index = 0; index < total; index++) {
                var pos = BlockVector3.at(in.readInt(), in.readInt(), in.readInt());
                result.add(new Delta(pos, palette.get(in.readInt()), palette.get(in.readInt())));
            }
            return new Changes(result, List.of(), version == 3 ? readEntities(in, MAX_POINTS - total) : List.of());
        }
    }

    private static List<EntityDelta> readEntities(DataInputStream in, int limit) throws IOException {
        int count = in.readInt();
        if (count < 1 || count > limit) throw new IOException("Invalid entity history volume");
        var entities = new ArrayList<EntityDelta>(count);
        for (int index = 0; index < count; index++) {
            var id = new UUID(in.readLong(), in.readLong());
            var position = Vector3.at(in.readDouble(), in.readDouble(), in.readDouble());
            float yaw = in.readFloat(), pitch = in.readFloat();
            var type = EntityTypes.get(in.readUTF());
            if (type == null || type == EntityTypes.PLAYER) throw new IOException("An entity type from this edit is unavailable");
            int size = in.readInt();
            if (size < 0 || size > MAX_TAG) throw new IOException("Invalid entity history tag size");
            BaseEntity state = new BaseEntity(type);
            if (size > 0) {
                var bytes = in.readNBytes(size);
                if (bytes.length != size) throw new IOException("Truncated entity history tag");
                var tag = LinRootEntry.readFrom(LinBinaryIO.read(new DataInputStream(new ByteArrayInputStream(bytes)))).value();
                state = new BaseEntity(type, LazyReference.computed(tag));
            }
            entities.add(new EntityDelta(id, position, yaw, pitch, state));
        }
        return entities;
    }

    private static List<BiomeDelta> readBiomes(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 1 || count > MAX_POINTS) throw new IOException("Invalid biome history volume");
        var deltas = new ArrayList<BiomeDelta>(count);
        for (int i = 0; i < count; i++) {
            var point = BlockVector3.at(in.readInt(), in.readInt(), in.readInt());
            var before = BiomeTypes.get(in.readUTF());
            var after = BiomeTypes.get(in.readUTF());
            if (before == null || after == null) throw new IOException("A biome from this edit is unavailable");
            deltas.add(new BiomeDelta(point, before, after));
        }
        return deltas;
    }

    static boolean matches(BaseBlock left, BaseBlock right) {
        if (!left.toImmutableState().equals(right.toImmutableState())) return false;
        var a = left.getNbt();
        var b = right.getNbt();
        if (Objects.equals(a, b)) return true;
        if (a == null || b == null) return false;
        var values = new HashMap<>(a.value());
        var other = new HashMap<>(b.value());
        for (String axis : List.of("x", "y", "z")) {
            values.remove(axis);
            other.remove(axis);
        }
        return values.equals(other);
    }
}

package poa.poalib;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class SpectatorHeads {
    private static final String CHANNEL = "poa:spectator_heads";
    private static final int HEAD_BYTES = 48;
    private static final int MAX_HEADS = 512;
    private static final double RANGE_SQUARED = 128 * 128;

    private final JavaPlugin plugin;
    private final BukkitTask ticker;
    private Set<UUID> receiving = Set.of();

    private record Head(Player player, Location eye, long chunkKey) {}

    SpectatorHeads(JavaPlugin plugin) {
        this.plugin = plugin;
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 2L);
    }

    void disable() {
        ticker.cancel();
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
        receiving = Set.of();
    }

    private void tick() {
        Set<UUID> active = new HashSet<>();
        for (var world : Bukkit.getWorlds()) {
            List<Head> spectators = new ArrayList<>();
            var players = world.getPlayers();
            for (var player : players) {
                if (player.getGameMode() == GameMode.SPECTATOR) {
                    var eye = player.getEyeLocation();
                    spectators.add(new Head(player, eye, Chunk.getChunkKey(eye)));
                }
            }
            if (spectators.isEmpty() && receiving.isEmpty()) continue;

            byte[] dimension = world.getKey().toString().getBytes(StandardCharsets.UTF_8);
            for (var viewer : players) {
                if (!viewer.getListeningPluginChannels().contains(CHANNEL)) continue;
                var id = viewer.getUniqueId();
                var visible = new ArrayList<Head>();
                if (viewer.getGameMode() != GameMode.SPECTATOR) {
                    var eye = viewer.getEyeLocation();
                    for (var head : spectators) {
                        if (eye.distanceSquared(head.eye) <= RANGE_SQUARED
                                && viewer.canSee(head.player) && viewer.isChunkSent(head.chunkKey)) {
                            visible.add(head);
                            if (visible.size() == MAX_HEADS) break;
                        }
                    }
                }

                if (!visible.isEmpty()) {
                    active.add(id);
                } else if (!receiving.contains(id)) {
                    continue;
                }
                viewer.sendPluginMessage(plugin, CHANNEL, encode(dimension, visible));
            }
        }
        receiving = active;
    }

    // A full snapshot replaces the previous one, including when the last head leaves.
    private static byte[] encode(byte[] dimension, List<Head> visible) {
        var buffer = ByteBuffer.allocate(2 * Short.BYTES + dimension.length + visible.size() * HEAD_BYTES);
        buffer.putShort((short) dimension.length).put(dimension).putShort((short) visible.size());
        for (var head : visible) {
            var id = head.player.getUniqueId();
            buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
            buffer.putDouble(head.eye.getX()).putDouble(head.eye.getY()).putDouble(head.eye.getZ());
            buffer.putFloat(head.eye.getYaw()).putFloat(head.eye.getPitch());
        }
        return buffer.array();
    }
}

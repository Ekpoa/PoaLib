package poa.poalib.PoaItemEditorSupport;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;
import poa.poalib.PoaLib;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** UUID/Creative-gated request transport. All session and Bukkit state is main-thread owned. */
public final class PoaItemEditorSupport implements PluginMessageListener, Listener {
    public static final String CONFIG_KEY = "PoaItemEditorSupport";
    private static final long GLOBAL_BYTES = 256L * 1024 * 1024;
    private static final int MAX_SESSIONS = 16;

    private final PoaLib plugin;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, RateWindow> rates = new HashMap<>();
    // A canceled worker may still hold its request until its completion reaches the main thread.
    private final Set<Session> retiredWorkers = new HashSet<>();

    private static final class RateWindow {
        long starts;
        int frames;
        long lastDenial;

        boolean accept(long now) {
            if (now - starts >= 1000) {
                starts = now;
                frames = 0;
            }
            return ++frames <= 512;
        }
    }
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_SESSIONS), task -> {
        Thread thread = new Thread(task, "PoaItemEditorSupport-codec");
        thread.setDaemon(true);
        return thread;
    });
    private BukkitTask ticker;
    private FaweWorldEditor worldEditor;
    private volatile boolean closed;

    private static final class Session {
        final Player player;
        final UUID world;
        final UUID request;
        final long expires = System.currentTimeMillis() + LargeMessage.TIMEOUT_MS;
        LargeMessage.Incoming incoming;
        LargeMessage.Outgoing outgoing;
        Predicate<Player> replyPermission;
        int framesPerTick = LargeMessage.FRAMES_PER_TICK;
        boolean processing;
        volatile boolean retired;

        Session(Player player, LargeMessage.Frame first) {
            this.player = player;
            world = player.getWorld().getUID();
            request = first.id();
            incoming = new LargeMessage.Incoming(first);
        }

        long bytes() {
            return (incoming == null ? 0 : incoming.data.length)
                    + (outgoing == null ? 0L : outgoing.data.length);
        }
    }

    public PoaItemEditorSupport(PoaLib plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        var fawe = Bukkit.getPluginManager().getPlugin("FastAsyncWorldEdit");
        if (fawe != null && fawe.isEnabled()) worldEditor = new FaweWorldEditor(fawe, plugin.getDataFolder().toPath());
        var messenger = plugin.getServer().getMessenger();
        messenger.registerIncomingPluginChannel(plugin, LargeMessage.REQUEST, this);
        messenger.registerOutgoingPluginChannel(plugin, LargeMessage.RESPONSE);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private boolean allowed(Player player) {
        return player.isOnline() && player.getGameMode() == GameMode.CREATIVE
                && plugin.getConfig().getStringList(CONFIG_KEY).contains(player.getUniqueId().toString());
    }

    private long reserved() {
        return sessions.values().stream().mapToLong(Session::bytes).sum()
                + retiredWorkers.stream().mapToLong(Session::bytes).sum();
    }

    private Session retire(UUID id) {
        Session session = sessions.remove(id);
        retainWorker(session);
        return session;
    }

    private void retainWorker(Session session) {
        if (session == null) return;
        session.retired = true;
        if (session.processing && session.outgoing == null) retiredWorkers.add(session);
    }

    @Override
    public void onPluginMessageReceived(@NotNull String channel, @NotNull Player player, byte @NotNull [] message) {
        if (!LargeMessage.REQUEST.equals(channel) || message.length > LargeMessage.MAX_FRAME
                || message.length < LargeMessage.HEADER || closed) return;
        if (!Bukkit.isPrimaryThread()) {
            byte[] copy = message.clone();
            Bukkit.getScheduler().runTask(plugin, () -> receive(player, copy));
            return;
        }
        receive(player, message);
    }

    private void receive(Player player, byte[] message) {
        if (closed || !player.isOnline()) return;
        LargeMessage.Frame frame;
        try { frame = LargeMessage.read(message); }
        catch (RuntimeException ignored) { return; }

        UUID id = player.getUniqueId();
        long now = System.currentTimeMillis();
        RateWindow rate = rates.computeIfAbsent(id, ignored -> new RateWindow());
        if (!allowed(player)) {
            retire(id);
            if (frame.index() == 0 && now - rate.lastDenial >= 1000) {
                rate.lastDenial = now;
                smallError(player, frame.id(), "Creative mode and PoaItemEditorSupport UUID authorization required");
            }
            return;
        }
        if (!rate.accept(now)) {
            Session rejected = retire(id);
            if (rejected != null)
                smallError(player, rejected.request, "Editor fragment rate exceeded; try again");
            return;
        }
        Session session = sessions.get(id);
        if (session != null && (session.player != player || !session.world.equals(player.getWorld().getUID())
                || System.currentTimeMillis() > session.expires)) {
            retire(id);
            session = null;
        }
        if (session == null) {
            if (frame.index() != 0) return;
            if (sessions.size() + retiredWorkers.size() >= MAX_SESSIONS || reserved() + frame.total() > GLOBAL_BYTES) {
                smallError(player, frame.id(), "Editor transport is busy; try again");
                return;
            }
            session = new Session(player, frame);
            sessions.put(id, session);
        }
        if (!session.request.equals(frame.id()) || session.processing || session.outgoing != null) return;
        try {
            session.incoming.append(frame);
            if (session.incoming.done()) process(session);
        } catch (RuntimeException error) {
            retire(id);
            smallError(player, frame.id(), "Invalid editor fragments");
        }
    }

    private void process(Session session) {
        session.processing = true;
        try {
            workers.execute(() -> {
                try {
                    var request = EditorRequests.prepare(EditorWire.parse(session.incoming.data), worldEditor);
                    schedule(() -> execute(session, request));
                } catch (RuntimeException error) {
                    schedule(() -> failure(session, error));
                }
            });
        } catch (RejectedExecutionException error) {
            failure(session, error);
        }
    }

    private void execute(Session session, EditorRequests.Prepared request) {
        if (!current(session)) {
            forgetFinished(session);
            return;
        }
        if (!allowed(session.player)) {
            session.processing = false;
            retire(session.player.getUniqueId());
            smallError(session.player, session.request, "Authorization revoked");
            return;
        }
        try {
            session.replyPermission = request.replyPermission();
            session.framesPerTick = request.framesPerTick();
            // Capture Bukkit state on this thread. FAWE operations run in the result worker.
            Supplier<com.google.gson.JsonElement> result = request.execute(session.player);
            workers.execute(() -> {
                if (session.retired) {
                    schedule(() -> forgetFinished(session));
                    return;
                }
                com.google.gson.JsonElement value;
                try {
                    value = result.get();
                } catch (RuntimeException error) {
                    schedule(() -> failure(session, error));
                    return;
                }
                try {
                    byte[] response = EditorWire.bytes(EditorWire.success(value));
                    schedule(() -> reply(session, response));
                } catch (RuntimeException error) {
                    schedule(() -> failure(session, new IllegalStateException(
                            "Operation executed, but response could not be encoded; refresh before retrying", error)));
                }
            });
        } catch (RuntimeException error) {
            failure(session, error);
        }
    }

    private void schedule(Runnable completion) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, completion);
    }

    private void forgetFinished(Session session) {
        sessions.remove(session.player.getUniqueId(), session);
        retiredWorkers.remove(session);
    }

    private boolean current(Session session) {
        return !closed && sessions.get(session.player.getUniqueId()) == session && session.player.isOnline()
                && session.world.equals(session.player.getWorld().getUID())
                && System.currentTimeMillis() <= session.expires;
    }

    private boolean authorized(Session session) {
        return allowed(session.player) && (session.replyPermission == null || session.replyPermission.test(session.player));
    }

    private void reply(Session session, byte[] response) {
        if (!current(session)) {
            forgetFinished(session);
            return;
        }
        if (!authorized(session)) {
            session.processing = false;
            retire(session.player.getUniqueId());
            smallError(session.player, session.request, "Authorization revoked");
            return;
        }
        session.processing = false;
        session.incoming = null;
        if (reserved() + response.length > GLOBAL_BYTES) {
            retire(session.player.getUniqueId());
            smallError(session.player, session.request, "Operation executed, but response exceeded the transport memory budget; refresh before retrying");
            return;
        }
        session.outgoing = new LargeMessage.Outgoing(session.request, response);
    }

    private void failure(Session session, Throwable error) {
        if (!current(session)) {
            forgetFinished(session);
            return;
        }
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        reply(session, EditorWire.bytes(EditorWire.failure(error.getMessage())));
    }

    private void smallError(Player player, UUID request, String message) {
        if (!player.isOnline()) return;
        try {
            var transfer = new LargeMessage.Outgoing(request, EditorWire.bytes(EditorWire.failure(message)));
            player.sendPluginMessage(plugin, LargeMessage.RESPONSE, transfer.next());
        } catch (RuntimeException ignored) {}
    }

    private void tick() {
        var iterator = sessions.entrySet().iterator();
        while (iterator.hasNext()) {
            Session session = iterator.next().getValue();
            if (!current(session) || !authorized(session)) {
                iterator.remove();
                retainWorker(session);
                if (session.player.isOnline()) smallError(session.player, session.request, "Editor request expired or authorization changed");
                continue;
            }
            if (session.outgoing == null) continue;
            try {
                for (int i = 0; i < session.framesPerTick && !session.outgoing.done(); i++)
                    session.player.sendPluginMessage(plugin, LargeMessage.RESPONSE, session.outgoing.next());
                if (session.outgoing.done()) iterator.remove();
            } catch (RuntimeException error) {
                iterator.remove();
            }
        }
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        retire(id);
        rates.remove(id);
        if (worldEditor != null) worldEditor.forget(id);
    }

    @EventHandler
    public void world(PlayerChangedWorldEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        retire(id);
        if (worldEditor != null) worldEditor.forget(id);
    }

    public void disable() {
        closed = true;
        if (ticker != null) ticker.cancel();
        sessions.clear();
        retiredWorkers.clear();
        rates.clear();
        if (worldEditor != null) worldEditor.clear();
        workers.shutdownNow();
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, LargeMessage.REQUEST);
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, LargeMessage.RESPONSE);
    }
}

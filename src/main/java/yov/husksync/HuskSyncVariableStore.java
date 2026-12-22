package yov.husksync;

import net.william278.husksync.BukkitHuskSync;
import net.william278.husksync.api.BukkitHuskSyncAPI;
import net.william278.husksync.data.Data;
import net.william278.husksync.data.DataHolder;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.data.Identifier;
import net.william278.husksync.user.User;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import yov.YOVPlugin;
import yov.config.VariableLimits;
import yov.metrics.YOVMetrics;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;

public class HuskSyncVariableStore {

    public record OfflineEditResult(boolean success, String message, Map<String, String> variables) {
        public static OfflineEditResult success(Map<String, String> variables) {
            return new OfflineEditResult(true, "ok", variables);
        }

        public static OfflineEditResult fail(String message) {
            return new OfflineEditResult(false, message, Collections.emptyMap());
        }
    }

    public record CurrentSnapshot(Map<String, String> variables, boolean online) {}

    private final YOVPlugin plugin;
    private final VariableLimits limits;
    private final YOVMetrics metrics;
    private final long shutdownWaitMillis;
    private final long userLookupTimeoutMillis;
    private final long dataReadTimeoutMillis;
    private final Object lifecycleLock = new Object();
    private final Map<UUID, CompletableFuture<Void>> offlineEditQueues = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<OfflineEditResult>> pendingOfflineEdits = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> pendingOfflineByPlayer = new HashMap<>();
    private int pendingOfflineCount;
    private CompletableFuture<Void> offlineEditReservationTail = CompletableFuture.completedFuture(null);

    private volatile ExecutorService storageWorkers;
    private volatile OnlineSnapshotQueries onlineQueries;
    private volatile BukkitHuskSync huskSync;
    private volatile BukkitHuskSyncAPI api;
    private volatile Identifier identifier;
    private volatile YovRedisDeltaBus deltaBus;
    private volatile boolean acceptingOfflineEdits;
    private volatile boolean closed;

    public HuskSyncVariableStore(YOVPlugin plugin) {
        this(plugin, VariableLimits.from(plugin.getConfig()), new YOVMetrics());
    }

    public HuskSyncVariableStore(YOVPlugin plugin, VariableLimits limits, YOVMetrics metrics) {
        this.plugin = plugin;
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.shutdownWaitMillis = Math.max(0L, plugin.getConfig()
                .getLong("husksync.shutdown-wait-millis", 5000L));
        this.userLookupTimeoutMillis = Math.max(1L, plugin.getConfig()
                .getLong("husksync.offline-user-lookup-timeout-millis", 5000L));
        this.dataReadTimeoutMillis = Math.max(1L, plugin.getConfig()
                .getLong("husksync.offline-data-read-timeout-millis", 5000L));
    }

    public boolean connect() {
        if (!prepare()) return false;
        try {
            connectRedis();
            return true;
        } catch (RuntimeException | LinkageError error) {
            close();
            plugin.getLogger().log(Level.SEVERE, "Could not connect YOV to Redis.", error);
            return false;
        }
    }

    public boolean prepare() {
        Plugin installed = Bukkit.getPluginManager().getPlugin("HuskSync");
        if (!(installed instanceof BukkitHuskSync bukkitHuskSync) || !installed.isEnabled()) {
            huskSync = null;
            api = null;
            identifier = null;
            acceptingOfflineEdits = false;
            return false;
        }

        try {
            BukkitHuskSyncAPI connectedApi = BukkitHuskSyncAPI.getInstance();
            Identifier connectedIdentifier = Identifier.from("yov", "variables");
            var registeredSerializer = connectedApi.getDataSerializer(connectedIdentifier);
            if (registeredSerializer.isEmpty()) {
                connectedApi.registerDataSerializer(
                        connectedIdentifier, new YovVariablesSerializer(bukkitHuskSync));
                registeredSerializer = connectedApi.getDataSerializer(connectedIdentifier);
            }
            if (registeredSerializer.isEmpty()) {
                throw new IllegalStateException("HuskSync did not register the YOV data serializer.");
            }
            if (registeredSerializer.get().getClass() != YovVariablesSerializer.class) {
                throw new IllegalStateException(
                        "A different serializer is already registered for yov:variables.");
            }

            YovRedisDeltaBus connectedDeltaBus = new YovRedisDeltaBus(
                    plugin, bukkitHuskSync, metrics);
            connectedDeltaBus.configure();

            // HuskSync's async wrappers schedule one Bukkit task per blocking lookup.
            // Keep capacity in the shared SQL pool for normal joins and saves during bulk edits.
            int poolSize = bukkitHuskSync.getSettings().getDatabase().getConnectionPool().getMaximumPoolSize();
            int concurrency = Math.clamp(poolSize / 2, 1, 8);
            int capacity = Math.toIntExact(Math.min(Integer.MAX_VALUE,
                    (long) limits.maxPendingApiCallsGlobal() + limits.maxPendingOfflineGlobal()));
            storageWorkers = new ThreadPoolExecutor(concurrency, concurrency, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(capacity),
                    Thread.ofVirtual().name("YOV storage-", 0L).factory());
            onlineQueries = new OnlineSnapshotQueries(plugin, bukkitHuskSync);
            huskSync = bukkitHuskSync;
            api = connectedApi;
            identifier = connectedIdentifier;
            deltaBus = connectedDeltaBus;
            acceptingOfflineEdits = false;
            closed = false;
            return true;
        } catch (Exception | LinkageError error) {
            YovRedisDeltaBus failedBus = deltaBus;
            if (failedBus != null) failedBus.close();
            huskSync = null;
            api = null;
            identifier = null;
            deltaBus = null;
            acceptingOfflineEdits = false;
            plugin.getLogger().log(Level.SEVERE,
                    "Failed to connect YOV storage and its delta channel to HuskSync.", error);
            return false;
        }
    }

    public void connectRedis() {
        YovRedisDeltaBus prepared = deltaBus;
        if (prepared == null || closed) throw new IllegalStateException("YOV storage was closed.");
        prepared.connect();
        synchronized (lifecycleLock) {
            if (closed || prepared != deltaBus) throw new IllegalStateException("YOV storage was closed.");
            acceptingOfflineEdits = true;
        }
    }

    public void activateOnlineEdits(BiFunction<UUID, YovDeltaOperation,
            CompletableFuture<OfflineEditResult>> handler) {
        if (handler == null) throw new IllegalArgumentException("Online edit handler must not be null.");
        YovRedisDeltaBus current = deltaBus;
        if (current == null || closed) {
            throw new IllegalStateException("YOV storage is not ready for cross-server edits.");
        }
        current.activate(handler::apply);
    }

    public boolean transferReloadStateTo(HuskSyncVariableStore replacement) {
        if (replacement == null || replacement == this) return replacement == this;
        YovRedisDeltaBus current = deltaBus;
        YovRedisDeltaBus target = replacement.deltaBus;
        return current != null && target != null && current.transferReceiptsTo(target);
    }

    public void close() {
        closeInternal();
    }

    public CompletableFuture<Boolean> prepareCloseForReload() {
        CompletableFuture<?>[] pending;
        long waitMillis;
        synchronized (lifecycleLock) {
            if (closed) return CompletableFuture.completedFuture(true);
            acceptingOfflineEdits = false;
            YovRedisDeltaBus currentBus = deltaBus;
            if (currentBus != null) currentBus.beginDrain();
            pending = closeWaiters();
            waitMillis = shutdownWaitMillis;
        }

        if (pending.length == 0 || allDone(pending)) {
            return CompletableFuture.completedFuture(true);
        }

        CompletableFuture<Boolean> drained = CompletableFuture.allOf(pending)
                .handle((ignored, error) -> allDone(pending));
        CompletableFuture<Boolean> timeout = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(waitMillis, TimeUnit.MILLISECONDS)
                .execute(() -> timeout.complete(false));
        return drained.applyToEither(timeout, result -> result).thenApply(success -> {
            if (success) return true;

            plugin.getLogger().warning("Timed out waiting for " + pendingOfflineEdits.size()
                    + " pending HuskSync edit(s); live reload was aborted.");
            synchronized (lifecycleLock) {
                if (!closed) {
                    acceptingOfflineEdits = true;
                    YovRedisDeltaBus currentBus = deltaBus;
                    if (currentBus != null) currentBus.abortDrain();
                }
            }
            return false;
        });
    }

    public boolean finishCloseForReload() {
        synchronized (lifecycleLock) {
            if (closed) return true;
            if (acceptingOfflineEdits
                    || !offlineEditReservationTail.isDone()
                    || pendingOfflineEdits.stream().anyMatch(operation -> !operation.isDone())
                    || hasPendingDeltaOperations()) {
                return false;
            }
            closed = true;
            acceptingOfflineEdits = false;
        }
        releaseResources();
        return true;
    }

    public void abortCloseForReload() {
        synchronized (lifecycleLock) {
            if (!closed) {
                acceptingOfflineEdits = true;
                YovRedisDeltaBus currentBus = deltaBus;
                if (currentBus != null) currentBus.abortDrain();
            }
        }
    }

    private boolean closeInternal() {
        CompletableFuture<?>[] pending;
        synchronized (lifecycleLock) {
            if (closed) return true;
            acceptingOfflineEdits = false;
            YovRedisDeltaBus currentBus = deltaBus;
            if (currentBus != null) currentBus.beginDrain();
            pending = closeWaiters();
        }
        // A disabled plugin cannot run any more Bukkit tasks. Do not block the main thread
        // waiting for an online check which can no longer start.
        if (onlineQueries != null) onlineQueries.close();
        boolean drained = true;
        if (pending.length > 0) {
            long waitMillis = shutdownWaitMillis;
            try {
                CompletableFuture.allOf(pending).get(waitMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException error) {
                drained = false;
                plugin.getLogger().warning("Timed out waiting for " + pendingOfflineEdits.size()
                        + " pending HuskSync edit(s) while closing YOV storage.");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                drained = false;
            } catch (Exception error) {
                drained = allDone(pending);
            }
        }

        synchronized (lifecycleLock) {
            closed = true;
            acceptingOfflineEdits = false;
        }
        releaseResources();
        return drained;
    }

    private <T> CompletableFuture<T> supplyStorage(Supplier<T> operation) {
        ExecutorService workers = storageWorkers;
        if (closed || workers == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("YOV storage is closed."));
        }
        try {
            return CompletableFuture.supplyAsync(operation, workers);
        } catch (java.util.concurrent.RejectedExecutionException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private void releaseResources() {
        OnlineSnapshotQueries queries = onlineQueries;
        onlineQueries = null;
        if (queries != null) queries.close();
        ExecutorService workers = storageWorkers;
        storageWorkers = null;
        if (workers != null) workers.shutdown();
        for (CompletableFuture<OfflineEditResult> operation : pendingOfflineEdits) {
            operation.complete(OfflineEditResult.fail(
                    "YOV storage closed before the edit was confirmed; the outcome is unknown. "
                            + "Do not automatically retry a numeric mutation."));
        }
        pendingOfflineEdits.clear();
        for (CompletableFuture<Void> tail : offlineEditQueues.values()) tail.cancel(false);
        offlineEditQueues.clear();
        offlineEditReservationTail.cancel(false);
        offlineEditReservationTail = CompletableFuture.completedFuture(null);
        YovRedisDeltaBus currentBus = deltaBus;
        deltaBus = null;
        if (currentBus != null) currentBus.close();
        huskSync = null;
        api = null;
        identifier = null;
    }

    public boolean isReady() {
        BukkitHuskSync connectedHuskSync = huskSync;
        YovRedisDeltaBus bus = deltaBus;
        return !closed && connectedHuskSync != null && connectedHuskSync.isEnabled()
                && api != null && identifier != null && bus != null && bus.isConnected();
    }

    public BukkitHuskSyncAPI api() {
        return api;
    }

    public Identifier identifier() {
        return identifier;
    }

    public CompletableFuture<Boolean> ownsCheckout(UUID playerId) {
        BukkitHuskSync backend = huskSync;
        YovRedisDeltaBus bus = deltaBus;
        if (closed || backend == null || bus == null) return CompletableFuture.completedFuture(false);
        String server = backend.getServerName();
        return bus.readCheckout(playerId).thenApply(owner -> owner.filter(server::equals).isPresent());
    }

    public void unlockPlayer(UUID playerId) {
        BukkitHuskSync currentHuskSync = huskSync;
        if (currentHuskSync != null && playerId != null) {
            currentHuskSync.unlockPlayer(playerId);
        }
    }

    void scheduleCleanup(UUID playerId, long delayTicks) {
        BukkitHuskSync backend = huskSync;
        Identifier key = identifier;
        if (backend == null || key == null) return;
        Map<Identifier, Data> data = backend.getPlayerCustomDataStore().get(playerId);
        if (data == null || !(data.get(key) instanceof YovVariablesData expected)) return;
        // The Bukkit scheduler can retain its last executed task until a new one is submitted.
        // The live custom-data map itself keeps the value alive for as long as it is needed.
        var original = new WeakReference<>(expected);
        Bukkit.getScheduler().runTaskLater(plugin,
                () -> cleanupAfterSave(backend, playerId, key, original, 60), delayTicks);
    }

    private void cleanupAfterSave(BukkitHuskSync backend, UUID playerId, Identifier key,
                                  WeakReference<YovVariablesData> original, int retries) {
        if (!backend.isEnabled() || original.refersTo(null) || Bukkit.getPlayer(playerId) != null) return;
        // LOCKSTEP unlocks after saving. Never drop a value from a new session or another plugin.
        if (backend.isLocked(playerId)) {
            if (retries > 0) Bukkit.getScheduler().runTaskLater(plugin,
                    () -> cleanupAfterSave(backend, playerId, key, original, retries - 1), 20L);
            return;
        }
        backend.getPlayerCustomDataStore().computeIfPresent(playerId, (id, data) -> {
            if (!(data.get(key) instanceof YovVariablesData current) || !original.refersTo(current)) return data;
            data.remove(key);
            return data.isEmpty() ? null : data;
        });
    }

    public Map<String, String> readVariables(DataHolder holder) {
        return readVariables(holder, identifier);
    }

    public void writeVariables(DataHolder holder, Map<String, String> variables) {
        Identifier currentIdentifier = identifier;
        if (holder == null || currentIdentifier == null) return;
        holder.setData(currentIdentifier, new YovVariablesData(normalize(variables)));
    }

    public void pushOnline(Player player, Map<String, String> variables) {
        if (player == null) throw new IllegalArgumentException("Player must not be null.");
        pushOnline(player.getUniqueId(), variables);
    }

    public void pushOnline(UUID playerId, Map<String, String> variables) {
        if (!isReady()) throw new IllegalStateException("HuskSync storage is not ready.");
        if (playerId == null) throw new IllegalArgumentException("Player UUID must not be null.");

        BukkitHuskSyncAPI currentApi = api;
        Identifier currentIdentifier = identifier;
        var user = currentApi.getOnlineUser(playerId).orElseThrow(() ->
                new IllegalStateException("Player is no longer online in HuskSync."));
        user.getCustomDataStore().put(
                currentIdentifier, new YovVariablesData(normalize(variables)));
    }

    public Map<String, String> readOnline(Player player) {
        if (!isReady() || player == null) return Collections.emptyMap();
        return readOnline(player.getUniqueId());
    }

    public Map<String, String> readOnline(UUID playerId) {
        if (!isReady() || playerId == null) return Collections.emptyMap();
        BukkitHuskSyncAPI currentApi = api;
        Identifier currentIdentifier = identifier;
        return currentApi.getOnlineUser(playerId)
                .map(user -> readVariables(user, currentIdentifier))
                .orElseGet(Collections::emptyMap);
    }

    public CompletableFuture<Map<String, String>> pullCurrent(String playerName) {
        if (!isReady() || playerName == null || playerName.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("HuskSync is not ready."));
        }

        return pullCurrentStrict(playerName);
    }

    public CompletableFuture<Map<String, String>> pullCurrent(UUID playerId) {
        if (!isReady() || playerId == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("HuskSync is not ready."));
        }
        return pullCurrentStrict(playerId);
    }

    public CompletableFuture<Map<String, String>> pullCurrentStrict(String playerName) {
        return currentSnapshot(playerName).thenApply(CurrentSnapshot::variables);
    }

    public CompletableFuture<CurrentSnapshot> currentSnapshot(String playerName) {
        if (!isReady()) return CompletableFuture.failedFuture(new IllegalStateException("HuskSync is not ready."));
        if (playerName == null || playerName.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Player name must not be blank."));
        }

        BukkitHuskSync backend = huskSync;
        return awaitOfflineEditReservations()
                .thenCompose(ignored -> supplyStorage(() -> backend.getDatabase().getUserByName(playerName))
                        .orTimeout(userLookupTimeoutMillis, TimeUnit.MILLISECONDS))
                .thenCompose(found -> {
                    User user = found.orElseThrow(() -> new IllegalArgumentException(
                            "Player '" + playerName + "' was not found in HuskSync."));
                    requireExactName(user, playerName);
                    return awaitQueue(offlineEditQueues, user.getUuid()).thenCompose(ignored -> readCurrent(user));
                });
    }

    public CompletableFuture<Map<String, String>> pullCurrentStrict(UUID playerId) {
        return currentSnapshot(playerId).thenApply(CurrentSnapshot::variables);
    }

    public CompletableFuture<CurrentSnapshot> currentSnapshot(UUID playerId) {
        return pullById(playerId, false);
    }

    public CompletableFuture<Map<String, String>> pullCurrentStrict(UUID playerId, String playerName) {
        return pullById(playerId, true).thenApply(CurrentSnapshot::variables);
    }

    private CompletableFuture<CurrentSnapshot> pullById(UUID playerId, boolean allowNewPlayer) {
        if (!isReady()) return CompletableFuture.failedFuture(new IllegalStateException("HuskSync is not ready."));
        if (playerId == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Player UUID must not be null."));
        }

        BukkitHuskSync backend = huskSync;
        return awaitOfflineEditReservations()
                .thenCompose(ignored -> awaitQueue(offlineEditQueues, playerId))
                .thenCompose(ignored -> supplyStorage(() -> backend.getDatabase().getUser(playerId))
                        .orTimeout(userLookupTimeoutMillis, TimeUnit.MILLISECONDS))
                .thenCompose(found -> {
                    if (found.isPresent()) return readCurrent(found.get());
                    if (allowNewPlayer) return CompletableFuture.completedFuture(new CurrentSnapshot(Map.of(), false));
                    return CompletableFuture.failedFuture(new IllegalArgumentException(
                            "Player '" + playerId + "' was not found in HuskSync."));
                });
    }

    private static void requireExactName(User user, String name) {
        if (!name.equals(user.getName())) {
            throw new OfflineSnapshot.Conflict(
                    "HuskSync returned a different player name. Use the exact spelling or the UUID.");
        }
    }

    private CompletableFuture<Optional<DataSnapshot.Packed>> queryOnline(User user) {
        OnlineSnapshotQueries queries = onlineQueries;
        if (queries == null) return CompletableFuture.failedFuture(new IllegalStateException("YOV storage is closed."));
        return queries.submit(user, dataReadTimeoutMillis);
    }

    private CompletableFuture<CurrentSnapshot> readCurrent(User user) {
        BukkitHuskSync backend = huskSync;
        YovRedisDeltaBus bus = deltaBus;
        Identifier key = identifier;
        if (closed || backend == null || bus == null || key == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("YOV storage is closed."));
        }
        UUID id = user.getUuid();
        return bus.readNetworkState(id).thenCompose(before -> {
            if (before.serverSwitchInProgress()) {
                throw new OfflineSnapshot.Conflict("Player is switching servers. Try again after login.");
            }
            if (before.ownerServer().isPresent()) {
                // A full HuskSync snapshot can be taken from a locked player before YOV is ready.
                // Ask the owner for its published variables, including an intentional empty map.
                return bus.request(before.ownerServer().get(), id, YovDeltaOperation.read()).thenCompose(reply -> {
                    if (!reply.success()) throw new OfflineSnapshot.Conflict(reply.message());
                    return bus.readNetworkState(id).thenApply(after -> {
                        if (!before.equals(after)) {
                            throw new OfflineSnapshot.Conflict("Player ownership changed during the read.");
                        }
                        return new CurrentSnapshot(normalize(reply.variables()), true);
                    });
                });
            }
            return queryOnline(user).thenCompose(reply -> {
                if (reply.isPresent()) {
                    throw new OfflineSnapshot.Conflict("Online player has no verified HuskSync owner.");
                }
                return supplyStorage(() -> {
                    OfflineSnapshot head = readStableOffline(backend, bus, user);
                    return new CurrentSnapshot(normalize(PackedVariables.read(backend, head.data(), key)), false);
                });
            });
        }).orTimeout(dataReadTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    private OfflineSnapshot readStableOffline(BukkitHuskSync backend, YovRedisDeltaBus bus, User user) {
        UUID id = user.getUuid();
        if (bus.editingOfflineNow(id)) throw new OfflineSnapshot.Conflict("An offline edit is in progress.");
        OfflineSnapshot head = OfflineSnapshot.read(backend, bus, user);
        var state = bus.readNetworkStateNow(id);
        if (state.ownerServer().isPresent() || state.serverSwitchInProgress() || bus.editingOfflineNow(id)) {
            throw new OfflineSnapshot.Conflict("Player connected or another server began editing this player.");
        }
        return head;
    }

    public CompletableFuture<OfflineEditResult> editOffline(String playerName,
                                                            YovDeltaOperation operation,
                                                            Function<Map<String, String>, OfflineEditResult> editor) {
        if (playerName == null || playerName.isBlank() || operation == null || editor == null) {
            return CompletableFuture.completedFuture(OfflineEditResult.fail("HuskSync is not ready."));
        }

        synchronized (lifecycleLock) {
            if (!isReady() || !acceptingOfflineEdits) {
                return CompletableFuture.completedFuture(OfflineEditResult.fail("HuskSync is not ready."));
            }
            OfflineEditPermit permit = reserveGlobalOfflinePermit();
            if (permit == null) return globalBackpressureFailure();
            String requestedName = playerName;
            BukkitHuskSync currentHuskSync = huskSync;
            Identifier currentIdentifier = identifier;
            return trackOfflineEdit(reserveNameEdit(
                    () -> supplyStorage(() -> currentHuskSync.getDatabase().getUserByName(playerName))
                            .orTimeout(userLookupTimeoutMillis, TimeUnit.MILLISECONDS),
                    user -> {
                        requireExactName(user, requestedName);
                        if (!reservePlayerOfflinePermit(permit, user.getUuid())) {
                            return playerBackpressureFailure(user.getUuid());
                        }
                        return enqueueOfflineEdit(
                                offlineEditQueues,
                                user.getUuid(),
                                () -> editCurrentData(
                                        user, currentHuskSync, currentIdentifier,
                                        operation, editor));
                    },
                    "Player '" + requestedName + "' was not found in HuskSync.")
                    .exceptionally(error -> offlineFailure(requestedName, error)), permit);
        }
    }

    public CompletableFuture<OfflineEditResult> editOffline(UUID playerId,
                                                            YovDeltaOperation operation,
                                                            Function<Map<String, String>, OfflineEditResult> editor) {
        if (playerId == null || operation == null || editor == null) {
            return CompletableFuture.completedFuture(OfflineEditResult.fail("HuskSync is not ready."));
        }

        synchronized (lifecycleLock) {
            if (!isReady() || !acceptingOfflineEdits) {
                return CompletableFuture.completedFuture(OfflineEditResult.fail("HuskSync is not ready."));
            }
            OfflineEditPermit permit = reserveGlobalOfflinePermit();
            if (permit == null) return globalBackpressureFailure();
            BukkitHuskSync currentHuskSync = huskSync;
            Identifier currentIdentifier = identifier;
            return trackOfflineEdit(reserveUuidEdit(permit, playerId, () ->
                    supplyStorage(() -> currentHuskSync.getDatabase().getUser(playerId))
                            .orTimeout(userLookupTimeoutMillis, TimeUnit.MILLISECONDS)
                            .thenCompose(optionalUser -> optionalUser
                                    .map(user -> editCurrentData(
                                            user, currentHuskSync, currentIdentifier,
                                            operation, editor))
                                    .orElseGet(() -> CompletableFuture.completedFuture(OfflineEditResult.fail(
                                            "Player '" + playerId + "' was not found in HuskSync.")))))
                    .exceptionally(error -> offlineFailure(playerId, error)), permit);
        }
    }

    private CompletableFuture<OfflineEditResult> trackOfflineEdit(
            CompletableFuture<OfflineEditResult> operation,
            OfflineEditPermit permit) {
        pendingOfflineEdits.add(operation);
        metrics.mutationAccepted(true);
        operation.whenComplete((result, error) -> {
            pendingOfflineEdits.remove(operation);
            releaseOfflinePermit(permit);
            metrics.mutationCompleted(true,
                    error == null && result != null && result.success());
        });
        return operation.thenApply(result -> result);
    }

    private OfflineEditPermit reserveGlobalOfflinePermit() {
        if (pendingOfflineCount >= limits.maxPendingOfflineGlobal()) return null;
        pendingOfflineCount++;
        return new OfflineEditPermit();
    }

    private boolean reservePlayerOfflinePermit(OfflineEditPermit permit, UUID playerId) {
        synchronized (lifecycleLock) {
            if (permit == null || permit.released || permit.playerId != null || playerId == null) {
                return false;
            }
            int pending = pendingOfflineByPlayer.getOrDefault(playerId, 0);
            if (pending >= limits.maxPendingOfflinePerPlayer()) return false;
            pendingOfflineByPlayer.put(playerId, pending + 1);
            permit.playerId = playerId;
            return true;
        }
    }

    private void releaseOfflinePermit(OfflineEditPermit permit) {
        if (permit == null) return;
        synchronized (lifecycleLock) {
            if (permit.released) return;
            permit.released = true;
            pendingOfflineCount = Math.max(0, pendingOfflineCount - 1);
            UUID playerId = permit.playerId;
            if (playerId == null) return;
            int remaining = pendingOfflineByPlayer.getOrDefault(playerId, 0) - 1;
            if (remaining <= 0) pendingOfflineByPlayer.remove(playerId);
            else pendingOfflineByPlayer.put(playerId, remaining);
        }
    }

    private CompletableFuture<OfflineEditResult> globalBackpressureFailure() {
        metrics.mutationRejected(YOVMetrics.RejectReason.BACKPRESSURE);
        return CompletableFuture.completedFuture(OfflineEditResult.fail(
                "Too many offline variable mutations are pending (limit "
                        + limits.maxPendingOfflineGlobal() + ")."));
    }

    private CompletableFuture<OfflineEditResult> playerBackpressureFailure(UUID playerId) {
        metrics.mutationRejected(YOVMetrics.RejectReason.BACKPRESSURE);
        return CompletableFuture.completedFuture(OfflineEditResult.fail(
                "Too many offline variable mutations are pending for player '"
                        + playerId + "' (limit " + limits.maxPendingOfflinePerPlayer() + ")."));
    }

    private CompletableFuture<OfflineEditResult> reserveUuidEdit(
            OfflineEditPermit permit, UUID playerId, Supplier<CompletableFuture<OfflineEditResult>> operationSupplier) {
        CompletableFuture<OfflineEditResult> exposed = new CompletableFuture<>();
        CompletableFuture<Void> previous = normalized(offlineEditReservationTail);
        CompletableFuture<Void> reservation = previous.thenRun(() -> {
            if (closed) {
                exposed.complete(OfflineEditResult.fail(
                        "YOV storage was closed before the edit started."));
                return;
            }
            // Reserve in submission order, including earlier requests still resolving a name.
            if (!reservePlayerOfflinePermit(permit, playerId)) {
                pipe(playerBackpressureFailure(playerId), exposed);
                return;
            }
            pipe(enqueueOfflineEdit(offlineEditQueues, playerId, operationSupplier), exposed);
        });
        offlineEditReservationTail = reservation.handle((ignored, error) -> {
            if (error != null) exposed.completeExceptionally(error);
            return null;
        });
        return exposed;
    }

    private CompletableFuture<OfflineEditResult> reserveNameEdit(
            Supplier<CompletableFuture<Optional<User>>> userLookup,
            Function<User, CompletableFuture<OfflineEditResult>> operationFactory,
            String missingUserMessage) {
        CompletableFuture<OfflineEditResult> exposed = new CompletableFuture<>();
        final CompletableFuture<Optional<User>> lookup;
        try {
            lookup = userLookup.get();
        } catch (RuntimeException error) {
            exposed.completeExceptionally(error);
            return exposed;
        }
        CompletableFuture<Void> previous = normalized(offlineEditReservationTail);
        CompletableFuture<Void> reservation = previous.thenCompose(ignored -> {
            if (closed) {
                exposed.complete(OfflineEditResult.fail(
                        "YOV storage was closed before the edit started."));
                return CompletableFuture.completedFuture(null);
            }
            return lookup.handle((optionalUser, error) -> {
                if (error != null) {
                    exposed.completeExceptionally(error);
                } else if (closed) {
                    exposed.complete(OfflineEditResult.fail(
                            "YOV storage was closed before the edit started."));
                } else if (optionalUser == null || optionalUser.isEmpty()) {
                    exposed.complete(OfflineEditResult.fail(missingUserMessage));
                } else {
                    try {
                        pipe(operationFactory.apply(optionalUser.get()), exposed);
                    } catch (RuntimeException operationError) {
                        exposed.completeExceptionally(operationError);
                    }
                }
                return null;
            });
        });
        offlineEditReservationTail = reservation.handle((ignored, error) -> {
            if (error != null) exposed.completeExceptionally(error);
            return null;
        });
        return exposed;
    }

    private void pipe(CompletableFuture<OfflineEditResult> source,
                      CompletableFuture<OfflineEditResult> target) {
        source.whenComplete((result, error) -> {
            if (error != null) target.completeExceptionally(error);
            else target.complete(result);
        });
    }

    private CompletableFuture<Void> awaitOfflineEditReservations() {
        synchronized (lifecycleLock) {
            return normalized(offlineEditReservationTail);
        }
    }

    private CompletableFuture<Void> normalized(CompletableFuture<Void> future) {
        return future.handle((result, error) -> null);
    }

    private boolean allDone(CompletableFuture<?>[] futures) {
        for (CompletableFuture<?> future : futures) {
            if (!future.isDone()) return false;
        }
        return true;
    }

    private CompletableFuture<?>[] closeWaiters() {
        List<CompletableFuture<?>> waiters = new ArrayList<>(pendingOfflineEdits);
        waiters.add(offlineEditReservationTail);
        YovRedisDeltaBus currentBus = deltaBus;
        if (currentBus != null) Collections.addAll(waiters, currentBus.pendingOperations());
        return waiters.toArray(CompletableFuture[]::new);
    }

    private boolean hasPendingDeltaOperations() {
        YovRedisDeltaBus currentBus = deltaBus;
        if (currentBus == null) return false;
        for (CompletableFuture<?> operation : currentBus.pendingOperations()) {
            if (!operation.isDone()) return true;
        }
        return false;
    }

    private <K> CompletableFuture<Void> awaitQueue(Map<K, CompletableFuture<Void>> queues, K key) {
        CompletableFuture<Void> tail = queues.get(key);
        return tail == null
                ? CompletableFuture.completedFuture(null)
                : tail.handle((result, error) -> null);
    }

    private OfflineEditResult offlineFailure(Object player, Throwable error) {
        Throwable cause = error;
        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof OfflineSnapshot.Conflict) return OfflineEditResult.fail(cause.getMessage());
        plugin.getLogger().log(Level.WARNING, "Failed to edit HuskSync data for " + player + ".", error);
        return OfflineEditResult.fail("Failed to edit HuskSync data. See console.");
    }

    private <K> CompletableFuture<OfflineEditResult> enqueueOfflineEdit(
            Map<K, CompletableFuture<Void>> queues,
            K key,
            Supplier<CompletableFuture<OfflineEditResult>> operationSupplier) {
        AtomicReference<CompletableFuture<OfflineEditResult>> operation = new AtomicReference<>();
        CompletableFuture<Void> queueTail = queues.compute(key, (ignored, previousTail) -> {
            CompletableFuture<Void> ready = previousTail == null
                    ? CompletableFuture.completedFuture(null)
                    : previousTail.handle((result, error) -> null);
            CompletableFuture<OfflineEditResult> queued = ready.thenCompose(ignoredResult -> operationSupplier.get());
            operation.set(queued);
            return queued.handle((result, error) -> null);
        });
        queueTail.whenComplete((ignored, error) -> queues.remove(key, queueTail));
        return operation.get();
    }

    private CompletableFuture<OfflineEditResult> editCurrentData(
            User user, BukkitHuskSync backend, Identifier key, YovDeltaOperation operation,
            Function<Map<String, String>, OfflineEditResult> editor) {
        YovRedisDeltaBus bus = deltaBus;
        if (closed || bus == null) {
            return CompletableFuture.completedFuture(OfflineEditResult.fail("YOV storage is unavailable."));
        }
        return bus.readNetworkState(user.getUuid()).thenCompose(state -> {
            if (state.ownerServer().isPresent()) {
                return bus.request(state.ownerServer().get(), user.getUuid(), operation);
            }
            if (state.serverSwitchInProgress()) return CompletableFuture.completedFuture(serverSwitchFailure());

            // A missing checkout alone does not establish that the player is offline.
            return queryOnline(user).thenCompose(online -> {
                if (online.isPresent()) {
                    return CompletableFuture.completedFuture(OfflineEditResult.fail(
                            "Player is online without a verified owner. No offline edit was made."));
                }
                return prepareOfflineEdit(backend, bus, user, key, editor, 0);
            });
        });
    }

    private CompletableFuture<OfflineEditResult> prepareOfflineEdit(
            BukkitHuskSync backend, YovRedisDeltaBus bus, User user, Identifier key,
            Function<Map<String, String>, OfflineEditResult> editor, int waits) {
        return supplyStorage(() -> readStableOffline(backend, bus, user))
                .orTimeout(dataReadTimeoutMillis, TimeUnit.MILLISECONDS)
                .thenCompose(base -> {
                    long nextSecond = (base.data().getTimestamp().toEpochSecond() + 1L) * 1000L;
                    long waitMillis = nextSecond - System.currentTimeMillis();
                    if (waitMillis > 0) {
                        if (waitMillis > 5000L || waits >= 2) {
                            return CompletableFuture.completedFuture(OfflineEditResult.fail(
                                    "The snapshot clock is ahead or player data keeps changing. Retry later."));
                        }
                        return CompletableFuture.runAsync(() -> { },
                                        CompletableFuture.delayedExecutor(waitMillis, TimeUnit.MILLISECONDS))
                                .thenCompose(ignored -> prepareOfflineEdit(backend, bus, user, key, editor, waits + 1));
                    }
                    // A timed-out read must never start a write. Once insertion begins, await confirmation.
                    return supplyStorage(() -> saveOffline(backend, bus, user, key, base, editor));
                });
    }

    private OfflineEditResult saveOffline(BukkitHuskSync backend, YovRedisDeltaBus bus,
                                          User user, Identifier key, OfflineSnapshot base,
                                          Function<Map<String, String>, OfflineEditResult> editor) {
        if (closed) return OfflineEditResult.fail("YOV storage is closed.");
        UUID id = user.getUuid();
        var acquired = bus.tryOfflineLease(id);
        if (acquired.isEmpty()) return OfflineEditResult.fail("Another server is editing this player.");
        try (var lease = acquired.get()) {
            OfflineSnapshot current = OfflineSnapshot.read(backend, bus, user);
            if (!java.util.Arrays.equals(current.loginCache(), base.loginCache())
                    || !PackedVariables.sameVersion(backend, current.data(), base.data())) {
                return OfflineEditResult.fail("Player data changed during the offline edit. Retry later.");
            }
            Map<String, String> variables = normalize(PackedVariables.read(backend, current.data(), key));
            OfflineEditResult result = editor.apply(variables);
            if (!result.success()) return result;
            DataSnapshot.Packed updated = PackedVariables.replace(backend, current.data(), key, normalize(variables));

            var state = bus.readNetworkStateNow(id);
            if (state.ownerServer().isPresent() || state.serverSwitchInProgress()) return serverSwitchFailure();
            if (closed || !lease.isHeld()) return OfflineEditResult.fail("The offline edit expired before saving.");
            if (updated.getTimestamp().toEpochSecond() <= current.data().getTimestamp().toEpochSecond()) {
                return OfflineEditResult.fail("The snapshot clock changed before saving. Retry later.");
            }
            return commitOffline(backend, bus, user, current, updated, lease,
                    new OfflineEditResult(true, result.message(), variables));
        }
    }

    private OfflineEditResult commitOffline(BukkitHuskSync backend, YovRedisDeltaBus bus, User user,
                                            OfflineSnapshot base, DataSnapshot.Packed updated,
                                            YovRedisDeltaBus.OfflineLease lease, OfflineEditResult result) {
        var database = backend.getDatabase();
        try {
            database.addSnapshotWithoutRotation(user, updated);
            if (database.getSnapshot(user, updated.getId())
                    .filter(stored -> PackedVariables.sameVersion(backend, stored, updated)).isEmpty()) {
                return rollBack(backend, user, updated, "HuskSync did not confirm the database write.");
            }
            if (!lease.evictUnchangedCache(base.loginCache())) {
                return rollBack(backend, user, updated, "The player, login cache or offline lease changed.");
            }
            var state = bus.readNetworkStateNow(user.getUuid());
            if (state.ownerServer().isPresent() || state.serverSwitchInProgress()) {
                return rollBack(backend, user, updated, "Player connected during the offline edit.");
            }
            if (database.getLatestSnapshot(user).filter(head -> head.getId().equals(updated.getId())).isEmpty()
                    || !lease.isHeld()) {
                return rollBack(backend, user, updated, "The latest database snapshot could not be confirmed.");
            }
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not confirm the offline YOV edit for " + user.getUuid(), error);
            return rollBack(backend, user, updated, "Could not confirm the offline edit.");
        }
        pruneConfirmedOfflineSnapshots(backend, user, updated);
        return result;
    }

    private OfflineEditResult rollBack(BukkitHuskSync backend, User user,
                                       DataSnapshot.Packed updated, String reason) {
        boolean removed = false;
        try {
            removed = backend.getDatabase().deleteSnapshot(user, updated.getId());
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not roll back YOV snapshot " + updated.getId(), error);
        }
        String outcome = removed ? "The provisional snapshot was rolled back."
                : "Could not verify removal of provisional snapshot " + updated.getId() + ".";
        return OfflineEditResult.fail(reason + " " + outcome
                + " The outcome is unknown. Do not automatically retry a numeric mutation.");
    }

    private void pruneConfirmedOfflineSnapshots(
            BukkitHuskSync currentHuskSync, User user, DataSnapshot.Packed confirmedSnapshot) {
        try {
            int retained = Math.max(1, currentHuskSync.getSettings().getSynchronization()
                    .getMaxUserDataSnapshots());
            var database = currentHuskSync.getDatabase();
            int unpinnedCount = database.getUnpinnedSnapshotCount(user);
            if (unpinnedCount <= retained) return;

            List<DataSnapshot.Packed> history = database.getAllSnapshots(user);
            List<DataSnapshot.Packed> unpinned = history.stream()
                    .filter(snapshot -> !snapshot.isPinned())
                    .sorted(Comparator.comparing(DataSnapshot.Packed::getTimestamp).reversed())
                    .toList();
            // HuskSync's count reads SQL flags, while getAllSnapshots reads flags from the payloads.
            // Its delete-by-ID operation does not protect a pinned row. Leave uncertain history intact.
            if (unpinned.size() != unpinnedCount || history.stream().anyMatch(DataSnapshot.Packed::isInvalid)
                    || unpinned.stream().noneMatch(entry -> entry.getId().equals(confirmedSnapshot.getId()))) {
                plugin.getLogger().warning("Skipped YOV history cleanup for " + user.getUuid()
                        + ". Check HuskSync snapshot history and pinned flags.");
                return;
            }
            int attempted = 0;
            for (int index = retained; index < unpinned.size() && attempted < 64; index++) {
                DataSnapshot.Packed candidate = unpinned.get(index);
                if (candidate.getId().equals(confirmedSnapshot.getId())
                        || !candidate.getTimestamp().isBefore(confirmedSnapshot.getTimestamp())) {
                    continue;
                }
                attempted++;
                Optional<DataSnapshot.Packed> current = database.getSnapshot(user, candidate.getId());
                if (current.isEmpty() || current.get().isPinned() || current.get().isInvalid()
                        || database.getUnpinnedSnapshotCount(user) != unpinnedCount) return;
                if (!database.deleteSnapshot(user, candidate.getId())) return;
                unpinnedCount--;
            }
        } catch (RuntimeException cleanupError) {
            plugin.getLogger().log(Level.WARNING,
                    "Offline YOV data was committed for " + user.getUuid()
                            + " but old HuskSync snapshots could not be pruned.", cleanupError);
        }
    }

    private OfflineEditResult serverSwitchFailure() {
        return OfflineEditResult.fail(
                "Player is switching servers; retry after HuskSync synchronization completes.");
    }

    private static final class OfflineEditPermit {
        private UUID playerId;
        private boolean released;
    }

    private Map<String, String> readVariables(DataHolder holder, Identifier currentIdentifier) {
        if (holder == null || currentIdentifier == null) return Collections.emptyMap();

        Optional<? extends Data> data = holder.getData(currentIdentifier);
        if (data.isPresent() && data.get() instanceof YovVariablesData yovData) {
            return normalize(yovData.getVariables());
        }

        Data direct = holder.getData().get(currentIdentifier);
        if (direct instanceof YovVariablesData yovData) {
            return normalize(yovData.getVariables());
        }

        if (data.isPresent() || direct != null) {
            throw new IllegalStateException("Another data type occupies yov:variables.");
        }
        return Collections.emptyMap();
    }

    public Map<String, String> normalize(Map<String, String> variables) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (variables == null || variables.isEmpty()) return normalized;
        if (variables.size() > limits.maxVariablesPerPlayer()) {
            throw new IllegalArgumentException("HuskSync YOV snapshot has too many variables ("
                    + variables.size() + "/" + limits.maxVariablesPerPlayer() + ").");
        }

        for (Map.Entry<String, String> entry : variables.entrySet()) {
            String rawKey = entry.getKey();
            String value = entry.getValue();
            if (rawKey == null || value == null) {
                throw new IllegalArgumentException(
                        "HuskSync YOV snapshot contains a null variable name or value.");
            }
            if (rawKey.length() > limits.maxVariableNameBytes()
                    || value.length() > limits.maxValueBytes()) {
                throw new IllegalArgumentException(
                        "HuskSync YOV snapshot contains an oversized variable.");
            }
            String key = normalizeVariable(rawKey);
            if (key == null) {
                throw new IllegalArgumentException(
                        "HuskSync YOV snapshot contains an empty variable name.");
            }
            Optional<String> invalidEntry = limits.validateEntry(key, value);
            if (invalidEntry.isPresent()) {
                throw new IllegalArgumentException(
                        "Invalid HuskSync YOV snapshot: " + invalidEntry.get());
            }
            if (normalized.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("HuskSync has duplicate YOV variables after normalization: " + key);
            }
        }

        limits.validateSnapshot(normalized).ifPresent(violation -> {
            throw new IllegalArgumentException("Invalid HuskSync YOV snapshot: " + violation);
        });

        return normalized;
    }

    public String normalizeVariable(String variable) {
        if (variable == null) return null;
        String normalized = variable.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }
}

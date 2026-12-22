package yov.husksync;

import net.william278.husksync.BukkitHuskSync;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.user.User;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Schedules the Bukkit part of HuskSync lookups without starting a worker for every UUID in a burst. */
final class OnlineSnapshotQueries implements AutoCloseable {
    private static final int PER_TICK = 32;

    private final Plugin plugin;
    private final BukkitHuskSync backend;
    private final LinkedHashSet<Query> pending = new LinkedHashSet<>();
    private boolean scheduled;
    private boolean closed;

    OnlineSnapshotQueries(Plugin plugin, BukkitHuskSync backend) {
        this.plugin = plugin;
        this.backend = backend;
    }

    CompletableFuture<Optional<DataSnapshot.Packed>> submit(User user, long timeoutMillis) {
        Query query = new Query(user, new CompletableFuture<>());
        synchronized (pending) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("YOV storage is closed."));
            pending.add(query);
        }
        query.result().orTimeout(timeoutMillis, TimeUnit.MILLISECONDS).whenComplete((snapshot, error) -> {
            if (error == null) return;
            // A timeout frees the caller's admission slot. Free the queued work at the same time.
            synchronized (pending) {
                pending.remove(query);
            }
        });
        schedule();
        return query.result();
    }

    private void schedule() {
        synchronized (pending) {
            if (closed || scheduled || pending.isEmpty()) return;
            scheduled = true;
        }
        try {
            // A zero-delay task submitted while the scheduler is draining can run in the same tick.
            Bukkit.getScheduler().runTaskLater(plugin, this::startBatch, 1L);
        } catch (RuntimeException error) {
            failPending(error);
        }
    }

    private void startBatch() {
        // getOnlineUserData can capture a local inventory and dispatches a Bukkit async task for
        // each network request. Only the initial call belongs on the main thread.
        for (int i = 0; i < PER_TICK; i++) {
            Query query;
            synchronized (pending) {
                if (pending.isEmpty()) break;
                query = pending.removeFirst();
            }
            if (query.result().isDone()) continue;
            try {
                backend.getRedisManager().getOnlineUserData(UUID.randomUUID(), query.user(), DataSnapshot.SaveCause.API)
                        .whenComplete((snapshot, error) -> {
                            if (error == null) query.result().complete(snapshot);
                            else query.result().completeExceptionally(error);
                        });
            } catch (RuntimeException | LinkageError error) {
                query.result().completeExceptionally(error);
            }
        }
        synchronized (pending) {
            scheduled = false;
        }
        schedule();
    }

    private void failPending(Throwable error) {
        List<Query> cancelled;
        synchronized (pending) {
            scheduled = false;
            cancelled = List.copyOf(pending);
            pending.clear();
        }
        cancelled.forEach(query -> query.result().completeExceptionally(error));
    }

    @Override
    public void close() {
        synchronized (pending) {
            closed = true;
        }
        failPending(new IllegalStateException("YOV storage closed before the online check."));
    }

    private record Query(User user, CompletableFuture<Optional<DataSnapshot.Packed>> result) {}
}

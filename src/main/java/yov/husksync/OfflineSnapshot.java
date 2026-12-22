package yov.husksync;

import net.william278.husksync.HuskSync;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.user.User;

import java.util.List;

/** Only called from a storage worker. The Redis value is binary and must survive an aborted edit. */
record OfflineSnapshot(DataSnapshot.Packed data, byte[] loginCache) {
    static OfflineSnapshot read(HuskSync backend, YovRedisDeltaBus bus, User user) {
        var database = backend.getDatabase();
        DataSnapshot.Packed head = database.getLatestSnapshot(user)
                .orElseThrow(() -> new Conflict("No readable HuskSync snapshot for this player."));
        byte[] bytes = bus.readLoginCacheNow(user.getUuid());
        DataSnapshot.Packed cached = bytes == null ? null : DataSnapshot.deserialize(backend, bytes);
        // A restored Redis cache can agree with the older of two rows in the same SQL second.
        // Only the timestamps inside the packed history retain the original precision.
        return new OfflineSnapshot(verified(backend, head, database.getAllSnapshots(user), cached), bytes);
    }

    static DataSnapshot.Packed verified(HuskSync backend, DataSnapshot.Packed selected,
                                        List<DataSnapshot.Packed> snapshots, DataSnapshot.Packed cached) {
        DataSnapshot.Packed sameId = snapshots.stream()
                .filter(entry -> entry.getId().equals(selected.getId()))
                .findFirst().orElseThrow(() -> new Conflict("Could not verify the current HuskSync snapshot."));
        if (!PackedVariables.sameVersion(backend, selected, sameId)) {
            throw new Conflict("Could not verify the current HuskSync snapshot.");
        }
        DataSnapshot.Packed latest = selected;
        for (DataSnapshot.Packed entry : snapshots) {
            if (entry.getTimestamp().isAfter(latest.getTimestamp())) latest = entry;
        }
        for (DataSnapshot.Packed entry : snapshots) {
            if (!entry.getId().equals(latest.getId()) && entry.getTimestamp().isEqual(latest.getTimestamp())) {
                throw new Conflict("Multiple HuskSync snapshots have the same latest timestamp.");
            }
        }
        if (latest.isInvalid() || (cached != null && !PackedVariables.sameVersion(backend, latest, cached))) {
            throw new Conflict("HuskSync SQL and Redis snapshots disagree or are invalid. Check player data.");
        }
        return latest;
    }

    static final class Conflict extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Conflict(String message) {
            super(message);
        }
    }
}

package yov.husksync;

import com.google.gson.JsonParser;
import net.william278.husksync.HuskSync;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.libraries.desertwell.util.Version;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OfflineSnapshotTest {
    private static class Snapshot extends DataSnapshot.Packed {
        private final String payload;

        Snapshot(String time) {
            this(UUID.randomUUID(), time, "{}");
        }

        Snapshot(UUID id, String time, String payload) {
            super(id, false, OffsetDateTime.parse(time), "API", "test",
                    Map.of(), Version.fromString("26.3"), "BUKKIT", 5);
            this.payload = payload;
        }

        @Override public String asJson(HuskSync backend) {
            return "{\"data\":" + payload + "}";
        }
    }

    @Test
    void matchingVersionAndTimeCannotHideDifferentPluginData() {
        UUID id = UUID.randomUUID();
        String time = "2026-01-01T10:00:00.01Z";
        String payload = "{\"yov:variables\":\"abc\",\"other:key\":\"456\"}";
        var stored = new Snapshot(id, time, payload);
        assertTrue(PackedVariables.sameVersion(null, stored,
                new Snapshot(id, time, "{\"other:key\":\"456\",\"yov:variables\":\"abc\"}")));
        assertFalse(PackedVariables.sameVersion(null, stored,
                new Snapshot(id, time, payload.replace("abc", "def"))));
        assertFalse(PackedVariables.sameVersion(null, stored,
                new Snapshot(id, time, payload.replace("456", "654"))));
        assertFalse(PackedVariables.sameVersion(null, stored, new Snapshot(UUID.randomUUID(), time, payload)));
    }

    @Test
    void chooseLatestWithinTheSameSqlSecondRegardlessOfQueryOrder() {
        var first = new Snapshot("2026-01-01T10:00:00.01Z");
        var second = new Snapshot("2026-01-01T11:00:00.02+01:00");
        assertSame(second, OfflineSnapshot.verified(null, first, List.of(first, second), null));
        assertSame(second, OfflineSnapshot.verified(null, second, List.of(second, first), null));
    }

    @Test
    void restoredCacheMatchingAnOlderSqlRowMustNotHideANewerSave() {
        var first = new Snapshot("2026-01-01T10:00:00.15Z");
        var second = new Snapshot("2026-01-01T10:00:00.43Z");
        var history = List.<DataSnapshot.Packed>of(first, second);
        assertThrows(OfflineSnapshot.Conflict.class, () -> OfflineSnapshot.verified(null, first, history, first));
        assertThrows(OfflineSnapshot.Conflict.class, () -> OfflineSnapshot.verified(null, second, history, first));
        assertSame(second, OfflineSnapshot.verified(null, first, history, second));
    }

    @Test
    void refuseAnInPlaceChangeBetweenSqlReadsEvenWithTheSameIdAndTime() {
        String timestamp = "2026-01-01T10:00:00.42Z";
        var first = new Snapshot(timestamp);
        var changed = new Snapshot(first.getId(), timestamp, "{\"other:key\":\"changed\"}");
        assertThrows(OfflineSnapshot.Conflict.class,
                () -> OfflineSnapshot.verified(null, first, List.of(changed), first));
    }

    @Test
    void refuseAmbiguousOrChangingHistory() {
        var first = new Snapshot("2026-01-01T10:00:00.1Z");
        var other = new Snapshot("2026-01-01T11:00:00.1+01:00");
        assertThrows(OfflineSnapshot.Conflict.class,
                () -> OfflineSnapshot.verified(null, first, List.of(first, other), null));
        assertThrows(OfflineSnapshot.Conflict.class, () -> OfflineSnapshot.verified(null, first, List.of(other), null));
        assertThrows(OfflineSnapshot.Conflict.class, () -> OfflineSnapshot.verified(null, first, List.of(), null));
    }

    @Test
    void distinguishMissingAndBrokenSectionsWithoutUnpackingOtherPlugins() {
        var root = JsonParser.parseString("{\"data\":{\"other:example\":\"not-json\"}}").getAsJsonObject();
        String key = "yov:variables";
        assertTrue(PackedVariables.readSection(root, key).isEmpty());
        var sections = root.getAsJsonObject("data");
        sections.addProperty(key, "{bad");
        assertThrows(IllegalArgumentException.class, () -> PackedVariables.readSection(root, key));
        sections.addProperty(key, "{\"variables\":{\"coins\":\"10\"}}");
        assertEquals(Map.of("coins", "10"), PackedVariables.readSection(root, key));
        assertEquals("not-json", sections.get("other:example").getAsString());
        root.remove("data");
        assertThrows(IllegalArgumentException.class, () -> PackedVariables.readSection(root, key));
    }
}

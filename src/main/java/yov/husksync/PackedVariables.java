package yov.husksync;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.william278.husksync.HuskSync;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.data.Identifier;

import java.util.Map;

/**
 * HuskSync 4.1 discards unregistered sections on unpack/pack. Read the packed
 * envelope through its adapter so offline edits preserve every other payload.
 */
final class PackedVariables {
    private PackedVariables() {}

    static Map<String, String> read(HuskSync backend, DataSnapshot.Packed snapshot, Identifier key) {
        return readSection(envelope(backend, snapshot), key.toString());
    }

    static boolean sameVersion(HuskSync backend, DataSnapshot.Packed left, DataSnapshot.Packed right) {
        return !left.isInvalid() && !right.isInvalid()
                && left.getId().equals(right.getId()) && left.getTimestamp().isEqual(right.getTimestamp())
                && sections(envelope(backend, left)).equals(sections(envelope(backend, right)));
    }

    static Map<String, String> readSection(JsonObject root, String key) {
        JsonElement value = sections(root).get(key);
        if (value == null) return Map.of();
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Invalid yov:variables section.");
        }
        return YovVariablesSerializer.decode(value.getAsString()).getVariables();
    }

    static DataSnapshot.Packed replace(HuskSync backend, DataSnapshot.Packed snapshot,
                                       Identifier key, Map<String, String> variables) {
        if (snapshot.isInvalid()) throw new IllegalArgumentException("Invalid HuskSync snapshot.");
        DataSnapshot.Packed copy = snapshot.copy();
        copy.setPinned(false);
        copy.setSaveCause(DataSnapshot.SaveCause.API);
        JsonObject root = envelope(backend, copy);
        root.addProperty("server_name", backend.getServerName());
        sections(root).addProperty(key.toString(), backend.serializeData(key, new YovVariablesData(variables)));
        DataSnapshot.Packed result = backend.getDataAdapter().fromJson(root.toString(), DataSnapshot.Packed.class);
        if (!copy.getId().equals(result.getId()) || !root.equals(envelope(backend, result))) {
            throw new IllegalStateException("HuskSync could not preserve the packed snapshot.");
        }
        return result;
    }

    private static JsonObject envelope(HuskSync backend, DataSnapshot.Packed snapshot) {
        if (snapshot.isInvalid()) throw new IllegalArgumentException("Invalid HuskSync snapshot.");
        return JsonParser.parseString(snapshot.asJson(backend)).getAsJsonObject();
    }

    private static JsonObject sections(JsonObject root) {
        if (!root.has("data") || !root.get("data").isJsonObject()) {
            throw new IllegalArgumentException("Missing HuskSync snapshot data.");
        }
        return root.getAsJsonObject("data");
    }
}

package yov.husksync;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import net.william278.husksync.HuskSync;
import net.william278.husksync.data.Serializer;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.Map;

public class YovVariablesSerializer extends Serializer.Json<YovVariablesData> {

    public YovVariablesSerializer(@NotNull HuskSync plugin) {
        super(plugin, YovVariablesData.class);
    }

    @Override
    public @NotNull YovVariablesData deserialize(@NotNull String serialized) {
        try {
            return decode(serialized);
        } catch (IllegalArgumentException error) {
            // HuskSync skips sections whose serializer throws. Keep an unreadable marker
            // so PreSync can cancel the login instead of filling the section with defaults.
            return YovVariablesData.invalid();
        }
    }

    @Override
    public @NotNull String serialize(@NotNull YovVariablesData data) {
        data.getVariables();
        return super.serialize(data);
    }

    static YovVariablesData decode(String serialized) {
        if (serialized == null) throw new IllegalArgumentException("Missing yov:variables payload.");
        try (JsonReader reader = new JsonReader(new StringReader(serialized))) {
            reader.setStrictness(Strictness.STRICT);
            reader.beginObject();
            if (!reader.hasNext() || !"variables".equals(reader.nextName())) {
                throw new IllegalArgumentException("Missing YOV variables map.");
            }
            reader.beginObject();
            Map<String, String> entries = new LinkedHashMap<>();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (reader.peek() != JsonToken.STRING || entries.putIfAbsent(key, reader.nextString()) != null) {
                    throw new IllegalArgumentException("Non-string or duplicate YOV variable.");
                }
            }
            reader.endObject();
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Unexpected trailing YOV data.");
            }
            return new YovVariablesData(entries);
        } catch (IOException | IllegalStateException error) {
            throw new IllegalArgumentException("Malformed yov:variables JSON.", error);
        }
    }
}

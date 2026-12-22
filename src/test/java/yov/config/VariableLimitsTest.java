package yov.config;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class VariableLimitsTest {
    private final VariableLimits limits = new VariableLimits(256, 128, 16384, 262144, 256, 64, 2048, 8192);

    @Test
    void reserveSpaceForDefaultsWithoutReinsertingClearedKeys() {
        Map<String, String> defaults = new LinkedHashMap<>();
        Map<String, String> current = new LinkedHashMap<>();
        IntStream.range(0, 8).forEach(i -> defaults.put("d" + i, "0"));
        IntStream.range(0, 248).forEach(i -> current.put("k" + i, "10"));
        assertTrue(limits.validateMutation(current, defaults).isEmpty());
        assertFalse(current.containsKey("d0"));
        current.put("k248", "10");
        assertTrue(limits.validateMutation(current, defaults).isPresent());
        current.remove("k248");
        current.put("d0", "100");
        assertTrue(limits.validateMutation(current, defaults).isEmpty());
        assertEquals("100", current.get("d0"));
    }

    @Test
    void reserveSerializedBytesToo() {
        VariableLimits small = new VariableLimits(5, 6, 32, 35, 1, 1, 1, 1);
        var defaults = Map.of("d", "1234567890");
        assertTrue(small.validateSnapshot(defaults).isEmpty());
        assertTrue(small.validateMutation(Map.of("k", "0"), defaults).isPresent());
        assertTrue(small.validateMutation(Map.of("k", "0", "d", "1"), defaults).isEmpty());
    }

    @Test
    void matchesHuskSyncJsonEscapesAndRejectsBrokenSurrogates() {
        var data = Map.of("name", "<link a='5'>&\n\t\"☺\u2028\u2029🚀", "число", "5");
        String encoded = new Gson().toJson(Map.of("variables", data));
        assertEquals(encoded.getBytes(StandardCharsets.UTF_8).length, limits.estimatedSerializedBytes(data));
        assertTrue(limits.validateEntry("rocket", "🚀".repeat(4096)).isEmpty());
        assertTrue(limits.validateEntry("rocket", "🚀".repeat(4097)).isPresent());
        assertTrue(limits.validateEntry("bad", "\ud800").isPresent());
        assertTrue(limits.validateName("\udfff").isPresent());
    }

    @Test
    void enforceUtf8AndJsonEscaping() {
        assertTrue(limits.validateName("я".repeat(64)).isEmpty());
        assertTrue(limits.validateName("я".repeat(65)).isPresent());
        assertTrue(limits.validateEntry("test", "ю".repeat(8192)).isEmpty());
        assertTrue(limits.validateEntry("test", "ю".repeat(8193)).isPresent());
        assertEquals(2, limits.estimatedSerializedBytes(Map.of("k", "\n")) -
                limits.estimatedSerializedBytes(Map.of("k", "")));
    }
}

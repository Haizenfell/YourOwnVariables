package yov.config;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

public record VariableLimits(int maxVariablesPerPlayer,
                             int maxVariableNameBytes,
                             int maxValueBytes,
                             int maxDataBytesPerPlayer,
                             int maxPendingOnlinePerPlayer,
                             int maxPendingOfflinePerPlayer,
                             int maxPendingOfflineGlobal,
                             int maxPendingApiCallsGlobal) {

    public static final int DEFAULT_MAX_VARIABLES = 256;
    public static final int DEFAULT_MAX_NAME_BYTES = 128;
    public static final int DEFAULT_MAX_VALUE_BYTES = 16 * 1024;
    public static final int DEFAULT_MAX_DATA_BYTES = 256 * 1024;
    public static final int DEFAULT_MAX_PENDING_ONLINE = 256;
    public static final int DEFAULT_MAX_PENDING_OFFLINE_PER_PLAYER = 64;
    public static final int DEFAULT_MAX_PENDING_OFFLINE_GLOBAL = 2048;
    public static final int DEFAULT_MAX_PENDING_API_CALLS_GLOBAL = 8192;

    public static VariableLimits from(FileConfiguration config) {
        return new VariableLimits(
                positive(config.getInt("limits.max-variables-per-player", DEFAULT_MAX_VARIABLES),
                        DEFAULT_MAX_VARIABLES),
                positive(config.getInt("limits.max-variable-name-bytes", DEFAULT_MAX_NAME_BYTES),
                        DEFAULT_MAX_NAME_BYTES),
                positive(config.getInt("limits.max-value-bytes", DEFAULT_MAX_VALUE_BYTES),
                        DEFAULT_MAX_VALUE_BYTES),
                positive(config.getInt("limits.max-data-bytes-per-player", DEFAULT_MAX_DATA_BYTES),
                        DEFAULT_MAX_DATA_BYTES),
                positive(config.getInt("limits.max-pending-online-mutations-per-player",
                                DEFAULT_MAX_PENDING_ONLINE),
                        DEFAULT_MAX_PENDING_ONLINE),
                positive(config.getInt("limits.max-pending-offline-mutations-per-player",
                                DEFAULT_MAX_PENDING_OFFLINE_PER_PLAYER),
                        DEFAULT_MAX_PENDING_OFFLINE_PER_PLAYER),
                positive(config.getInt("limits.max-pending-offline-mutations-global",
                                DEFAULT_MAX_PENDING_OFFLINE_GLOBAL),
                        DEFAULT_MAX_PENDING_OFFLINE_GLOBAL),
                positive(config.getInt("limits.max-pending-api-calls-global",
                                DEFAULT_MAX_PENDING_API_CALLS_GLOBAL),
                        DEFAULT_MAX_PENDING_API_CALLS_GLOBAL));
    }

    public Optional<String> validateName(String variable) {
        if (variable == null || variable.isBlank()) {
            return Optional.of("Variable name cannot be empty.");
        }
        int nameBytes = utf8Bytes(variable);
        if (nameBytes < 0) return Optional.of("Invalid Unicode in the variable name.");
        if (nameBytes > maxVariableNameBytes) {
            return Optional.of("Variable name is too large (" + nameBytes + "/"
                    + maxVariableNameBytes + " UTF-8 bytes).");
        }
        return Optional.empty();
    }

    public Optional<String> validateEntry(String variable, String value) {
        Optional<String> invalid = validateName(variable);
        if (invalid.isPresent()) return invalid;
        if (value == null) return Optional.of("Variable value cannot be null.");
        int valueBytes = utf8Bytes(value);
        if (valueBytes < 0) return Optional.of("Invalid Unicode in the variable value.");
        if (valueBytes > maxValueBytes) {
            return Optional.of("Variable value is too large (" + valueBytes + "/"
                    + maxValueBytes + " UTF-8 bytes).");
        }
        return Optional.empty();
    }

    // Deleting a default is allowed. Leave room for HuskSync to restore it on the next load.
    public Optional<String> validateMutation(Map<String, String> variables, Map<String, String> defaults) {
        if (variables.keySet().containsAll(defaults.keySet())) return validateSnapshot(variables);
        Map<String, String> nextLoad = new LinkedHashMap<>(defaults);
        nextLoad.putAll(variables);
        return validateSnapshot(nextLoad).map(error -> "Including missing defaults: " + error);
    }

    public Optional<String> validateSnapshot(Map<String, String> variables) {
        if (variables == null || variables.isEmpty()) return Optional.empty();
        if (variables.size() > maxVariablesPerPlayer) {
            return Optional.of("Player has too many variables (" + variables.size() + "/"
                    + maxVariablesPerPlayer + ").");
        }

        long serializedBytes = 16L;
        boolean first = true;
        for (Map.Entry<String, String> entry : variables.entrySet()) {
            Optional<String> invalid = validateEntry(entry.getKey(), entry.getValue());
            if (invalid.isPresent()) return invalid;
            if (!first) serializedBytes++;
            first = false;
            serializedBytes += jsonStringBytes(entry.getKey()) + 1L
                    + jsonStringBytes(entry.getValue());
            if (serializedBytes > maxDataBytesPerPlayer) {
                return Optional.of("Player variable data is too large (more than "
                        + maxDataBytesPerPlayer + " serialized bytes).");
            }
        }
        return Optional.empty();
    }

    public int estimatedSerializedBytes(Map<String, String> variables) {
        long bytes = 16L;
        if (variables != null) {
            boolean first = true;
            for (Map.Entry<String, String> entry : variables.entrySet()) {
                if (!first) bytes++;
                first = false;
                bytes += jsonStringBytes(entry.getKey()) + 1L + jsonStringBytes(entry.getValue());
                if (bytes >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
            }
        }
        return (int) bytes;
    }

    private static int positive(int configured, int fallback) {
        return configured > 0 ? configured : fallback;
    }

    private static int utf8Bytes(String value) {
        long bytes = 0;
        for (int offset = 0; offset < value.length(); ) {
            int cp = value.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) return -1;
            bytes += cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (bytes >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        }
        return (int) bytes;
    }

    private static long jsonStringBytes(String value) {
        if (value == null) return 4L;
        long bytes = 2L;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (codePoint == '"' || codePoint == '\\' || codePoint == '\b'
                    || codePoint == '\f' || codePoint == '\n' || codePoint == '\r'
                    || codePoint == '\t') {
                bytes += 2L;
            } else if (codePoint <= 0x1f || codePoint == 0x2028 || codePoint == 0x2029
                    || codePoint == '<' || codePoint == '>' || codePoint == '&'
                    || codePoint == '=' || codePoint == 0x27) {
                // HuskSync's Gson uses HTML-safe escaping.
                bytes += 6L;
            } else if (codePoint <= 0x7f) {
                bytes++;
            } else if (codePoint <= 0x7ff) {
                bytes += 2L;
            } else if (codePoint <= 0xffff) {
                bytes += 3L;
            } else {
                bytes += 4L;
            }
        }
        return bytes;
    }
}

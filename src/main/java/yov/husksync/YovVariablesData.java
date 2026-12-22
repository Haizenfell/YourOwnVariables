package yov.husksync;

import net.william278.husksync.BukkitHuskSync;
import net.william278.husksync.adapter.Adaptable;
import net.william278.husksync.data.BukkitData;
import net.william278.husksync.user.BukkitUser;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class YovVariablesData extends BukkitData implements Adaptable {

    private Map<String, String> variables;
    private transient String decodingError;

    public YovVariablesData() {
        variables = new LinkedHashMap<>();
    }

    public YovVariablesData(@NotNull Map<String, String> variables) {
        setVariables(variables);
    }

    public @NotNull Map<String, String> getVariables() {
        if (decodingError != null) throw new IllegalStateException(decodingError);
        if (variables == null) throw new IllegalStateException("Missing YOV variables.");
        return variables;
    }

    static YovVariablesData invalid() {
        YovVariablesData data = new YovVariablesData();
        data.decodingError = "Invalid yov:variables section. Check the original HuskSync snapshot.";
        return data;
    }

    public void setVariables(Map<String, String> variables) {
        if (variables == null) throw new IllegalArgumentException("Missing YOV variables.");
        Map<String, String> checked = new LinkedHashMap<>();

        for (Map.Entry<String, String> entry : variables.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) throw new IllegalArgumentException("Null YOV entry.");

            String normalized = key.trim().toLowerCase(Locale.ROOT);
            if (normalized.isEmpty() || checked.putIfAbsent(normalized, value) != null) {
                throw new IllegalArgumentException("Empty or duplicate YOV key.");
            }
        }
        this.variables = checked;
    }

    @Override
    public void apply(@NotNull BukkitUser user, @NotNull BukkitHuskSync plugin) {
        getVariables();
    }
}

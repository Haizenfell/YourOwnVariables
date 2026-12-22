package yov.defaults;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import yov.YOVPlugin;
import yov.service.VariableService;

import java.io.File;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

public class DefaultVariables {

    private final YOVPlugin plugin;
    private final VariableService service;
    private FileConfiguration defaults;
    private Map<String, String> cachedDefaults = Map.of();

    public DefaultVariables(YOVPlugin plugin, VariableService service) {
        this.plugin = plugin;
        this.service = service;
        loadDefaults();
        service.setDefaultVariablesSupplier(this::getDefaults);
    }

    private Map<String, String> getDefaults() {
        return cachedDefaults;
    }

    private void rebuildCache() {
        Map<String, String> values = new LinkedHashMap<>();
        if (!defaults.isConfigurationSection("player_variables")) {
            if (defaults.contains("player_variables")) {
                throw new IllegalStateException(
                        "default_variables.yml: player_variables must be a mapping of names to values.");
            }
            cachedDefaults = Map.of();
            return;
        }

        var section = defaults.getConfigurationSection("player_variables");
        if (section == null) {
            cachedDefaults = Map.of();
            return;
        }

        for (String key : section.getKeys(false)) {
            Object configuredValue = section.get(key);
            if (!(configuredValue instanceof String || configuredValue instanceof Number
                    || configuredValue instanceof Boolean)) {
                throw new IllegalStateException(
                        "default_variables.yml: variable '" + key + "' must have a scalar value.");
            }
            String value = String.valueOf(configuredValue);
            String normalized = service.normalizeVariable(key);
            if (normalized == null) {
                throw new IllegalStateException(
                        "default_variables.yml contains an invalid player variable: " + key);
            }
            if (values.putIfAbsent(normalized, value) != null) {
                throw new IllegalStateException(
                        "default_variables.yml: duplicate variable after normalization: " + normalized);
            }
        }
        service.limits().validateSnapshot(values).ifPresent(violation -> {
            throw new IllegalStateException(
                    "Configured default variables exceed YOV safety limits: " + violation);
        });
        cachedDefaults = values.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(values);
    }

    private void loadDefaults() {
        File file = new File(plugin.getDataFolder(), "default_variables.yml");

        if (!file.exists()) {
            plugin.getDataFolder().mkdirs();
            try (InputStream in = plugin.getResource("default_variables.yml")) {
                if (in != null) {
                    Files.copy(in, file.toPath());
                } else if (!file.createNewFile()) {
                    Bukkit.getLogger().warning("[YOV] Could not create default_variables.yml");
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to create default_variables.yml: " + e.getMessage());
            }
        }

        YamlConfiguration loaded = new YamlConfiguration();
        try {
            String text = Files.readString(file.toPath());
            validateMapping(text);
            loaded.loadFromString(text);
        } catch (Exception error) {
            throw new IllegalStateException(
                    "Could not parse default_variables.yml; defaults are mandatory.", error);
        }
        defaults = loaded;
        rebuildCache();
    }

    // Bukkit removes YAML nulls and collapses duplicate keys before exposing the section.
    static void validateMapping(String text) {
        var root = new Yaml().compose(new StringReader(text));
        if (root == null) return;
        if (!(root instanceof MappingNode mapping)) {
            throw new IllegalArgumentException("Expected a mapping in default_variables.yml.");
        }
        boolean found = false;
        for (var entry : mapping.getValue()) {
            if (!(entry.getKeyNode() instanceof ScalarNode key) || !"player_variables".equals(key.getValue())) {
                continue;
            }
            if (found || !(entry.getValueNode() instanceof MappingNode variables)) {
                throw new IllegalArgumentException("Expected one player_variables mapping.");
            }
            found = true;
            var keys = new HashSet<String>();
            for (var variable : variables.getValue()) {
                if (!(variable.getKeyNode() instanceof ScalarNode name) || Tag.NULL.equals(name.getTag())
                        || !keys.add(name.getValue()) || Tag.NULL.equals(variable.getValueNode().getTag())) {
                    throw new IllegalArgumentException("Null or duplicate entry in player_variables.");
                }
            }
        }
    }
}

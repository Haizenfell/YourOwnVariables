package yov.listener;

import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.events.ExpansionsLoadedEvent;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import yov.YOVPlugin;
import yov.placeholder.RoundedPlaceholder;
import yov.placeholder.VarPlayerKeyPlaceholder;
import yov.service.VariableService;

import java.util.logging.Level;

/** Optional integration. Never replace or unregister an expansion owned by another plugin. */
public final class PapiExpansionListener implements Listener {
    private final YOVPlugin plugin;
    private final VarPlayerKeyPlaceholder variables;
    private final RoundedPlaceholder rounded;

    public PapiExpansionListener(YOVPlugin plugin, VariableService service) {
        this.plugin = plugin;
        this.rounded = new RoundedPlaceholder(plugin, service);
        this.variables = new VarPlayerKeyPlaceholder(plugin, service, rounded);
    }

    public void registerAll() {
        register(variables);
        register(rounded);
    }

    public void unregisterAll() {
        unregister(variables);
        unregister(rounded);
    }

    private PlaceholderExpansion current(PlaceholderExpansion expansion) {
        return PlaceholderAPIPlugin.getInstance().getLocalExpansionManager()
                .findExpansionByIdentifier(expansion.getIdentifier()).orElse(null);
    }

    private void register(PlaceholderExpansion expansion) {
        String id = expansion.getIdentifier();
        try {
            var owner = current(expansion);
            if (owner == expansion) return;
            if (owner != null) {
                plugin.getLogger().warning("PlaceholderAPI identifier '" + id
                        + "' is in use. Keeping the existing expansion.");
                return;
            }
            if (!expansion.register() || current(expansion) != expansion) {
                plugin.getLogger().warning("PlaceholderAPI rejected expansion '" + id + "'.");
            }
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "Could not register expansion '" + id + "'.", error);
        }
    }

    private void unregister(PlaceholderExpansion expansion) {
        try {
            if (current(expansion) == expansion) expansion.unregister();
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING,
                    "Could not unregister expansion '" + expansion.getIdentifier() + "'.", error);
        }
    }

    @EventHandler
    public void onPapiReload(ExpansionsLoadedEvent event) {
        registerAll();
    }
}

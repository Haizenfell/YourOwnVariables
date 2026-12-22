package yov.husksync;

import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.event.BukkitDataSaveEvent;
import net.william278.husksync.event.BukkitPreSyncEvent;
import net.william278.husksync.event.BukkitSyncCompleteEvent;
import net.william278.husksync.user.BukkitUser;
import net.william278.husksync.user.User;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import yov.YOVPlugin;
import yov.service.VariableService;

import java.util.Map;
import java.util.UUID;

public class HuskSyncYovListener implements Listener {

    private final YOVPlugin plugin;
    private volatile Binding binding;

    private record Binding(VariableService service, HuskSyncVariableStore store, long unloadDelayTicks) {}

    public HuskSyncYovListener(YOVPlugin plugin,
                               VariableService service,
                               HuskSyncVariableStore store) {
        this.plugin = plugin;
        bind(service, store);
    }

    /** Preserve Bukkit event order across reloads. Deferred tasks keep the binding that scheduled them. */
    public final void bind(VariableService service, HuskSyncVariableStore store) {
        binding = new Binding(service, store, Math.max(1L, plugin.getConfig()
                .getLong("husksync.unload-delay-ticks", 40L)));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        binding.service().startPlayerSession(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPreSync(BukkitPreSyncEvent event) {
        Player player = sessionPlayer(event.getUser());
        if (!isCurrentSession(player)) return;
        Binding current = binding;
        VariableService service = current.service();
        HuskSyncVariableStore store = current.store();
        try {
            event.editData(unpacked -> {
                Map<String, String> incoming = store.readVariables(unpacked);
                Map<String, String> prepared = service.prepareIncomingSnapshot(
                        player, event.getData().getId(), incoming);
                store.writeVariables(unpacked, prepared);
            });
        } catch (Exception e) {
            event.setCancelled(true);
            service.failSynchronization(player, "Failed to prepare YOV variables for synchronization.");
            plugin.getLogger().warning(
                    "Failed to prepare YOV variables in HuskSync pre-sync data: " + e.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreSyncFinished(BukkitPreSyncEvent event) {
        Player player = sessionPlayer(event.getUser());
        if (!isCurrentSession(player)) return;
        VariableService service = binding.service();
        long syncToken = service.synchronizationToken(player);
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (event.isCancelled() && isCurrentSession(player)) {
                try {
                    service.cancelSynchronization(
                            player,
                            syncToken,
                            "HuskSync player synchronization was cancelled.");
                } catch (RuntimeException error) {
                    service.failSynchronization(
                            player, "Failed to restore YOV variables after cancelled synchronization.");
                    plugin.getLogger().log(java.util.logging.Level.WARNING,
                            "Failed to restore YOV variables for " + player.getUniqueId(), error);
                }
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSyncComplete(BukkitSyncCompleteEvent event) {
        if (!(event.getUser() instanceof BukkitUser user)) return;
        Player player = user.getPlayer();
        if (!isCurrentSession(player)) return;
        Binding current = binding;
        try {
            long syncToken = current.service().acknowledgeSynchronizationComplete(player);
            if (syncToken < 0L) return;
            Bukkit.getScheduler().runTask(
                    plugin,
                    () -> publishWhenUnlocked(current, user, player, syncToken));
        } catch (Exception e) {
            current.service().failSynchronization(player, "Failed to publish synchronized YOV variables.");
            plugin.getLogger().warning(
                    "Failed to publish synchronized YOV variables: " + e.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSave(BukkitDataSaveEvent event) {
        // The DISCONNECT snapshot is already packed when this event starts.
        if (DataSnapshot.SaveCause.DISCONNECT.name().equals(event.getData().getSaveCause().name())) {
            binding.service().disconnectPlayer(sessionPlayer(event.getUser()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        Binding current = binding;
        VariableService service = current.service();
        service.disconnectPlayer(player);
        Bukkit.getScheduler().runTask(plugin, () -> service.unloadPlayer(player));
        current.store().scheduleCleanup(playerId, current.unloadDelayTicks());
    }

    private void publishWhenUnlocked(Binding current, BukkitUser user, Player player, long syncToken) {
        VariableService service = current.service();
        if (binding != current || !isCurrentSession(player) || service.synchronizationToken(player) != syncToken) return;
        if (user.isLocked()) {
            Bukkit.getScheduler().runTaskLater(
                    plugin,
                    () -> publishWhenUnlocked(current, user, player, syncToken),
                    1L);
            return;
        }
        try {
            service.completeSynchronization(player, current.store().readVariables(user));
        } catch (Exception e) {
            service.failSynchronization(player, "Failed to publish synchronized YOV variables.");
            plugin.getLogger().warning(
                    "Failed to publish synchronized YOV variables: " + e.getMessage());
        }
    }

    private Player sessionPlayer(User user) {
        return user instanceof BukkitUser bukkitUser ? bukkitUser.getPlayer() : null;
    }

    private boolean isCurrentSession(Player player) {
        return player != null && Bukkit.getPlayer(player.getUniqueId()) == player;
    }
}

package yov;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import yov.api.YOVApi;
import yov.api.YOVApiImpl;
import yov.command.YOVCommand;
import yov.config.VariableLimits;
import yov.defaults.DefaultVariables;
import yov.husksync.HuskSyncVariableStore;
import yov.husksync.HuskSyncYovListener;
import yov.listener.PapiExpansionListener;
import yov.listener.PlayerPreloadListener;
import yov.metrics.YOVMetrics;
import yov.service.VariableService;

import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

public class YOVPlugin extends JavaPlugin {

    public static final String PREFIX = "§7[§x§9§8§2§D§4§FYOV§7] §r";

    private static YOVPlugin instance;

    private volatile VariableService variableService;
    private volatile HuskSyncVariableStore variableStore;
    private volatile YOVApi api;
    private volatile VariableLimits variableLimits;
    private volatile YOVMetrics metrics;
    private volatile boolean reloadInProgress;
    private volatile Reload pendingReload;

    private HuskSyncYovListener syncListener;
    private PlayerPreloadListener preloadListener;
    private PapiExpansionListener placeholders;

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        if (!loadConfigStrictly()) {
            getLogger().severe("Invalid config.yml. Disabling YOV instead of starting with fallback values.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        RuntimeServices runtime = createServices(false);
        if (runtime == null) {
            getLogger().severe("Failed to initialize YOV. Disabling plugin.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        try {
            primeOnlinePlayers(runtime);
        } catch (RuntimeException error) {
            getLogger().log(Level.SEVERE,
                    "Could not prepare online YOV player snapshots. Disabling YOV.", error);
            runtime.service().shutdown();
            runtime.store().close();
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        if (!installServices(runtime)) {
            getLogger().severe("Failed to activate YOV cross-server editing. Disabling plugin.");
            runtime.service().shutdown();
            runtime.store().close();
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        runtime.service().flushDefaultBackfills();
        registerCommand();
        registerRuntimeListeners();
        continueOnlinePlayerLoading(runtime);
        registerPlaceholders();
    }

    @Override
    public void onDisable() {
        reloadInProgress = false;
        Reload pending = pendingReload;
        pendingReload = null;
        if (pending != null) pending.replacement().discard();
        HandlerList.unregisterAll(this);
        syncListener = null;
        preloadListener = null;
        if (api instanceof YOVApiImpl implementation) implementation.shutdown();
        if (variableService != null) variableService.shutdown();
        Bukkit.getScheduler().cancelTasks(this);
        unregisterApi();
        unregisterPlaceholders();
        if (variableStore != null) variableStore.close();
        variableService = null;
        variableStore = null;
        variableLimits = null;
        metrics = null;
        instance = null;
    }

    public static YOVPlugin getInstance() {
        return instance;
    }

    public YOVApi getApi() {
        return api;
    }

    public String getPluginVersion() {
        return getPluginMeta().getVersion();
    }

    public String getPluginAuthors() {
        return String.join(", ", getPluginMeta().getAuthors());
    }

    public VariableLimits getVariableLimits() {
        return variableLimits;
    }

    public YOVMetrics getMetrics() {
        return metrics;
    }

    public void reloadYOV(CommandSender sender) {
        if (reloadInProgress) {
            sender.sendMessage(PREFIX + "§eA reload is already waiting for HuskSync writes.");
            return;
        }
        reloadInProgress = true;
        sender.sendMessage(PREFIX + "§eReloading...");

        String previousConfig = getConfig().saveToString();
        if (!loadConfigStrictly()) {
            reloadInProgress = false;
            sender.sendMessage(PREFIX + "§cReload aborted: config.yml is invalid or unreadable.");
            return;
        }

        RuntimeServices replacement = createServices(true);
        String requestedConfig = getConfig().saveToString();
        long waitMillis = Math.max(0L, getConfig().getLong("husksync.shutdown-wait-millis", 5000L));
        applyConfigSnapshot(previousConfig);
        if (replacement == null || !isEnabled()) {
            if (replacement != null) replacement.discard();
            reloadInProgress = false;
            sender.sendMessage(PREFIX + "§cReload failed. See console.");
            return;
        }

        Reload reload = new Reload(sender, variableService, variableStore, replacement, requestedConfig, waitMillis);
        pendingReload = reload;
        CompletableFuture.runAsync(replacement.store()::connectRedis).whenComplete((unused, error) ->
                scheduleReloadStep(reload, () -> {
                    if (error != null) {
                        abortReload(reload, "could not connect to Redis.", error);
                    } else {
                        drainPreviousRuntime(reload);
                    }
                }));
    }

    private void scheduleReloadStep(Reload reload, Runnable step) {
        if (pendingReload != reload || !isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(this, () -> {
                if (pendingReload != reload || !isEnabled()) return;
                try {
                    step.run();
                } catch (RuntimeException | LinkageError error) {
                    if (pendingReload == reload) abortReload(reload, "could not prepare the new runtime.", error);
                    else getLogger().log(Level.SEVERE, "Error after installing the new YOV runtime.", error);
                }
            });
        } catch (RuntimeException error) {
            if (pendingReload != reload) return;
            reload.previousService().abortCloseForReload();
            reload.previousStore().abortCloseForReload();
            reload.replacement().discard();
            pendingReload = null;
            reloadInProgress = false;
            getLogger().log(Level.WARNING, "Could not schedule YOV reload.", error);
        }
    }

    private void drainPreviousRuntime(Reload reload) {
        CompletableFuture<Boolean> serviceDrain = reload.previousService().prepareCloseForReload(reload.waitMillis());
        CompletableFuture<Boolean> storeDrain = reload.previousStore().prepareCloseForReload();
        if (serviceDrain.isDone() && storeDrain.isDone()) {
            finishReload(reload, serviceDrain.join() && storeDrain.join(), null);
            return;
        }
        serviceDrain.thenCombine(storeDrain, (serviceReady, storeReady) -> serviceReady && storeReady)
                .whenComplete((drained, error) -> scheduleReloadStep(reload,
                        () -> finishReload(reload, Boolean.TRUE.equals(drained), error)));
    }

    private void abortReload(Reload reload, String reason, Throwable error) {
        reload.previousService().abortCloseForReload();
        reload.previousStore().abortCloseForReload();
        pendingReload = null;
        reload.replacement().discard();
        reloadInProgress = false;
        if (error != null) getLogger().log(Level.WARNING, "YOV reload aborted. " + reason, error);
        reload.sender().sendMessage(PREFIX + "§cReload aborted: " + reason);
    }

    private void finishReload(Reload reload, boolean drained, Throwable error) {
        VariableService previousService = reload.previousService();
        HuskSyncVariableStore previousStore = reload.previousStore();
        RuntimeServices replacement = reload.replacement();
        if (error != null || !drained || variableService != previousService || variableStore != previousStore
                || !previousService.finishCloseForReload()) {
            abortReload(reload, "pending synchronizations or writes did not finish in time.", error);
            return;
        }

        primeOnlinePlayers(replacement);
        if (!previousStore.transferReloadStateTo(replacement.store()) || !previousStore.finishCloseForReload()) {
            abortReload(reload, "the cross-server request ledger changed during reload.", null);
            return;
        }

        pendingReload = null;
        try {
            unregisterPlaceholders();
            applyConfigSnapshot(reload.requestedConfig());
            if (!isEnabled() || !installServices(replacement)) {
                replacement.discard();
                Bukkit.getPluginManager().disablePlugin(this);
                return;
            }
            registerRuntimeListeners();
            previousService.shutdownForReload();
            replacement.service().flushDefaultBackfills();
            registerCommand();
            continueOnlinePlayerLoading(replacement);
            registerPlaceholders();
            reload.sender().sendMessage(PREFIX + "§aReload complete.");
        } finally {
            reloadInProgress = false;
        }
    }

    private void applyConfigSnapshot(String snapshot) {
        try {
            getConfig().loadFromString(snapshot);
        } catch (InvalidConfigurationException error) {
            getLogger().log(Level.SEVERE,
                    "Could not apply the YOV configuration snapshot. "
                            + "Disabling YOV to avoid a mixed runtime.", error);
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    private boolean loadConfigStrictly() {
        File configFile = new File(getDataFolder(), "config.yml");
        YamlConfiguration parsed = new YamlConfiguration();
        try {
            parsed.load(configFile);
            getConfig().loadFromString(parsed.saveToString());
            return true;
        } catch (Exception error) {
            getLogger().log(Level.SEVERE,
                    "Could not parse config.yml; the current runtime was left unchanged.", error);
            return false;
        }
    }

    public void registerPlaceholders() {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return;
        try {
            if (placeholders == null) {
                placeholders = new PapiExpansionListener(this, variableService);
                Bukkit.getPluginManager().registerEvents(placeholders, this);
            }
            placeholders.registerAll();
        } catch (RuntimeException | LinkageError error) {
            getLogger().log(Level.WARNING,
                    "PlaceholderAPI integration is unavailable. YOV storage is still active.", error);
        }
    }

    private RuntimeServices createServices(boolean deferConnection) {
        if (Bukkit.getPluginManager().getPlugin("HuskSync") == null) {
            getLogger().severe("HuskSync is required but not installed.");
            return null;
        }

        VariableLimits newLimits = VariableLimits.from(getConfig());
        YOVMetrics newMetrics = new YOVMetrics();
        HuskSyncVariableStore newStore = null;
        VariableService newService = null;
        try {
            newStore = new HuskSyncVariableStore(this, newLimits, newMetrics);
            if (!(deferConnection ? newStore.prepare() : newStore.connect())) {
                getLogger().severe("Could not connect to HuskSync API.");
                newStore.close();
                return null;
            }

            newService = new VariableService(
                    this, newStore, getLogger(), PREFIX, newLimits, newMetrics);
            new DefaultVariables(this, newService);
            return new RuntimeServices(newStore, newService, newLimits, newMetrics);
        } catch (RuntimeException | LinkageError error) {
            getLogger().log(Level.SEVERE,
                    "Could not construct the YOV runtime.", error);
            if (newService != null) newService.shutdown();
            if (newStore != null) newStore.close();
            return null;
        }
    }

    private boolean installServices(RuntimeServices runtime) {
        try {
            runtime.store().activateOnlineEdits(runtime.service()::applyNetworkEdit);
        } catch (RuntimeException error) {
            getLogger().log(Level.SEVERE,
                    "Could not activate the YOV Redis delta channel.", error);
            return false;
        }
        variableStore = runtime.store();
        variableService = runtime.service();
        variableLimits = runtime.limits();
        metrics = runtime.metrics();
        if (api == null) registerApi();
        return true;
    }

    private void primeOnlinePlayers(RuntimeServices runtime) {
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            var onlineUser = runtime.store().api().getOnlineUser(player.getUniqueId());
            if (onlineUser.isEmpty() || onlineUser.get().isLocked()) {
                runtime.service().waitForSynchronization(player);
            } else {
                runtime.service().bootstrapReadyPlayer(
                        player, runtime.store().readOnline(player), false);
            }
        }
    }

    private void continueOnlinePlayerLoading(RuntimeServices runtime) {
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            if (!runtime.service().isPlayerReady(player.getUniqueId())) {
                publishOnlinePlayerWhenUnlocked(runtime, player);
            }
        }
    }

    private void publishOnlinePlayerWhenUnlocked(RuntimeServices runtime,
                                                  org.bukkit.entity.Player player) {
        if (!isEnabled() || variableService != runtime.service()
                || variableStore != runtime.store()
                || Bukkit.getPlayer(player.getUniqueId()) != player
                || !runtime.service().isSynchronizing(player)) {
            return;
        }

        var onlineUser = runtime.store().api().getOnlineUser(player.getUniqueId());
        if (onlineUser.isPresent() && !onlineUser.get().isLocked()) {
            try {
                runtime.service().bootstrapReadyPlayer(player, runtime.store().readOnline(player));
            } catch (RuntimeException error) {
                runtime.service().failSynchronization(
                        player, "Failed to publish synchronized YOV variables.");
                getLogger().log(Level.WARNING,
                        "Could not publish online YOV variables for " + player.getUniqueId(), error);
            }
            return;
        }
        Bukkit.getScheduler().runTaskLater(
                this, () -> publishOnlinePlayerWhenUnlocked(runtime, player), 1L);
    }

    private void registerCommand() {
        PluginCommand cmd = getCommand("yov");
        if (cmd == null) return;

        YOVCommand executor = new YOVCommand(this, variableService);
        cmd.setExecutor(executor);
        cmd.setTabCompleter(executor);
    }

    private void registerRuntimeListeners() {
        // Re-registering would move MONITOR quit behind HuskSync's late snapshot
        // listener and LOWEST save behind integrations that depend on YOV.
        if (syncListener == null) {
            syncListener = new HuskSyncYovListener(this, variableService, variableStore);
            Bukkit.getPluginManager().registerEvents(syncListener, this);
        } else {
            syncListener.bind(variableService, variableStore);
        }
        if (preloadListener != null) {
            HandlerList.unregisterAll(preloadListener);
            preloadListener = null;
        }
        if (getConfig().getBoolean("husksync.login-preload.enabled", false)) {
            preloadListener = new PlayerPreloadListener(this, variableService);
            Bukkit.getPluginManager().registerEvents(preloadListener, this);
        }
    }

    private void registerApi() {
        unregisterApi();
        api = new YOVApiImpl(this, () -> variableService);
        Bukkit.getServicesManager().register(YOVApi.class, api, this, ServicePriority.Normal);
    }

    private void unregisterApi() {
        if (api == null) {
            return;
        }
        Bukkit.getServicesManager().unregister(YOVApi.class, api);
        api = null;
    }

    private void unregisterPlaceholders() {
        if (placeholders != null) {
            HandlerList.unregisterAll(placeholders);
            placeholders.unregisterAll();
        }
        placeholders = null;
    }

    private record Reload(CommandSender sender, VariableService previousService, HuskSyncVariableStore previousStore,
                          RuntimeServices replacement, String requestedConfig, long waitMillis) {
    }

    private record RuntimeServices(HuskSyncVariableStore store,
                                   VariableService service,
                                   VariableLimits limits,
                                   YOVMetrics metrics) {
        private void discard() {
            service.shutdown();
            store.close();
        }
    }
}

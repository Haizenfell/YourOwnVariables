package yov.service;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import yov.api.ProfileDirectory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** A UUID is always explicit. Malformed UUID syntax never falls through to a name lookup. */
public record PlayerTarget(UUID id, String name) {
    public PlayerTarget {
        if ((id==null)==(name==null)) throw new IllegalArgumentException("Expected a single target");
        if (name!=null && (name.isBlank() || name.length()>64 || name.startsWith("-") || name.contains(":")
                || name.codePoints().anyMatch(c->Character.isWhitespace(c) || Character.isISOControl(c))))
            throw new IllegalArgumentException("Invalid name");
    }

    public static PlayerTarget parse(String value) {
        if (value==null) return null;
        try {
            if (value.regionMatches(true,0,"uuid:",0,5)) {
                String raw=value.substring(5);
                UUID id=UUID.fromString(raw);
                return id.toString().equalsIgnoreCase(raw) ? new PlayerTarget(id,null) : null;
            }
            return new PlayerTarget(null,value);
        } catch (IllegalArgumentException ex) { return null; }
    }

    public String argument() { return id==null ? name : "uuid:"+id; }

    public static CompletableFuture<UUID> resolve(String raw) {
        var target=parse(raw);
        if (target==null) return CompletableFuture.completedFuture(null);
        if (target.id!=null) return CompletableFuture.completedFuture(target.id);
        if (!Bukkit.isPrimaryThread()) return CompletableFuture.failedFuture(
                new IllegalStateException("Start name resolution on the server thread."));
        var lookup=Bukkit.getServicesManager().load(ProfileDirectory.class);
        Player local=Bukkit.getPlayerExact(target.name);
        if (local!=null && local.isOnline() && local.getName().equalsIgnoreCase(target.name)
                && Bukkit.getPlayer(local.getUniqueId())==local) {
            return CompletableFuture.completedFuture(mayEdit(local) ? local.getUniqueId() : null);
        }
        if (lookup==null) return CompletableFuture.completedFuture(null);
        return lookup.resolveActive(target.name);
    }

    private static final class Required {
        static final boolean VALUE = Boolean.getBoolean("twilight.identity.required")
                || java.nio.file.Files.exists(Bukkit.getPluginsFolder().toPath()
                .resolve("TwilightIdentity").resolve(".network-required"));
    }

    private static boolean standalone() {
        return Bukkit.getPluginManager().getPlugin("TwilightIdentity")==null && !Required.VALUE;
    }

    /** Called after HuskSync found an offline profile. A missing Redis checkout is not proof of logout. */
    public static CompletableFuture<Boolean> mayEditOffline(org.bukkit.plugin.Plugin owner, UUID id) {
        var result = new CompletableFuture<Boolean>();
        Runnable start = () -> {
            if (result.isDone()) return;
            try {
                if (!owner.isEnabled() || Bukkit.getPlayer(id) != null) {
                    result.complete(false);
                    return;
                }
                var directory = Bukkit.getServicesManager().load(ProfileDirectory.class);
                if (directory == null) result.complete(standalone());
                else directory.mayEditOffline(id).whenComplete((ok,error) ->
                        result.complete(error == null && Boolean.TRUE.equals(ok)));
            } catch (RuntimeException | LinkageError unavailable) {
                result.complete(false);
            }
        };
        try {
            if (Bukkit.isPrimaryThread()) start.run();
            else Bukkit.getScheduler().runTask(owner, start);
        } catch (org.bukkit.plugin.IllegalPluginAccessException stopping) {
            result.complete(false);
        }
        return result.completeOnTimeout(false, 5, java.util.concurrent.TimeUnit.SECONDS);
    }

    static boolean mayEdit(Player player) {
        ProfileDirectory directory=Bukkit.getServicesManager().load(ProfileDirectory.class);
        if (directory!=null) return directory.mayEdit(player);
        return standalone();
    }
}

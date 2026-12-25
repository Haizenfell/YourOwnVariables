package yov.api;

import org.bukkit.entity.Player;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Optional service registered by the Paper identity provider after YOV is enabled.
 * YOV owns this interface so that dependencies never form a Bukkit load cycle.
 */
public interface ProfileDirectory {
    /** Initiated on the Paper thread. Null means that the name is not currently verified. */
    CompletableFuture<UUID> resolveActive(String name);
    /** Local mutations include Redis edits received by the authoritative server. */
    boolean mayEdit(Player player);

    /** Additional veto for direct HuskSync snapshot edits. Never authorizes an edit on its own. */
    default CompletableFuture<Boolean> mayEditOffline(UUID id) {
        return CompletableFuture.completedFuture(false);
    }
}

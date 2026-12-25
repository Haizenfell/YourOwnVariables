package yov.api;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public interface YOVApi {

    /**
     * Replace only when the stored value still equals the raw value the caller read.
     * A null expected value means absent. The owning server performs the comparison.
     */
    default @NotNull CompletableFuture<YOVOperationResult> compareAndSetVariable(
            @NotNull UUID id, @NotNull String variable, @Nullable String expected, @NotNull String replacement) {
        return CompletableFuture.completedFuture(YOVOperationResult.failure("Conditional edits are unavailable."));
    }

    /**
     * Apply a small set of signed numeric deltas to this exact online session in one publication.
     * Main thread only, no queue, no offline write. A debit cannot make its balance negative.
     * Success confirms the current YOV snapshot. HuskSync persists the snapshot on its usual schedule.
     */
    default @NotNull YOVOperationResult adjustReady(@NotNull org.bukkit.entity.Player player,
                                                    @NotNull Map<String, BigDecimal> deltas) {
        return YOVOperationResult.failure("This YOV provider does not support batch changes.");
    }

    /** Maximum UTF-8 bytes for stored values and numeric input strings. */
    default int getMaxValueBytes() {
        return 16_384;
    }

    private CompletableFuture<YOVOperationResult> withAmount(
            String amount, Function<BigDecimal, CompletableFuture<YOVOperationResult>> operation) {
        int max = getMaxValueBytes();
        if (amount == null || amount.length() > max || amount.getBytes(StandardCharsets.UTF_8).length > max) {
            return CompletableFuture.completedFuture(
                    YOVOperationResult.failure("Invalid or oversized numeric input (limit " + max + " bytes)."));
        }
        final BigDecimal parsed;
        try {
            parsed = new BigDecimal(amount.trim());
        } catch (NumberFormatException ex) {
            return CompletableFuture.completedFuture(YOVOperationResult.failure("Invalid number: " + amount));
        }
        return operation.apply(parsed);
    }

    @Nullable
    String getVariable(@NotNull UUID playerId, @NotNull String variable);

    @Nullable
    String getVariable(@NotNull String playerName, @NotNull String variable);

    @NotNull
    Map<String, String> getVariables(@NotNull UUID playerId);

    @NotNull
    default String getVariableOrDefault(@NotNull UUID playerId,
                                        @NotNull String variable,
                                        @NotNull String defaultValue) {
        String value = getVariable(playerId, variable);
        return value != null ? value : defaultValue;
    }

    @NotNull
    default String getVariableOrDefault(@NotNull String playerName,
                                        @NotNull String variable,
                                        @NotNull String defaultValue) {
        String value = getVariable(playerName, variable);
        return value != null ? value : defaultValue;
    }

    @NotNull
    Map<String, String> getVariables(@NotNull String playerName);

    @NotNull
    CompletableFuture<Map<String, String>> whenPlayerReady(@NotNull UUID playerId);

    @NotNull
    CompletableFuture<Optional<String>> getCurrentVariable(@NotNull UUID playerId, @NotNull String variable);

    @NotNull
    CompletableFuture<Optional<String>> getCurrentVariable(@NotNull String playerName, @NotNull String variable);

    @NotNull
    CompletableFuture<Map<String, String>> getCurrentVariables(@NotNull UUID playerId);

    @NotNull
    CompletableFuture<Map<String, String>> getCurrentVariables(@NotNull String playerName);

    @NotNull
    CompletableFuture<YOVOperationResult> setVariable(@NotNull UUID playerId,
                                                      @NotNull String variable,
                                                      @NotNull String value);

    @NotNull
    CompletableFuture<YOVOperationResult> setVariable(@NotNull String playerName,
                                                      @NotNull String variable,
                                                      @NotNull String value);

    @NotNull
    CompletableFuture<YOVOperationResult> addVariable(@NotNull UUID playerId,
                                                      @NotNull String variable,
                                                      @NotNull BigDecimal amount);

    @NotNull
    CompletableFuture<YOVOperationResult> addVariable(@NotNull String playerName,
                                                      @NotNull String variable,
                                                      @NotNull BigDecimal amount);

    @NotNull
    default CompletableFuture<YOVOperationResult> addVariable(@NotNull UUID playerId,
                                                              @NotNull String variable,
                                                              @NotNull String amount) {
        return withAmount(amount, parsed -> addVariable(playerId, variable, parsed));
    }

    @NotNull
    default CompletableFuture<YOVOperationResult> addVariable(@NotNull String playerName,
                                                              @NotNull String variable,
                                                              @NotNull String amount) {
        return withAmount(amount, parsed -> addVariable(playerName, variable, parsed));
    }

    @NotNull
    CompletableFuture<YOVOperationResult> remVariable(@NotNull UUID playerId,
                                                      @NotNull String variable,
                                                      @NotNull BigDecimal amount);

    @NotNull
    CompletableFuture<YOVOperationResult> remVariable(@NotNull String playerName,
                                                      @NotNull String variable,
                                                      @NotNull BigDecimal amount);

    @NotNull
    default CompletableFuture<YOVOperationResult> remVariable(@NotNull UUID playerId,
                                                              @NotNull String variable,
                                                              @NotNull String amount) {
        return withAmount(amount, parsed -> remVariable(playerId, variable, parsed));
    }

    @NotNull
    default CompletableFuture<YOVOperationResult> remVariable(@NotNull String playerName,
                                                              @NotNull String variable,
                                                              @NotNull String amount) {
        return withAmount(amount, parsed -> remVariable(playerName, variable, parsed));
    }

    @NotNull
    CompletableFuture<YOVOperationResult> deleteVariable(@NotNull UUID playerId, @NotNull String variable);

    @NotNull
    CompletableFuture<YOVOperationResult> deleteVariable(@NotNull String playerName, @NotNull String variable);

    @NotNull
    CompletableFuture<YOVOperationResult> clearVariables(@NotNull UUID playerId);

    @NotNull
    CompletableFuture<YOVOperationResult> clearVariables(@NotNull String playerName);

    boolean isPlayerReady(@NotNull UUID playerId);

    @Deprecated
    boolean isPlayerLoaded(@NotNull String playerName);

    boolean hasPlayerSnapshot(@NotNull String playerName);

    boolean hasPlayerSnapshot(@NotNull UUID playerId);

    @NotNull
    List<String> getKnownVariableNames();

    @Nullable
    String normalizeVariable(@Nullable String variable);
}

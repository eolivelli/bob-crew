package bobcrew.server;

import java.math.BigDecimal;

import org.springframework.http.HttpStatus;

/**
 * What a session asks of its agent besides its container: Bob Shell's cost limit, and the context window its usage is
 * measured against.
 *
 * @param maxCost the most one of the agent's tasks may cost (Bob's {@code session.maxCost}, in Bobcoins), or null for
 * no limit. Bob checks it before each turn, so a turn that starts under it may end over it; a compaction or a clear
 * starts a new task, which starts from nothing again. The container gets it as {@code BOBCREW_MAX_COST}, which the
 * image's {@code profile.d/30-bob-settings.sh} writes into Bob's settings.
 * @param contextWindow the context window in tokens that {@code GET /sessions/{id}/usage} compares the context with.
 * ACP does not say which model a turn uses, nor its window, and Bob takes its own from the model: this only sets
 * what the session reports.
 */
record AgentSettings(Double maxCost, long contextWindow) {

    static final double MAX_COST_CEILING = 1_000_000;

    static final long MIN_CONTEXT_WINDOW = 1_000;

    static final long MAX_CONTEXT_WINDOW = 10_000_000;

    /**
     * Checks what a client asked for.
     * @param maxCost null or 0 for no limit
     * @param contextWindow null for the server's ({@code bobcrew.context-window})
     * @throws ApiException 400 for a value out of range
     */
    static AgentSettings of(Double maxCost, Long contextWindow, BobCrewProperties properties) {
        if (maxCost != null && (maxCost.isNaN() || maxCost < 0 || maxCost > MAX_COST_CEILING)) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "The cost limit must be a number of Bobcoins between 0 (no limit) and " + (long) MAX_COST_CEILING);
        }
        if (contextWindow != null && (contextWindow < MIN_CONTEXT_WINDOW || contextWindow > MAX_CONTEXT_WINDOW)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The context window must be between " + MIN_CONTEXT_WINDOW
                    + " and " + MAX_CONTEXT_WINDOW + " tokens");
        }
        return new AgentSettings(maxCost == null || maxCost == 0 ? null : maxCost,
                contextWindow == null ? properties.contextWindow() : contextWindow);
    }

    /** The cost limit as the container's environment has it: a plain decimal number, or null. */
    String maxCostText() {
        return maxCost == null ? null : BigDecimal.valueOf(maxCost).stripTrailingZeros().toPlainString();
    }
}

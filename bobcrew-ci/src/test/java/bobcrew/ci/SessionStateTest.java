package bobcrew.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

class SessionStateTest {

    private final SessionState state = new SessionState();

    private void apply(String event) {
        state.apply(UiClient.JSON.readTree(event));
    }

    @Test
    void theAgentIsDoneWhenIdleAfterATurnWithNoWakeupPending() throws Exception {
        apply("{\"seq\":1,\"type\":\"status\",\"data\":{\"status\":\"IDLE\"}}");
        assertThat(state.awaitDone(Instant.now().plusMillis(200), Duration.ZERO)).as("no turn yet").isNull();
        apply("{\"seq\":2,\"type\":\"status\",\"data\":{\"status\":\"RUNNING\"}}");
        apply("{\"seq\":3,\"type\":\"wakeups\",\"data\":{\"wakeups\":[{\"id\":\"w\"}]}}");
        apply("{\"seq\":4,\"type\":\"turn_end\",\"data\":{\"stopReason\":\"end_turn\"}}");
        apply("{\"seq\":5,\"type\":\"status\",\"data\":{\"status\":\"IDLE\"}}");
        assertThat(state.awaitDone(Instant.now().plusMillis(200), Duration.ZERO)).as("a wake-up is pending").isNull();
        apply("{\"seq\":9,\"type\":\"wakeups\",\"data\":{\"wakeups\":[]}}");
        assertThat(state.awaitDone(null, Duration.ZERO))
            .isEqualTo(new SessionState.Outcome(SessionState.Ending.DONE, "end_turn"));
        assertThat(state.lastSeq()).isEqualTo(9);
    }

    @Test
    void lingersWhileDoneAndEndsWithTheSession() throws Exception {
        apply("{\"seq\":1,\"type\":\"turn_end\",\"data\":{\"stopReason\":\"refusal\"}}");
        apply("{\"seq\":2,\"type\":\"status\",\"data\":{\"status\":\"IDLE\"}}");
        long start = System.nanoTime();
        assertThat(state.awaitDone(null, Duration.ofMillis(300)).stopReason()).isEqualTo("refusal");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        apply("{\"seq\":3,\"type\":\"status\",\"data\":{\"status\":\"FAILED\"}}");
        assertThat(state.awaitDone(null, Duration.ofHours(1)).ending()).isEqualTo(SessionState.Ending.FAILED);
        apply("{\"seq\":4,\"type\":\"status\",\"data\":{\"status\":\"CLOSED\"}}");
        assertThat(state.closed()).isTrue();
    }
}

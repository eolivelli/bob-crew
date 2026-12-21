package bobcrew.ci;

import java.time.Duration;
import java.time.Instant;

import tools.jackson.databind.JsonNode;

/**
 * What the launcher knows of its session, from its events, and when the job is over. The agent is done when a turn
 * has ended, the session is idle and no wake-up is pending: a wake-up is the agent's way of coming back later (to check
 * on a test run, say), so the job waits for it. People using the UI can keep it going with prompts of their own.
 */
final class SessionState {

    enum Ending {
        /** The agent is done. */
        DONE,
        /** Someone closed the session. */
        CLOSED,
        /** The agent's container stopped. */
        FAILED
    }

    /** How the session ended, and the stop reason of its last turn (null if none ended). */
    record Outcome(Ending ending, String stopReason) {
    }

    private long lastSeq;

    private String status = "STARTING";

    private int turnsEnded;

    private String stopReason;

    private int pendingWakeups;

    synchronized void apply(JsonNode event) {
        lastSeq = Math.max(lastSeq, event.path("seq").asLong(0));
        JsonNode data = event.path("data");
        switch (event.path("type").asString("")) {
            case "status" -> status = data.path("status").asString(status);
            case "turn_end" -> {
                turnsEnded++;
                stopReason = data.path("stopReason").asString(null);
            }
            case "wakeups" -> pendingWakeups = data.path("wakeups").size();
            default -> {
                return;
            }
        }
        notifyAll();
    }

    synchronized long lastSeq() {
        return lastSeq;
    }

    synchronized boolean closed() {
        return status.equals("CLOSED");
    }

    synchronized boolean running() {
        return status.equals("RUNNING");
    }

    private boolean done() {
        return turnsEnded > 0 && status.equals("IDLE") && pendingWakeups == 0;
    }

    /**
     * Waits until the session ends or the agent has been done for {@code linger} (activity in between starts that
     * wait again).
     * @param deadline when the job must end, or null for never
     * @return how it ended, or null if the deadline came first while the agent was not done
     */
    synchronized Outcome awaitDone(Instant deadline, Duration linger) throws InterruptedException {
        Instant doneSince = null;
        while (true) {
            if (status.equals("FAILED")) {
                return new Outcome(Ending.FAILED, stopReason);
            }
            if (status.equals("CLOSED")) {
                return new Outcome(Ending.CLOSED, stopReason);
            }
            Instant now = Instant.now();
            if (done()) {
                doneSince = doneSince == null ? now : doneSince;
                if (!now.isBefore(doneSince.plus(linger)) || deadline != null && !now.isBefore(deadline)) {
                    return new Outcome(Ending.DONE, stopReason);
                }
            } else {
                doneSince = null;
                if (deadline != null && !now.isBefore(deadline)) {
                    return null;
                }
            }
            long wait = 1000;
            if (deadline != null) {
                wait = Math.min(wait, Duration.between(now, deadline).toMillis());
            }
            if (doneSince != null) {
                wait = Math.min(wait, Duration.between(now, doneSince.plus(linger)).toMillis());
            }
            wait(Math.max(1, wait));
        }
    }
}

package bobcrew.server;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A session's wake-ups: turns its agent asked for, to be started later by the server. An agent only acts inside a
 * turn that a client starts, and Bob Shell has no way to schedule one (a detached command ending does not wake
 * it), so an agent that must check on something later, such as a test run on a cluster, asks the server, which
 * is its ACP client: {@code bobcrew-wakeup} in the container writes a request file, {@link AgentSession} collects
 * the files when the turn ends and hands them to {@link #apply}.
 *
 * <p>Three kinds: once after a delay ({@code in}); at an interval until a deadline ({@code every}); and when a
 * command succeeds ({@code until}, run in the container by the server every {@code every}, no model involved), or
 * at the deadline if it never does. This class keeps the schedule and writes the text the agent gets; running the
 * checks and the turns is {@link AgentSession}'s. Thread-safe.
 */
final class SessionWakeups {

    enum Kind {
        ONCE, REPEAT, UNTIL
    }

    /** What clients see of a wake-up. */
    record View(String id, Kind kind, String message, Long everySeconds, String until, Instant createdAt,
            Instant deadline, Instant nextAt, int fired) {
    }

    /** A wake-up whose turn should start now. */
    record Due(String id, String text, String reason) {
    }

    /** What applying the agent's requests did: whether the schedule changed, and why requests were refused. */
    record Applied(boolean changed, List<String> refused) {
    }

    /** One request file, as {@code bobcrew-wakeup} writes it: {@code key=value} lines, an empty line, the message. */
    record Request(Map<String, String> fields, String message) {

        static Request parse(String text) {
            Map<String, String> fields = new LinkedHashMap<>();
            String[] lines = text.split("\n", -1);
            int i = 0;
            for (; i < lines.length && !lines[i].isEmpty(); i++) {
                int equals = lines[i].indexOf('=');
                if (equals > 0) {
                    fields.put(lines[i].substring(0, equals), lines[i].substring(equals + 1));
                }
            }
            String message = i + 1 < lines.length ? String.join("\n", List.of(lines).subList(i + 1, lines.length)) : "";
            return new Request(fields, message.strip());
        }
    }

    /** Longest message and check output kept, in characters: they go into a prompt. */
    static final int MAX_MESSAGE = 4000;

    static final int MAX_OUTPUT = 2000;

    private static final class Wakeup {
        final String id;
        final Kind kind;
        final String message;
        final Duration every;
        final String until;
        final Instant createdAt;
        final Instant deadline;
        Instant nextAt;
        int fired;
        /** For UNTIL: a check is running. */
        boolean checking;
        /** Set when its turn is due, until it has started. */
        Due due;

        Wakeup(String id, Kind kind, String message, Duration every, String until, Instant createdAt,
                Instant deadline, Instant nextAt) {
            this.id = id;
            this.kind = kind;
            this.message = message;
            this.every = every;
            this.until = until;
            this.createdAt = createdAt;
            this.deadline = deadline;
            this.nextAt = nextAt;
        }

        View view() {
            return new View(id, kind, message, every == null ? null : every.toSeconds(), until, createdAt, deadline,
                    nextAt, fired);
        }
    }

    private final BobCrewProperties.Wakeups settings;

    private final List<Wakeup> wakeups = new ArrayList<>();

    private int counter;

    SessionWakeups(BobCrewProperties.Wakeups settings) {
        this.settings = settings;
    }

    synchronized List<View> list() {
        return wakeups.stream().map(Wakeup::view).toList();
    }

    synchronized boolean isEmpty() {
        return wakeups.isEmpty();
    }

    /** Applies the agent's requests, oldest first. */
    synchronized Applied apply(List<Request> requests, Instant now) {
        boolean changed = false;
        List<String> refused = new ArrayList<>();
        for (Request request : requests) {
            String action = request.fields().getOrDefault("action", "add");
            try {
                if (action.equals("cancel")) {
                    String which = request.fields().getOrDefault("id", "");
                    if (which.equals("all")) {
                        changed |= !wakeups.isEmpty();
                        wakeups.clear();
                    } else if (!wakeups.removeIf(w -> w.id.equals(which))) {
                        throw new IllegalArgumentException("there is no wake-up " + which + " to cancel");
                    } else {
                        changed = true;
                    }
                } else if (action.equals("add")) {
                    wakeups.add(create(request, now));
                    changed = true;
                } else {
                    throw new IllegalArgumentException("unknown action " + action);
                }
            } catch (IllegalArgumentException e) {
                refused.add(e.getMessage());
            }
        }
        return new Applied(changed, refused);
    }

    private Wakeup create(Request request, Instant now) {
        if (wakeups.size() >= settings.maxPerSession()) {
            throw new IllegalArgumentException("this session already has " + wakeups.size()
                    + " wake-ups, the most it may have; cancel one first");
        }
        String message = request.message();
        if (message.isEmpty()) {
            throw new IllegalArgumentException("a wake-up needs a message: what to do when it comes");
        }
        if (message.length() > MAX_MESSAGE) {
            message = message.substring(0, MAX_MESSAGE);
        }
        Duration in = duration(request, "in");
        Duration every = duration(request, "every");
        Duration forTime = duration(request, "for");
        String until = request.fields().get("until");
        if (until != null && until.isBlank()) {
            until = null;
        }
        Duration max = settings.maxDuration();
        Kind kind;
        Instant deadline;
        Instant nextAt;
        if (in != null) {
            if (every != null || until != null || forTime != null) {
                throw new IllegalArgumentException("--in cannot be combined with --every, --until or --for");
            }
            checkMinimum(in, "--in");
            checkMaximum(in, "--in");
            kind = Kind.ONCE;
            nextAt = now.plus(in);
            deadline = nextAt;
        } else if (until != null || every != null) {
            if (every == null) {
                every = settings.minInterval();
            }
            checkMinimum(every, "--every");
            if (forTime != null) {
                checkMaximum(forTime, "--for");
            }
            kind = until != null ? Kind.UNTIL : Kind.REPEAT;
            deadline = now.plus(forTime != null ? forTime : max);
            nextAt = now.plus(every);
            if (nextAt.isAfter(deadline)) {
                throw new IllegalArgumentException("--every is longer than --for: it would never come");
            }
        } else {
            throw new IllegalArgumentException("say when: --in, --every or --until");
        }
        counter++;
        return new Wakeup("w" + counter, kind, message, every, until, now, deadline, nextAt);
    }

    private static Duration duration(Request request, String name) {
        String value = request.fields().get(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.strip());
            if (seconds <= 0) {
                throw new NumberFormatException();
            }
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + name + " must be a positive number of seconds, not " + value);
        }
    }

    private void checkMinimum(Duration value, String option) {
        if (value.compareTo(settings.minInterval()) < 0) {
            throw new IllegalArgumentException(option + " must be at least " + human(settings.minInterval()));
        }
    }

    private void checkMaximum(Duration value, String option) {
        if (value.compareTo(settings.maxDuration()) > 0) {
            throw new IllegalArgumentException(option + " must be at most " + human(settings.maxDuration()));
        }
    }

    /** Cancels one wake-up; false if there is none with this id. */
    synchronized boolean cancel(String id) {
        return wakeups.removeIf(w -> w.id.equals(id));
    }

    /** Cancels all; whether there were any. */
    synchronized boolean clear() {
        boolean any = !wakeups.isEmpty();
        wakeups.clear();
        return any;
    }

    /**
     * The checks to run now: {@link Kind#UNTIL} wake-ups whose check time has come, marked as checking until
     * {@link #checked}. Wake-ups of the other kinds whose time has come, and checks past their deadline, become due.
     */
    synchronized List<View> checksToRun(Instant now) {
        List<View> checks = new ArrayList<>();
        for (Wakeup w : wakeups) {
            if (w.due != null || w.checking || now.isBefore(w.nextAt)) {
                continue;
            }
            switch (w.kind) {
                case ONCE, REPEAT -> {
                    boolean last = w.kind == Kind.ONCE || now.plus(w.every).isAfter(w.deadline);
                    w.due = new Due(w.id, text(w, last ? "this was its last time; it is over" : null, null), "time");
                }
                case UNTIL -> {
                    w.checking = true;
                    checks.add(w.view());
                }
            }
        }
        return checks;
    }

    /**
     * Records a check's result: success makes the wake-up due; failure schedules the next check, or, past the
     * deadline, makes it due with the last output.
     * @param exitCode -1 if the check did not finish
     */
    synchronized void checked(String id, int exitCode, String output, Instant now) {
        for (Wakeup w : wakeups) {
            if (!w.id.equals(id)) {
                continue;
            }
            w.checking = false;
            String tail = output == null ? "" : output.strip();
            if (tail.length() > MAX_OUTPUT) {
                tail = "…" + tail.substring(tail.length() - MAX_OUTPUT);
            }
            String result = "Output of `" + w.until + "` (" + (exitCode == -1 ? "it did not finish in "
                    + human(settings.checkTimeout()) : "exit code " + exitCode) + "):\n" + (tail.isEmpty() ? "(none)" : tail);
            if (exitCode == 0) {
                w.due = new Due(w.id, text(w, "its condition succeeded", result), "condition");
            } else if (!now.isBefore(w.deadline)) {
                w.due = new Due(w.id, text(w, "its condition did not succeed before its deadline, "
                        + w.deadline.truncatedTo(ChronoUnit.SECONDS) + "; it is over", result), "deadline");
            } else {
                // the last check is at the deadline
                Instant next = now.plus(w.every);
                w.nextAt = next.isAfter(w.deadline) ? w.deadline : next;
            }
            return;
        }
    }

    /** The first wake-up whose turn should start, or null. */
    synchronized Due nextDue() {
        return wakeups.stream().filter(w -> w.due != null).map(w -> w.due).findFirst().orElse(null);
    }

    /** Its turn started: a repeating wake-up goes on, the others are over. */
    synchronized void started(String id, Instant now) {
        for (var it = wakeups.iterator(); it.hasNext();) {
            Wakeup w = it.next();
            if (!w.id.equals(id)) {
                continue;
            }
            w.due = null;
            w.fired++;
            if (w.kind == Kind.REPEAT && !now.plus(w.every).isAfter(w.deadline)) {
                w.nextAt = now.plus(w.every);
            } else {
                it.remove();
            }
            return;
        }
    }

    /**
     * The text of a wake-up's turn. It says that the server sent it, not the user, what it is, and how to stop it.
     * @param outcome why it ends, when it does
     * @param result a check's output, or null
     */
    private static String text(Wakeup w, String outcome, String result) {
        StringBuilder text = new StringBuilder("[Wake-up ").append(w.id).append(" from bob-crew, which you asked for at ")
            .append(w.createdAt.truncatedTo(ChronoUnit.SECONDS)).append(" (").append(describe(w)).append(")");
        if (outcome != null) {
            text.append("; ").append(outcome);
        } else if (w.kind == Kind.REPEAT) {
            text.append("; it comes again until ").append(w.deadline.truncatedTo(ChronoUnit.SECONDS))
                .append(" unless you run `bobcrew-wakeup --cancel ").append(w.id).append("`");
        }
        text.append(". This is not a message from the user. Your message to yourself:]\n\n").append(w.message);
        if (result != null) {
            text.append("\n\n").append(result);
        }
        return text.toString();
    }

    private static String describe(Wakeup w) {
        return switch (w.kind) {
            case ONCE -> "once, " + human(Duration.between(w.createdAt, w.nextAt)) + " later";
            case REPEAT -> "every " + human(w.every);
            case UNTIL -> "when `" + w.until + "` succeeds, checked every " + human(w.every);
        };
    }

    /** For the state file the agent reads with {@code bobcrew-wakeup --list}. */
    synchronized String stateText(List<String> refused) {
        StringBuilder text = new StringBuilder();
        if (wakeups.isEmpty()) {
            text.append("No wake-ups are scheduled.\n");
        }
        for (Wakeup w : wakeups) {
            text.append(w.id).append(": ").append(describe(w)).append(", next ")
                .append(w.kind == Kind.UNTIL ? "check " : "").append(w.nextAt.truncatedTo(ChronoUnit.SECONDS))
                .append(", until ").append(w.deadline.truncatedTo(ChronoUnit.SECONDS))
                .append(w.fired > 0 ? ", came " + w.fired + " time(s)" : "").append(": ")
                .append(w.message.replaceAll("\\s+", " ")).append('\n');
        }
        for (String reason : refused) {
            text.append("Refused at the end of the last turn: ").append(reason).append('\n');
        }
        return text.toString();
    }

    static String human(Duration duration) {
        long seconds = duration.toSeconds();
        if (seconds % 86400 == 0) {
            return seconds / 86400 + "d";
        }
        if (seconds % 3600 == 0) {
            return seconds / 3600 + "h";
        }
        if (seconds % 60 == 0) {
            return seconds / 60 + "m";
        }
        return seconds + "s";
    }
}

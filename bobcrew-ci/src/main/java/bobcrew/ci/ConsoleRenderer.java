package bobcrew.ci;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import tools.jackson.databind.JsonNode;

/**
 * Turns a session's events into lines for the CI job's log, as a person reads them: one line per thing that
 * happened, the agent's messages as text (streamed chunks gathered into lines), tool calls by their title and how
 * they ended. Plain ASCII markers, since CI consoles do not all show more.
 */
final class ConsoleRenderer {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    /** The longest line of streamed text printed before its line break arrives. */
    static final int WRAP = 160;

    private final Consumer<String> out;

    private final boolean showThoughts;

    private final boolean showToolOutput;

    /** Text streamed by the agent and not printed yet, since its line is not over; and which kind it is. */
    private final StringBuilder pending = new StringBuilder();

    private String pendingKind;

    private String pendingTime = "";

    private final Map<String, String> toolTitles = new HashMap<>();
    private final Set<String> ended = new HashSet<>();

    /** From Bob's usage_update (Bob Shell 2.2.0 and later): cost of the tasks a compaction ended, then the current one's. */
    private double earlierCost;
    private double taskCost;
    private long contextTokens;
    private long contextWindow;
    private boolean usageSeen;

    ConsoleRenderer(Consumer<String> out, boolean showThoughts, boolean showToolOutput) {
        this.out = out;
        this.showThoughts = showThoughts;
        this.showToolOutput = showToolOutput;
    }

    void render(JsonNode event) {
        String type = event.path("type").asString("");
        String time = time(event);
        JsonNode data = event.path("data");
        String user = event.path("user").asString("");
        if (type.equals("update")) {
            update(time, data);
            return;
        }
        flush();
        switch (type) {
            case "user_prompt" -> block(time, ">> prompt" + (user.isEmpty() ? "" : " (" + user + ")") + ":",
                    data.path("text").asString(""));
            case "wakeup" -> block(time, ">> wake-up (" + data.path("reason").asString("?") + "):",
                    data.path("text").asString(""));
            case "wakeups" -> {
                List<String> pending = new ArrayList<>();
                data.path("wakeups").valueStream().forEach(wakeup -> pending.add(wakeupText(wakeup)));
                line(time, pending.isEmpty() ? "wake-ups: none pending" : "wake-ups pending: " + String.join("; ", pending));
            }
            case "permission_request" -> toolTitles.putIfAbsent(data.path("toolCallId").asString(""),
                    data.path("toolCall").path("title").asString(""));
            case "permission_resolved" -> {
                String title = toolTitles.getOrDefault(data.path("toolCallId").asString(""), "a tool call");
                String how = data.path("auto").asBoolean(false) ? "approved automatically"
                        : data.path("timedOut").asBoolean(false) ? "nobody answered"
                        : "answered" + (user.isEmpty() ? "" : " by " + user);
                line(time, "permission: " + title + " -> " + how + " (" + data.path("optionId").asString("cancelled") + ")");
            }
            case "turn_end" -> line(time, "== turn ended: " + data.path("stopReason").asString("?") + usage());
            case "status" -> {
                String status = data.path("status").asString("");
                if (!status.equals("RUNNING") && !status.equals("IDLE")) {
                    line(time, "status: " + status.toLowerCase());
                }
            }
            case "error" -> line(time, "ERROR: " + data.path("message").asString(""));
            case "repository_cloned" -> line(time, "cloned " + data.path("url").asString("?")
                    + (data.hasNonNull("branch") ? " (branch " + data.path("branch").asString() + ")" : "") + " into "
                    + data.path("path").asString("?"));
            case "inputs_mounted" -> {
                List<String> paths = new ArrayList<>();
                data.path("inputs").valueStream().forEach(input -> paths.add(input.path("path").asString("?")));
                line(time, "read-only inputs: " + String.join(", ", paths));
            }
            case "file_uploaded" -> line(time, (user.isEmpty() ? "someone" : user) + " uploaded "
                    + data.path("path").asString("?"));
            case "resumed" -> line(time, "session resumed (" + data.path("from").asString("?") + ")");
            case "compacting" -> line(time, "compacting the conversation");
            case "compacted" -> {
                if (!data.path("sameTask").asBoolean(false)) { // the agent's own compaction keeps the task's cost
                    earlierCost += taskCost;
                    taskCost = 0;
                }
                line(time, "conversation compacted");
            }
            case "cleared" -> {
                earlierCost = taskCost = 0;
                usageSeen = false;
                line(time, "session cleared" + (user.isEmpty() ? "" : " by " + user));
            }
            case "shared", "secrets_refreshed", "user_profile_refreshed" -> line(time, type.replace('_', ' ')
                    + (user.isEmpty() ? "" : " by " + user));
            default -> {
                // an event type of a newer server: nothing a person needs here
            }
        }
    }

    private void update(String time, JsonNode data) {
        String kind = data.path("sessionUpdate").asString("");
        switch (kind) {
            case "agent_message_chunk" -> stream(time, "agent", data.path("content").path("text").asString(""));
            case "agent_thought_chunk" -> {
                if (showThoughts) {
                    stream(time, "thinking", data.path("content").path("text").asString(""));
                }
            }
            case "tool_call" -> {
                flush();
                String id = data.path("toolCallId").asString("");
                String title = data.path("title").asString("tool call");
                toolTitles.put(id, title);
                line(time, "tool: " + title);
                toolOutput(time, data);
                finished(time, id, data.path("status").asString(""));
            }
            case "tool_call_update" -> {
                String id = data.path("toolCallId").asString("");
                if (data.hasNonNull("title")) {
                    toolTitles.put(id, data.path("title").asString());
                }
                if (showToolOutput && data.has("content")) {
                    flush();
                    toolOutput(time, data);
                }
                String status = data.path("status").asString("");
                if (status.equals("completed") || status.equals("failed")) {
                    flush();
                    finished(time, id, status);
                }
            }
            case "usage_update" -> {
                usageSeen = true;
                taskCost = data.path("cost").path("amount").asDouble(0);
                contextTokens = data.path("used").asLong(0);
                contextWindow = data.path("size").asLong(0);
            }
            case "plan" -> {
                flush();
                StringBuilder plan = new StringBuilder("plan:");
                data.path("entries").valueStream().forEach(entry -> plan.append("\n    ")
                        .append(switch (entry.path("status").asString("")) {
                            case "completed" -> "[x] ";
                            case "in_progress" -> "[>] ";
                            default -> "[ ] ";
                        })
                        .append(entry.path("content").asString("")));
                line(time, plan.toString());
            }
            default -> {
                // modes, commands, usage: nothing for the log
            }
        }
    }

    private String usage() {
        if (!usageSeen) {
            return "";
        }
        String text = String.format(Locale.ROOT, " (%.2f Bobcoins", earlierCost + taskCost);
        if (contextWindow > 0) {
            text += String.format(Locale.ROOT, ", context %dk / %dk", Math.round(contextTokens / 1000.0),
                    Math.round(contextWindow / 1000.0));
        }
        return text + ")";
    }

    private void finished(String time, String id, String status) {
        if ((status.equals("completed") || status.equals("failed")) && !ended.add(id)) {
            return; // Bob can report a tool call's end twice
        }
        if (status.equals("completed")) {
            line(time, "tool done: " + toolTitles.getOrDefault(id, id));
        } else if (status.equals("failed")) {
            line(time, "tool FAILED: " + toolTitles.getOrDefault(id, id));
        }
    }

    private void toolOutput(String time, JsonNode data) {
        if (!showToolOutput) {
            return;
        }
        data.path("content").valueStream().forEach(item -> {
            String text = item.path("content").path("text").asString("");
            if (!text.isEmpty()) {
                block(time, "tool output:", text);
            }
        });
    }

    private void stream(String time, String kind, String text) {
        if (pendingKind != null && !pendingKind.equals(kind)) {
            flush();
        }
        if (pendingKind == null) {
            pendingKind = kind;
            pendingTime = time;
        }
        pending.append(text);
        int newline;
        while ((newline = pending.indexOf("\n")) >= 0) {
            out.accept(prefix(pendingTime) + pendingKind + ": " + pending.substring(0, newline));
            pending.delete(0, newline + 1);
            pendingTime = time;
        }
        // a long message without line breaks must still show while it streams: cut it at a space
        while (pending.length() > WRAP) {
            int space = pending.lastIndexOf(" ", WRAP);
            int end = space > 0 ? space : WRAP;
            out.accept(prefix(pendingTime) + pendingKind + ": " + pending.substring(0, end));
            pending.delete(0, space > 0 ? end + 1 : end);
            pendingTime = time;
        }
    }

    /** Prints what the agent streamed whose line was not over yet. */
    void flush() {
        if (pendingKind != null && !pending.isEmpty()) {
            out.accept(prefix(pendingTime) + pendingKind + ": " + pending);
        }
        pending.setLength(0);
        pendingKind = null;
    }

    private void line(String time, String text) {
        out.accept(prefix(time) + text);
    }

    private void block(String time, String heading, String text) {
        StringBuilder block = new StringBuilder(prefix(time)).append(heading);
        for (String line : text.strip().split("\n", -1)) {
            block.append("\n    ").append(line);
        }
        out.accept(block.toString());
    }

    private static String wakeupText(JsonNode wakeup) {
        String text = wakeup.path("message").asString("");
        String until = wakeup.path("until").asString("");
        String next = wakeup.path("nextAt").asString("");
        return (text.length() > 60 ? text.substring(0, 60) + "..." : text)
                + (until.isEmpty() ? "" : " until `" + until + "`")
                + (next.isEmpty() ? "" : " (next " + next + ")");
    }

    private static String prefix(String time) {
        return time.isEmpty() ? "" : "[" + time + "] ";
    }

    private static String time(JsonNode event) {
        try {
            return TIME.format(Instant.parse(event.path("time").asString("")));
        } catch (RuntimeException e) {
            return "";
        }
    }
}

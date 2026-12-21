package bobcrew.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ConsoleRendererTest {

    private final List<String> lines = new ArrayList<>();

    private final ConsoleRenderer renderer = new ConsoleRenderer(lines::add, false, false);

    @Test
    void gathersStreamedTextIntoLinesAndNamesToolsByTitle() {
        render("{\"type\":\"user_prompt\",\"user\":\"ci\",\"data\":{\"text\":\"fix it\\nplease\"}}");
        render(update("{\"sessionUpdate\":\"agent_thought_chunk\",\"content\":{\"text\":\"hidden\"}}"));
        render(update("{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"text\":\"Hel\"}}"));
        render(update("{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"text\":\"lo\\nwor\"}}"));
        render(update("{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"t1\",\"title\":\"Run `mvn test`\","
                + "\"status\":\"pending\"}"));
        render("{\"type\":\"permission_request\",\"data\":{\"toolCallId\":\"t1\",\"toolCall\":{\"title\":\"Run `mvn test`\"}}}");
        render("{\"type\":\"permission_resolved\",\"data\":{\"toolCallId\":\"t1\",\"optionId\":\"allow-always\","
                + "\"auto\":true}}");
        render(update("{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"t1\",\"status\":\"completed\","
                + "\"content\":[{\"content\":{\"text\":\"BUILD SUCCESS\"}}]}"));
        render(update("{\"sessionUpdate\":\"plan\",\"entries\":[{\"content\":\"a\",\"status\":\"completed\"},"
                + "{\"content\":\"b\",\"status\":\"pending\"}]}"));
        render("{\"type\":\"wakeups\",\"data\":{\"wakeups\":[{\"message\":\"check CI\",\"until\":\"test -f x\"}]}}");
        render("{\"type\":\"status\",\"data\":{\"status\":\"RUNNING\"}}");
        render("{\"type\":\"turn_end\",\"data\":{\"stopReason\":\"end_turn\"}}");
        render("{\"type\":\"inputs_mounted\",\"data\":{\"inputs\":[{\"name\":\"d\",\"path\":\"/opt/inputs/d\"}]}}");
        render("{\"type\":\"some_future_event\",\"data\":{}}");

        assertThat(lines).containsExactly(
                ">> prompt (ci):\n    fix it\n    please",
                "agent: Hello",
                "agent: wor",
                "tool: Run `mvn test`",
                "permission: Run `mvn test` -> approved automatically (allow-always)",
                "tool done: Run `mvn test`",
                "plan:\n    [x] a\n    [ ] b",
                "wake-ups pending: check CI until `test -f x`",
                "== turn ended: end_turn",
                "read-only inputs: /opt/inputs/d");
    }

    @Test
    void showsThoughtsAndToolOutputWhenAsked() {
        ConsoleRenderer verbose = new ConsoleRenderer(lines::add, true, true);
        verbose.render(json(update("{\"sessionUpdate\":\"agent_thought_chunk\",\"content\":{\"text\":\"hmm\"}}")));
        verbose.render(json(update("{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"t\",\"status\":\"failed\","
                + "\"content\":[{\"content\":{\"text\":\"BUILD FAILURE\"}}]}")));
        assertThat(lines).containsExactly("thinking: hmm", "tool output:\n    BUILD FAILURE", "tool FAILED: t");
    }

    @Test
    void endsATurnWithTheAgentsLatestUsage() {
        render(update("{\"sessionUpdate\":\"usage_update\",\"used\":84321,\"size\":200000,\"cost\":{\"amount\":1.25}}"));
        render("{\"type\":\"turn_end\",\"data\":{\"stopReason\":\"end_turn\"}}");
        render("{\"type\":\"compacted\",\"data\":{}}");
        render(update("{\"sessionUpdate\":\"usage_update\",\"used\":3000,\"size\":0,\"cost\":{\"amount\":0.25}}"));
        render("{\"type\":\"turn_end\",\"data\":{\"stopReason\":\"end_turn\"}}");
        // the agent's own compaction keeps its task, whose cost goes on
        render("{\"type\":\"compacted\",\"data\":{\"sameTask\":true}}");
        render(update("{\"sessionUpdate\":\"usage_update\",\"used\":2000,\"size\":0,\"cost\":{\"amount\":0.5}}"));
        render("{\"type\":\"turn_end\",\"data\":{\"stopReason\":\"end_turn\"}}");
        assertThat(lines).containsExactly("== turn ended: end_turn (1.25 Bobcoins, context 84k / 200k)",
                "conversation compacted", "== turn ended: end_turn (1.50 Bobcoins)", "conversation compacted",
                "== turn ended: end_turn (1.75 Bobcoins)");
    }

    @Test
    void printsTheEndOfAToolCallOnce() {
        render(update("{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"t\",\"title\":\"Read x\",\"status\":\"failed\"}"));
        render(update("{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"t\",\"status\":\"failed\"}"));
        assertThat(lines).containsExactly("tool: Read x", "tool FAILED: Read x");
    }

    @Test
    void printsALongMessageWhileItStreams() {
        for (int i = 0; i < 40; i++) {
            render(update("{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"text\":\"tick " + i + " \"}}"));
        }
        assertThat(lines).isNotEmpty().allSatisfy(line -> assertThat(line.length())
            .isLessThanOrEqualTo("agent: ".length() + ConsoleRenderer.WRAP));
        assertThat(lines.get(0)).startsWith("agent: tick 0 tick 1").doesNotEndWith(" ");
    }

    private void render(String event) {
        renderer.render(json(event));
    }

    private static String update(String data) {
        return "{\"type\":\"update\",\"data\":" + data + "}";
    }

    private static JsonNode json(String text) {
        return UiClient.JSON.readTree(text);
    }
}

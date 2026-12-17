package bobcrew.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wake-ups end to end: the fake agent runs {@code bobcrew-wakeup} in its container ({@code shell:}), the server
 * collects the request when the turn ends and starts the turn when it is due. Short intervals, so that the tests
 * do not wait for minutes. Skipped without Docker.
 */
@ExtendWith(TestDocker.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WakeupIntegrationTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef-wakeup-secret";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Path directory;

    private static final TestTls tls;

    static {
        try {
            directory = Files.createTempDirectory("bobcrew-wakeup-test");
            tls = TestTls.generate(directory);
            Files.writeString(directory.resolve("jwt.secret"), SECRET + "\n");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestDocker.register(registry);
        registry.add("bobcrew.tls.certificate", () -> "file:" + tls.certificatePem);
        registry.add("bobcrew.tls.private-key", () -> "file:" + tls.privateKeyPem);
        registry.add("bobcrew.auth.jwt-secret-file", () -> directory.resolve("jwt.secret").toString());
        registry.add("bobcrew.wakeups.min-interval", () -> "1s");
        registry.add("bobcrew.wakeups.max-duration", () -> "1h");
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().sslContext(tls.clientContext).build();

    private final String alice = Tokens.issue(SECRET.getBytes(StandardCharsets.UTF_8), "alice", Duration.ofHours(1),
            Tokens.DEFAULT_ISSUER, Tokens.DEFAULT_AUDIENCE);

    private final List<String> sessions = new ArrayList<>();

    @AfterEach
    void closeSessions() throws Exception {
        for (String id : sessions) {
            send("DELETE", "/sessions/" + id, null);
        }
    }

    @Test
    void aWakeupStartsATurnWhenItsTimeComes() throws Exception {
        String id = createSession();
        prompt(id, "shell: bobcrew-wakeup --in 2s report on the run");
        JsonNode wakeups = JSON.readTree(send("GET", "/sessions/" + id + "/wakeups", null).body());
        assertThat(wakeups).hasSize(1);
        assertThat(wakeups.get(0).get("id").asString()).isEqualTo("w1");
        assertThat(wakeups.get(0).get("kind").asString()).isEqualTo("ONCE");
        assertThat(wakeups.get(0).get("message").asString()).isEqualTo("report on the run");

        List<JsonNode> events = awaitWakeupTurn(id);
        JsonNode wakeup = events.stream().filter(e -> e.get("type").asString().equals("wakeup")).findFirst().orElseThrow();
        assertThat(wakeup.has("user")).isFalse();
        assertThat(wakeup.get("data").get("id").asString()).isEqualTo("w1");
        assertThat(wakeup.get("data").get("reason").asString()).isEqualTo("time");
        assertThat(wakeup.get("data").get("text").asString()).startsWith("[Wake-up w1 from bob-crew")
            .endsWith("report on the run");
        // the agent got it as a prompt
        assertThat(agentText(events, wakeup.get("seq").asLong())).startsWith("You said: [Wake-up w1 ");
        // and it is over
        assertThat(JSON.readTree(send("GET", "/sessions/" + id + "/wakeups", null).body())).isEmpty();
    }

    @Test
    void anUntilWakeupComesOnceItsCheckSucceedsInTheContainer() throws Exception {
        String id = createSession();
        prompt(id, "shell: bobcrew-wakeup --until 'cat /opt/workspace/done' --every 1s --for 10m collect the results");
        assertThat(JSON.readTree(send("GET", "/sessions/" + id + "/wakeups", null).body()).get(0).get("kind").asString())
            .isEqualTo("UNTIL");
        // the checks fail until the file is there; the agent sees what is scheduled
        Thread.sleep(2500);
        assertThat(wakeupSeq(id)).isZero();
        prompt(id, "shell: bobcrew-wakeup --list && echo all green > /opt/workspace/done");
        assertThat(lastAgentText(id)).contains("w1: when `cat /opt/workspace/done` succeeds, checked every 1s");

        List<JsonNode> events = awaitWakeupTurn(id);
        JsonNode wakeup = events.stream().filter(e -> e.get("type").asString().equals("wakeup")).findFirst().orElseThrow();
        assertThat(wakeup.get("data").get("reason").asString()).isEqualTo("condition");
        assertThat(wakeup.get("data").get("text").asString()).contains("its condition succeeded")
            .contains("collect the results").contains("(exit code 0):\nall green");
    }

    @Test
    void usersCancelWakeupsAndRefusedRequestsReachTheAgent() throws Exception {
        String id = createSession();
        prompt(id, "shell: bobcrew-wakeup --every 1h --for 1h report later");
        assertThat(send("DELETE", "/sessions/" + id + "/wakeups/w1", null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", "/sessions/" + id + "/wakeups/w1", null).statusCode()).isEqualTo(404);
        assertThat(JSON.readTree(send("GET", "/sessions/" + id + "/wakeups", null).body())).isEmpty();
        List<JsonNode> events = events(id, e -> e.get("type").asString().equals("wakeups") && e.has("user"));
        assertThat(events.getLast().get("user").asString()).isEqualTo("alice");
        assertThat(events.getLast().get("data").get("wakeups")).isEmpty();

        // the server refuses what the command could not know: there is no w1 any more
        prompt(id, "shell: bobcrew-wakeup --cancel w1");
        events = events(id, e -> e.get("type").asString().equals("error"));
        assertThat(events.getLast().get("data").get("message").asString())
            .isEqualTo("A wake-up the agent asked for was refused: there is no wake-up w1 to cancel");
        prompt(id, "hello");
        assertThat(lastAgentText(id)).startsWith("You said: [Note: bob-crew refused the wake-up you asked for: "
                + "there is no wake-up w1 to cancel.]");
    }

    private String createSession() throws Exception {
        HttpResponse<String> created = send("POST", "/sessions", "{}");
        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).get("id").asString();
        sessions.add(id);
        return id;
    }

    /** Sends a prompt and waits for its turn to end. */
    private void prompt(String id, String text) throws Exception {
        long before = session(id).get("lastSeq").asLong();
        assertThat(send("POST", "/sessions/" + id + "/prompt", JSON.writeValueAsString(Map.of("text", text)))
            .statusCode()).isEqualTo(202);
        events(id, e -> e.get("type").asString().equals("status") && e.get("seq").asLong() > before + 1
                && e.get("data").get("status").asString().equals("IDLE"));
    }

    /** The session's events up to the end of the turn of its first wake-up. */
    private List<JsonNode> awaitWakeupTurn(String id) throws Exception {
        boolean[] woken = {false};
        return events(id, e -> {
            woken[0] |= e.get("type").asString().equals("wakeup");
            return woken[0] && e.get("type").asString().equals("turn_end");
        });
    }

    /** The seq of the session's last wakeup event, or 0. */
    private long wakeupSeq(String id) throws Exception {
        return events(id, e -> false, Duration.ZERO).stream().filter(e -> e.get("type").asString().equals("wakeup"))
            .mapToLong(e -> e.get("seq").asLong()).max().orElse(0);
    }

    /** What the agent wrote in its last turn. */
    private String lastAgentText(String id) throws Exception {
        List<JsonNode> events = events(id, e -> false, Duration.ZERO);
        long start = events.stream().filter(e -> e.get("type").asString().equals("user_prompt")
                || e.get("type").asString().equals("wakeup")).mapToLong(e -> e.get("seq").asLong()).max().orElse(0);
        return agentText(events, start);
    }

    private static String agentText(List<JsonNode> events, long after) {
        StringBuilder text = new StringBuilder();
        for (JsonNode e : events) {
            if (e.get("seq").asLong() > after && e.get("type").asString().equals("update")
                    && e.get("data").get("sessionUpdate").asString().equals("agent_message_chunk")) {
                text.append(e.get("data").get("content").get("text").asString());
            }
            if (e.get("seq").asLong() > after && e.get("type").asString().equals("turn_end")) {
                break;
            }
        }
        return text.toString();
    }

    /**
     * The session's events from the start, read from its stream until one matches {@code until}, within 30 seconds;
     * with a zero {@code wait}, those the stream has now.
     */
    private List<JsonNode> events(String id, Predicate<JsonNode> until) throws Exception {
        List<JsonNode> events = events(id, until, Duration.ofSeconds(30));
        if (events.isEmpty() || !until.test(events.getLast())) {
            throw new AssertionError("The awaited event did not come; events: " + events);
        }
        return events;
    }

    private List<JsonNode> events(String id, Predicate<JsonNode> until, Duration wait) throws Exception {
        long last = session(id).get("lastSeq").asLong();
        HttpResponse<InputStream> response = http.send(HttpRequest
            .newBuilder(URI.create("https://localhost:" + port + "/api/sessions/" + id + "/events?after=0"))
            .header("Authorization", "Bearer " + alice)
            .build(), HttpResponse.BodyHandlers.ofInputStream());
        List<JsonNode> events = new ArrayList<>();
        CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    if (!line.startsWith("data: ")) {
                        continue;
                    }
                    JsonNode event = JSON.readTree(line.substring("data: ".length()));
                    synchronized (events) {
                        events.add(event);
                    }
                    if (until.test(event) || (wait.isZero() && event.get("seq").asLong() >= last)) {
                        return;
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            reading.get(wait.isZero() ? 30 : wait.toSeconds(), TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            response.body().close();
        }
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    private JsonNode session(String id) throws Exception {
        return JSON.readTree(send("GET", "/sessions/" + id, null).body());
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/api" + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + alice);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json");
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}

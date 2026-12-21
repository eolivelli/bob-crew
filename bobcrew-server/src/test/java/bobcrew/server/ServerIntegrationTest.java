package bobcrew.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the real server over HTTPS on a random port, with the fake agent in real Docker containers, and
 * talks to it as a client would. Skipped when no Docker daemon is reachable.
 */
@ExtendWith(TestDocker.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ServerIntegrationTest {

    private static final String API_KEY = "test-api-key-that-must-never-leak";

    private static final String SECRET = "0123456789abcdef0123456789abcdef-test-secret";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Path directory;

    private static final TestTls tls;

    private static final Path revokedFile;

    static {
        try {
            directory = Files.createTempDirectory("bobcrew-test");
            tls = TestTls.generate(directory);
            Files.writeString(directory.resolve("jwt.secret"), SECRET + "\n");
            revokedFile = directory.resolve("revoked.txt");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static String instanceId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        instanceId = TestDocker.register(registry);
        registry.add("bobcrew.tls.certificate", () -> "file:" + tls.certificatePem);
        registry.add("bobcrew.tls.private-key", () -> "file:" + tls.privateKeyPem);
        registry.add("bobcrew.auth.jwt-secret-file", () -> directory.resolve("jwt.secret").toString());
        registry.add("bobcrew.auth.revoked-jti-file", revokedFile::toString);
        registry.add("bobcrew.max-sessions", () -> "3");
        registry.add("bobcrew.max-sessions-per-user", () -> "2");
        registry.add("bobcrew.admin-users", () -> "admin");
        // allowed, so that its absence is what gets it refused
        registry.add("bobcrew.docker.allowed-images", () -> "bobcrew/*,bobcrew-no-such-image:*");
        registry.add("bobcrew.permission-timeout", () -> "2s");
        registry.add("bobcrew.agent.api-key", () -> API_KEY);
        registry.add("bobcrew.max-upload-size", () -> "1MB");
        registry.add("bobcrew.docker.max-memory", () -> "1GB");
        registry.add("bobcrew.docker.max-cpus", () -> "2");
        registry.add("bobcrew.archive.max-per-user", () -> "1");
    }

    @LocalServerPort
    int port;

    @Autowired
    DockerRuntime docker;

    private final HttpClient http = HttpClient.newBuilder().sslContext(tls.clientContext).build();

    private final String alice = token("alice");

    /** Closes what the tests created, whoever created it. */
    private final String admin = token("admin");

    private final List<String> created = new ArrayList<>();

    @AfterEach
    void closeSessions() throws Exception {
        for (String id : created) {
            send("DELETE", "/sessions/" + id, null, admin);
        }
    }

    // ---- authentication ----------------------------------------------------

    @Test
    void acceptsAValidToken() throws Exception {
        HttpResponse<String> response = send("GET", "/me", null, alice);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).get("user").asString()).isEqualTo("alice");
    }

    @Test
    void rejectsMissingAndInvalidTokens() throws Exception {
        assertThat(send("GET", "/sessions", null, null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/sessions", null, "not-a-token").statusCode()).isEqualTo(401);

        String wrongKey = Tokens.issue("another-secret-another-secret-another!!".getBytes(StandardCharsets.UTF_8),
                "mallory", Duration.ofHours(1), Tokens.DEFAULT_ISSUER, Tokens.DEFAULT_AUDIENCE);
        assertThat(send("GET", "/sessions", null, wrongKey).statusCode()).isEqualTo(401);

        Instant now = Instant.now();
        assertThat(send("GET", "/sessions", null,
                sign(claims("alice", now.minusSeconds(3600)).build())).statusCode())
            .as("expired").isEqualTo(401);
        assertThat(send("GET", "/sessions", null,
                sign(claims("alice", now.plusSeconds(3600)).audience("something-else").build())).statusCode())
            .as("wrong audience").isEqualTo(401);
        assertThat(send("GET", "/sessions", null,
                sign(claims("alice", now.plusSeconds(3600)).issuer("someone-else").build())).statusCode())
            .as("wrong issuer").isEqualTo(401);
        assertThat(send("GET", "/sessions", null,
                sign(new JWTClaimsSet.Builder(claims("alice", now.plusSeconds(3600)).build())
                    .expirationTime(null).build())).statusCode())
            .as("no expiry").isEqualTo(401);
    }

    @Test
    void rejectsARevokedToken() throws Exception {
        String bob = token("bob");
        assertThat(send("GET", "/me", null, bob).statusCode()).isEqualTo(200);
        String payload = new String(Base64.getUrlDecoder().decode(bob.split("\\.")[1]), StandardCharsets.UTF_8);
        Files.writeString(revokedFile, "# revoked tokens\n" + JSON.readTree(payload).get("jti").asString() + "\n");
        try {
            assertThat(send("GET", "/me", null, bob).statusCode()).isEqualTo(401);
            assertThat(send("GET", "/me", null, alice).statusCode()).isEqualTo(200);
        } finally {
            Files.delete(revokedFile);
        }
    }

    // ---- sessions ----------------------------------------------------------

    @Test
    void streamsAPromptTurnAndReplaysIt() throws Exception {
        JsonNode session = createSession("First");
        String id = session.get("id").asString();
        assertThat(session.get("owner").asString()).isEqualTo("alice");
        assertThat(session.get("title").asString()).isEqualTo("First");
        assertThat(session.get("status").asString()).isEqualTo("IDLE");
        assertThat(session.get("image").asString()).isEqualTo(TestDocker.IMAGE);
        assertThat(session.get("containerId").asString()).hasSize(12);
        assertThat(session.get("modes")).hasSize(3);

        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"hello world\"}", alice).statusCode())
            .isEqualTo(202);
        List<JsonNode> events = events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);

        assertThat(types(events)).containsSubsequence("user_prompt", "status", "update", "turn_end", "status");
        JsonNode prompt = first(events, "user_prompt");
        assertThat(prompt.get("user").asString()).isEqualTo("alice");
        assertThat(prompt.get("data").get("text").asString()).isEqualTo("hello world");
        assertThat(agentText(events)).contains("hello world ", "[Environment: Running in a Bob Crew Docker container.");
        assertThat(first(events, "turn_end").get("data").get("stopReason").asString()).isEqualTo("end_turn");
        for (int i = 0; i < events.size(); i++) {
            assertThat(events.get(i).get("seq").asLong()).as("sequence numbers are contiguous").isEqualTo(i + 1L);
        }

        // a client that reconnects gets only what it has not seen
        long seen = first(events, "user_prompt").get("seq").asLong();
        List<JsonNode> replay = events(id, seen, event -> isStatus(event, "IDLE"));
        assertThat(replay.get(0).get("seq").asLong()).isEqualTo(seen + 1);
        assertThat(replay).hasSize(events.size() - (int) seen);

        // another user can neither see nor use it, until its owner shares it
        String carol = token("carol");
        assertThat(JSON.readTree(send("GET", "/sessions", null, carol).body())).isEmpty();
        assertThat(send("GET", "/sessions/" + id, null, carol).statusCode()).isEqualTo(404);
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"me too\"}", carol).statusCode())
            .isEqualTo(404);
        share(id, alice, "carol");
        assertThat(JSON.readTree(send("GET", "/sessions", null, carol).body()).get(0).get("id").asString())
            .isEqualTo(id);
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"me too\"}", carol).statusCode())
            .isEqualTo(202);
        List<JsonNode> second = events(id, events.size(), event -> isStatus(event, "IDLE"));
        JsonNode shared = first(second, "shared");
        assertThat(shared.get("user").asString()).isEqualTo("alice");
        assertThat(shared.get("data").get("users").get(0).asString()).isEqualTo("carol");
        assertThat(first(second, "user_prompt").get("user").asString()).isEqualTo("carol");

        // nothing a client can read contains the agent's API key
        String everything = events.toString() + second + send("GET", "/sessions", null, alice).body()
                + send("GET", "/sessions/" + id, null, alice).body();
        assertThat(everything).doesNotContain(API_KEY);
    }

    @Test
    void onlyTheOwnerOrAnAdminClosesOrSharesASession() throws Exception {
        String id = createSession("shared").get("id").asString();
        String carol = token("carol");
        String sharing = "/sessions/" + id + "/sharing";
        HttpResponse<String> response = send("PUT", sharing, "{\"users\":[\"carol\",\"alice\",\" bob \"]}", alice);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).get("sharedWith").toString()).isEqualTo("[\"bob\",\"carol\"]");

        response = send("DELETE", "/sessions/" + id, null, carol);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("Only the session's owner can close it");
        assertThat(send("PUT", sharing, "{\"users\":[\"carol\",\"mallory\"]}", carol).statusCode()).isEqualTo(403);
        assertThat(send("PUT", sharing, "{\"users\":[\"x\"]}", token("mallory")).statusCode()).isEqualTo(404);

        assertThat(send("PUT", sharing, "{}", alice).statusCode()).isEqualTo(400);
        assertThat(send("PUT", sharing, "{\"users\":[\"bad\\nname\"]}", alice).statusCode()).isEqualTo(400);
        assertThat(send("PUT", sharing, "{\"users\":[\"\"]}", alice).statusCode()).isEqualTo(400);
        assertThat(send("PUT", sharing, JSON.writeValueAsString(Map.of("users",
                java.util.stream.IntStream.range(0, 51).mapToObj(i -> "user" + i).toList())), alice).statusCode())
            .isEqualTo(400);

        // an admin sees every session, and may re-share and close it
        assertThat(JSON.readTree(send("GET", "/me", null, admin).body()).get("admin").asBoolean()).isTrue();
        assertThat(JSON.readTree(send("GET", "/me", null, alice).body()).get("admin").asBoolean()).isFalse();
        assertThat(JSON.readTree(send("GET", "/sessions", null, admin).body()).get(0).get("id").asString())
            .isEqualTo(id);
        share(id, admin);
        assertThat(send("GET", "/sessions/" + id, null, carol).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", "/sessions/" + id, null, admin).statusCode()).isEqualTo(204);
        created.remove(id);
    }

    @Test
    void withdrawingASharingEndsThatUsersEventStream() throws Exception {
        String id = createSession(null).get("id").asString();
        String carol = token("carol");
        share(id, alice, "carol");
        HttpResponse<java.util.stream.Stream<String>> stream = http.send(request("/sessions/" + id + "/events", carol)
            .build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        CompletableFuture<List<String>> lines = CompletableFuture.supplyAsync(() -> stream.body().toList());
        // carol's stream is live: her own prompt shows up in it
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"still here\"}", carol);
        events(id, 0, event -> "turn_end".equals(event.get("type").asString()));

        share(id, alice);
        List<String> received = lines.get(10, TimeUnit.SECONDS);
        assertThat(String.join("\n", received)).contains("still here")
            .as("nothing after the withdrawal, its own event included").doesNotContain("\"users\":[]");
        assertThat(send("GET", "/sessions/" + id + "/events", null, carol).statusCode()).isEqualTo(404);
    }

    @Test
    void aUserAnswersAPermissionRequest() throws Exception {
        String id = createSession(null).get("id").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"use a tool\"}", alice);
        List<JsonNode> asked = events(id, 0, event -> event.get("type").asString().equals("permission_request"));
        JsonNode request = asked.get(asked.size() - 1).get("data");
        String toolCallId = request.get("toolCallId").asString();
        assertThat(request.get("options")).hasSize(3);
        assertThat(request.get("toolCall").get("title").asString()).contains("echo hello");

        // real agents' ids contain characters that cannot sit in a path segment
        assertThat(toolCallId).contains("/");
        String path = "/sessions/" + id + "/permissions";
        String body = "{\"toolCallId\":\"" + toolCallId + "\",\"optionId\":\"%s\"}";
        assertThat(send("POST", path, body.formatted("not-offered"), alice).statusCode()).isEqualTo(400);
        assertThat(send("POST", path, body.formatted("allow"), token("dave")).statusCode())
            .as("not shared with dave").isEqualTo(404);
        share(id, alice, "dave");
        assertThat(send("POST", path, body.formatted("allow"), token("dave")).statusCode()).isEqualTo(204);
        assertThat(send("POST", path, body.formatted("allow"), alice).statusCode()).as("already answered")
            .isIn(404, 409);

        List<JsonNode> rest = events(id, asked.size(), event -> isStatus(event, "IDLE"));
        JsonNode resolved = first(rest, "permission_resolved");
        assertThat(resolved.get("user").asString()).isEqualTo("dave");
        assertThat(resolved.get("data").get("optionId").asString()).isEqualTo("allow");
        assertThat(resolved.get("data").get("timedOut").asBoolean()).isFalse();
        assertThat(rest.stream().anyMatch(event -> "tool_call_update".equals(updateKind(event))
                && "completed".equals(event.get("data").path("status").asString("")))).isTrue();
        assertThat(agentText(rest)).contains("Tool ran with option allow");
    }

    @Test
    void anUnansweredPermissionRequestIsRejected() throws Exception {
        String id = createSession(null).get("id").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"use a tool\"}", alice);
        List<JsonNode> events = events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);
        JsonNode resolved = first(events, "permission_resolved");
        assertThat(resolved.get("data").get("timedOut").asBoolean()).isTrue();
        assertThat(resolved.get("data").get("optionId").asString()).isEqualTo("reject");
        assertThat(resolved.has("user")).isFalse();
        assertThat(agentText(events)).contains("Tool rejected");
    }

    @Test
    void aRunningTurnCanBeCancelledAndRefusesASecondPrompt() throws Exception {
        String id = createSession(null).get("id").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"be slow\"}", alice);
        List<JsonNode> started = events(id, 0, event -> "agent_message_chunk".equals(updateKind(event)));
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"again\"}", alice).statusCode())
            .isEqualTo(409);
        assertThat(send("POST", "/sessions/" + id + "/cancel", null, alice).statusCode()).isEqualTo(202);
        List<JsonNode> rest = events(id, started.size(), event -> isStatus(event, "IDLE"));
        assertThat(first(rest, "turn_end").get("data").get("stopReason").asString()).isEqualTo("cancelled");
    }

    @Test
    void workGoingOnAfterTheTurnEndedCanBeCancelled() throws Exception {
        String id = createSession(null).get("id").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"work in the background\"}", alice);
        List<JsonNode> ended = events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);
        assertThat(first(ended, "turn_end").get("data").get("stopReason").asString()).isEqualTo("end_turn");
        long afterTurn = ended.getLast().get("seq").asLong();
        List<JsonNode> ticking = events(id, afterTurn, event -> agentText(List.of(event)).contains("background tick"));
        assertThat(send("POST", "/sessions/" + id + "/cancel", null, alice).statusCode()).isEqualTo(202);
        List<JsonNode> rest = events(id, ticking.getLast().get("seq").asLong(),
            event -> agentText(List.of(event)).contains("background work stopped"));
        assertThat(agentText(rest)).contains("background work stopped");
    }

    @Test
    void passesOnPlansModeChangesAndUnknownUpdates() throws Exception {
        String id = createSession(null).get("id").asString();
        HttpResponse<String> mode = send("POST", "/sessions/" + id + "/mode", "{\"modeId\":\"plan\"}", alice);
        assertThat(mode.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(mode.body()).get("currentMode").asString()).isEqualTo("plan");
        assertThat(send("POST", "/sessions/" + id + "/mode", "{\"modeId\":\"nope\"}", alice).statusCode())
            .isEqualTo(400);

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"make a plan with something unknown\"}", alice);
        List<JsonNode> events = events(id, 0, event -> event.get("type").asString().equals("turn_end"));
        List<String> kinds = events.stream().map(ServerIntegrationTest::updateKind).toList();
        assertThat(kinds).contains("current_mode_update", "plan", "fake_future_update", "agent_thought_chunk");
        JsonNode plan = events.stream().filter(event -> "plan".equals(updateKind(event))).findFirst().orElseThrow();
        assertThat(plan.get("data").get("entries")).hasSize(3);
    }

    @Test
    void reportsAnAgentThatDies() throws Exception {
        String id = createSession(null).get("id").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"crash now\"}", alice);
        List<JsonNode> events = events(id, 0, event -> isStatus(event, "FAILED"));
        assertThat(types(events)).contains("error");
        assertThat(JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("status").asString())
            .isEqualTo("FAILED");
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"hello?\"}", alice).statusCode())
            .isEqualTo(409);
    }

    @Test
    void closingASessionEndsItsStream() throws Exception {
        String id = createSession(null).get("id").asString();
        CompletableFuture<List<String>> stream = CompletableFuture.supplyAsync(() -> rawStream(id));
        Thread.sleep(300);
        assertThat(send("DELETE", "/sessions/" + id, null, alice).statusCode()).isEqualTo(204);
        created.remove(id);
        List<String> lines = stream.get(10, TimeUnit.SECONDS);
        assertThat(lines).contains("event: end");
        assertThat(send("GET", "/sessions/" + id, null, alice).statusCode()).isEqualTo(404);
        assertThat(send("GET", "/sessions/" + id + "/events", null, alice).statusCode()).isEqualTo(404);
    }

    @Test
    void closingASessionRemovesItsContainer() throws Exception {
        String container = createSession(null).get("containerId").asString();
        assertThat(TestDocker.client().inspectContainerCmd(container).exec().getState().getRunning()).isTrue();
        send("DELETE", "/sessions/" + created.remove(0), null, alice);
        try {
            TestDocker.client().inspectContainerCmd(container).exec();
            fail("the container is still there");
        } catch (NotFoundException e) {
            // removed
        }
    }

    // ---- containers --------------------------------------------------------

    @Test
    void runsTheAgentInAnIsolatedContainer() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("env", Map.of("TEST_MARKER", "marker-value"));
        body.put("secrets", Map.of("GH_TOKEN", "a-token"));
        JsonNode session = create(body);
        String id = session.get("id").asString();
        assertThat(session.toString()).as("env and secret values are not echoed").doesNotContain("marker-value")
            .doesNotContain("a-token");
        assertThat(session.get("secrets").toString()).isEqualTo("[\"GH_TOKEN\"]");

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"whoami showenv TEST_MARKER\"}", alice);
        List<JsonNode> turn = events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);
        String text = agentText(turn);
        assertThat(text).contains("uid=1000", "cwd=/opt/workspace", "env TEST_MARKER=marker-value")
            .as("the first prompt tells the agent where its secrets are")
            .contains("as files in /run/bobcrew/secrets: GH_TOKEN.").doesNotContain("a-token");

        // a secret is a file the session's user alone can read, not a variable
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"showenv GH_TOKEN\"}", alice);
        assertThat(agentText(events(id, turn.size(), event -> isStatus(event, "IDLE"))))
            .contains("env GH_TOKEN is unset");
        String containerId = session.get("containerId").asString();
        assertThat(execOutput(containerId, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("a-token");
        assertThat(execOutput(containerId, "stat", "-c", "%a %u %F", "/run/bobcrew/secrets/GH_TOKEN",
                "/run/bobcrew/secrets"))
            .isEqualTo("400 1000 regular file\n700 1000 directory\n");
        assertThat(execOutput(containerId, "sh", "-c", "grep ' /run/bobcrew/secrets ' /proc/mounts"))
            .startsWith("tmpfs /run/bobcrew/secrets tmpfs ");
        assertThat(execOutput(containerId, "cat", "/proc/1/environ")).doesNotContain("a-token");
        assertThat(execOutput(containerId, "git-credential-bobcrew", "get"))
            .isEqualTo("username=x-access-token\npassword=a-token\n");

        InspectContainerResponse container = TestDocker.client()
            .inspectContainerCmd(session.get("containerId").asString()).exec();
        assertThat(container.getConfig().getUser()).isEqualTo("1000:1000");
        assertThat(container.getConfig().getLabels()).containsEntry(DockerRuntime.LABEL_MANAGED, "true")
            .containsEntry(DockerRuntime.LABEL_INSTANCE, instanceId)
            .containsEntry(DockerRuntime.LABEL_SESSION, id)
            .containsEntry(DockerRuntime.LABEL_OWNER, "alice");
        assertThat(container.getMounts()).as("no host directories").isEmpty();
        assertThat(container.getHostConfig().getBinds()).isNullOrEmpty();
        assertThat(container.getHostConfig().getCapDrop()).contains(Capability.ALL);
        assertThat(container.getHostConfig().getSecurityOpts()).contains("no-new-privileges");
        assertThat(container.getHostConfig().getInit()).isTrue();
        assertThat(container.getHostConfig().getMemory()).isEqualTo(512L * 1024 * 1024);
        assertThat(container.getHostConfig().getPidsLimit()).as("the default process limit").isEqualTo(4096L);
        assertThat(container.getHostConfig().getNetworkMode()).isEqualTo(DockerRuntime.DEFAULT_NETWORK);
        assertThat(TestDocker.client().inspectNetworkCmd().withNetworkId(DockerRuntime.DEFAULT_NETWORK).exec()
            .getOptions()).as("sessions cannot reach one another").containsEntry(DockerRuntime.ICC_OPTION, "false");

        // the environment is the image's plus what the server and the client put there, nothing from this host
        List<String> imageEnv = List.of(TestDocker.client().inspectImageCmd(TestDocker.IMAGE).exec()
            .getConfig().getEnv());
        List<String> extra = new ArrayList<>(List.of(container.getConfig().getEnv()));
        extra.removeAll(imageEnv);
        assertThat(extra.stream().map(entry -> entry.substring(0, entry.indexOf('='))))
            .containsExactlyInAnyOrder("TEST_MARKER", "BOB_API_KEY", "BOBSHELL_API_KEY", "BOBCREW_SESSION_ID",
                    "BOBCREW_SECRETS_DIR", "BOBCREW_WAKEUP_DIR", "BOBCREW_WAKEUP_MIN_INTERVAL",
                    "BOBCREW_WAKEUP_MAX_DURATION");
        assertThat(String.join(" ", container.getConfig().getEnv())).as("docker inspect shows no secret")
            .doesNotContain("a-token");
        assertThat(container.getHostConfig().getTmpFs()).containsKey(DockerRuntime.SECRETS_DIR)
            .containsKey(DockerRuntime.WAKEUPS_DIR);
    }

    @Test
    void aClosedSessionIsArchivedForItsUsersToReadLater() throws Exception {
        JsonNode session = createSession("to keep");
        String id = session.get("id").asString();
        assertThat(ask(id, "hello archive")).contains("hello archive");
        assertThat(send("PUT", "/sessions/" + id + "/sharing", "{\"users\":[\"bob\"]}", alice).statusCode())
            .isEqualTo(200);
        String bob = token("bob");
        String carol = token("carol");
        assertThat(send("DELETE", "/sessions/" + id + "?archive=true", null, bob).statusCode())
            .as("only those who may close it archive it").isEqualTo(403);

        assertThat(send("DELETE", "/sessions/" + id + "?archive=true", null, alice).statusCode()).isEqualTo(204);
        assertThat(send("GET", "/sessions/" + id, null, alice).statusCode()).as("closed").isEqualTo(404);

        JsonNode listed = JSON.readTree(send("GET", "/archives", null, alice).body());
        assertThat(listed).hasSize(1);
        JsonNode archived = listed.get(0);
        assertThat(archived.get("id").asString()).isEqualTo(id);
        assertThat(archived.get("title").asString()).isEqualTo("to keep");
        assertThat(archived.get("owner").asString()).isEqualTo("alice");
        assertThat(archived.get("archivedBy").asString()).isEqualTo("alice");
        assertThat(archived.get("status").asString()).isEqualTo("CLOSED");
        assertThat(JSON.readTree(send("GET", "/archives/" + id, null, alice).body())).isEqualTo(archived);

        HttpResponse<String> events = send("GET", "/archives/" + id + "/events", null, alice);
        assertThat(events.statusCode()).isEqualTo(200);
        assertThat(events.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        JsonNode parsed = JSON.readTree(events.body());
        assertThat(parsed.size()).isEqualTo(archived.get("eventCount").asInt());
        assertThat(parsed.get(0).get("seq").asLong()).as("from the start").isEqualTo(1);
        assertThat(events.body()).contains("\"user_prompt\"").contains("hello archive")
            .as("up to the end").contains("\"status\":\"CLOSED\"");

        // users it was shared with read it; nobody else learns it exists
        assertThat(JSON.readTree(send("GET", "/archives", null, bob).body())).hasSize(1);
        assertThat(send("GET", "/archives/" + id + "/events", null, bob).statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(send("GET", "/archives", null, carol).body())).isEmpty();
        for (String path : List.of("/archives/" + id, "/archives/" + id + "/events")) {
            assertThat(send("GET", path, null, carol).statusCode()).as(path).isEqualTo(404);
        }
        assertThat(send("DELETE", "/archives/" + id, null, carol).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", "/archives/" + id, null, bob).statusCode()).as("only the owner or an admin")
            .isEqualTo(403);
        for (String bad : List.of("not-a-session", id.toUpperCase(), "..x")) {
            assertThat(send("GET", "/archives/" + bad, null, alice).statusCode()).as(bad).isEqualTo(404);
        }

        // on disk, the server's user's alone, and without the API key
        Path directory = TestDocker.ARCHIVES.resolve(instanceId).resolve(id);
        assertThat(Files.getPosixFilePermissions(directory))
            .isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        for (String file : List.of("info.json", "events.json")) {
            assertThat(Files.getPosixFilePermissions(directory.resolve(file))).as(file)
                .isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.readString(directory.resolve(file))).as(file).doesNotContain(API_KEY);
        }

        // this server keeps one per user: a second one is refused, and its session stays open
        String second = createSession("second").get("id").asString();
        HttpResponse<String> full = send("DELETE", "/sessions/" + second + "?archive=true", null, alice);
        assertThat(full.statusCode()).isEqualTo(409);
        assertThat(full.body()).contains("delete some first");
        assertThat(send("GET", "/sessions/" + second, null, alice).statusCode()).isEqualTo(200);

        // the owner deletes it, and the files go
        assertThat(send("DELETE", "/archives/" + id, null, alice).statusCode()).isEqualTo(204);
        assertThat(send("GET", "/archives/" + id, null, alice).statusCode()).isEqualTo(404);
        assertThat(directory).doesNotExist();

        // closing without archiving keeps nothing
        assertThat(send("DELETE", "/sessions/" + second, null, alice).statusCode()).isEqualTo(204);
        assertThat(JSON.readTree(send("GET", "/archives", null, alice).body())).isEmpty();
    }

    @Test
    void aSessionWhoseAgentCrashedIsRestartedAndGoesOn() throws Exception {
        JsonNode session = create(new LinkedHashMap<>(Map.of("title", "crashy",
                "secrets", Map.of("GH_TOKEN", "first-token"))));
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();
        String restart = "/sessions/" + id + "/restart";
        String secrets = JSON.writeValueAsString(Map.of("secrets", Map.of("GH_TOKEN", "second-token")));
        assertThat(ask(id, "remember the lighthouse")).contains("remember the lighthouse");
        assertThat(send("POST", restart, secrets, alice).statusCode()).as("not failed").isEqualTo(409);

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"crash\"}", alice);
        awaitStatus(id, "FAILED");
        share(id, alice, "bob");
        assertThat(send("POST", restart, secrets, token("bob")).statusCode()).as("shared, not managed").isEqualTo(403);
        assertThat(send("POST", restart, secrets, token("carol")).statusCode()).isEqualTo(404);
        assertThat(send("POST", restart, JSON.writeValueAsString(Map.of("secrets", Map.of("OTHER", "x"))), alice)
            .statusCode()).as("secrets can be given again, not added").isEqualTo(400);

        HttpResponse<String> restarted = send("POST", restart, secrets, alice);
        assertThat(restarted.statusCode()).as(restarted.body()).isEqualTo(200);
        JsonNode info = JSON.readTree(restarted.body());
        assertThat(info.get("status").asString()).isEqualTo("IDLE");
        assertThat(info.get("containerId").asString()).as("the same container").isEqualTo(container);
        assertThat(restarted.body()).doesNotContain("second-token");

        String text = ask(id, "recall");
        assertThat(text).as("the conversation went on").contains("remember the lighthouse | crash")
            .as("and the agent is told what happened").contains("stopped unexpectedly and has been started again");
        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("second-token");
        String events = eventsText(id);
        assertThat(events).contains("\"type\":\"resumed\"").contains("\"from\":\"crash\"")
            .doesNotContain("could not resume");

        // an agent that lost its task starts over, and says so
        ask(id, "forget");
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"crash\"}", alice);
        awaitStatus(id, "FAILED");
        assertThat(send("POST", restart, null, alice).statusCode()).isEqualTo(200);
        assertThat(eventsText(id)).contains("could not resume its conversation");
        assertThat(ask(id, "recall")).contains("remembered:  ").doesNotContain("lighthouse");
    }

    @Test
    void theAgentsOwnExportHasEveryTaskOfTheSessionAndStaysWithItsArchive() throws Exception {
        String id = createSession("for a bug report").get("id").asString();
        ask(id, "the first task");
        // a clear starts another task of the agent's; the export has both, oldest first
        assertThat(send("POST", "/sessions/" + id + "/clear", "{\"wipeWorkspace\": false}", alice).statusCode())
            .isEqualTo(200);
        ask(id, "the second task");
        HttpResponse<String> exported = send("GET", "/sessions/" + id + "/agent-export", null, alice);
        assertThat(exported.statusCode()).as(exported.body()).isEqualTo(200);
        JsonNode export = JSON.readTree(exported.body());
        assertThat(export.get("version").asInt()).isEqualTo(1);
        assertThat(export.get("tasks")).hasSize(2);
        assertThat(export.get("tasks").get(0).get("prompts").toString()).contains("the first task");
        assertThat(export.get("tasks").get(1).get("prompts").toString()).contains("the second task")
            .doesNotContain("the first task");
        assertThat(send("GET", "/sessions/" + id + "/agent-export", null, token("carol")).statusCode()).isEqualTo(404);

        // an archive keeps the export of the task it had then
        assertThat(send("DELETE", "/sessions/" + id + "?archive=true", null, alice).statusCode()).isEqualTo(204);
        HttpResponse<String> archived = send("GET", "/archives/" + id + "/agent-export", null, alice);
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(200);
        assertThat(JSON.readTree(archived.body()).get("tasks").get(0).get("prompts").toString())
            .contains("the second task");
        assertThat(send("GET", "/archives/" + id + "/agent-export", null, token("carol")).statusCode()).isEqualTo(404);
        send("DELETE", "/archives/" + id, null, alice);
    }

    @Test
    void anArchivedSessionIsResumedWhereItStopped() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "to go on");
        body.put("secrets", Map.of("GH_TOKEN", "first-token"));
        body.put("repository", Map.of("url", TestDocker.SAMPLE_REPOSITORY, "branch", "feature"));
        body.put("maxCost", 7.5);
        body.put("apiKey", "the-old-expired-key");
        JsonNode session = create(body);
        String id = session.get("id").asString();
        assertThat(ask(id, "remember the harbour")).contains("remember the harbour");
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        assertThat(send("DELETE", "/sessions/" + id + "?archive=true", null, alice).statusCode()).isEqualTo(204);
        assertThat(JSON.readTree(send("GET", "/archives/" + id, null, alice).body()).get("resumable").asBoolean())
            .isTrue();

        String resume = "/archives/" + id + "/resume";
        String secrets = JSON.writeValueAsString(Map.of("secrets", Map.of("GH_TOKEN", "second-token"),
                "apiKey", "the-new-key"));
        assertThat(send("POST", resume, secrets, token("carol")).statusCode()).isEqualTo(404);
        assertThat(send("POST", resume, JSON.writeValueAsString(Map.of("secrets", Map.of("OTHER", "x"))), alice)
            .statusCode()).isEqualTo(400);
        // alice may have two sessions open: with two, it waits, and the archive stays
        createSession("one");
        String two = createSession("two").get("id").asString();
        assertThat(send("POST", resume, secrets, alice).statusCode()).isEqualTo(429);
        assertThat(send("GET", "/archives/" + id, null, alice).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/sessions/" + two, null, alice).statusCode()).isEqualTo(204);

        HttpResponse<String> resumed = send("POST", resume, secrets, alice);
        assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(201);
        JsonNode info = JSON.readTree(resumed.body());
        assertThat(info.get("id").asString()).as("the same session").isEqualTo(id);
        assertThat(info.get("status").asString()).isEqualTo("IDLE");
        assertThat(info.get("title").asString()).isEqualTo("to go on");
        assertThat(info.get("secrets").toString()).isEqualTo("[\"GH_TOKEN\"]");
        assertThat(info.get("agentSettings").get("maxCost").asDouble()).as("its cost limit too").isEqualTo(7.5);
        assertThat(send("GET", "/archives/" + id, null, alice).statusCode()).as("back to live").isEqualTo(404);
        assertThat(execOutput(info.get("containerId").asString(), "cat", "/run/bobcrew/secrets/GH_TOKEN"))
            .isEqualTo("second-token");
        assertThat(ask(id, "showenv BOB_API_KEY")).as("the key given now").contains("env BOB_API_KEY=the-new-key");

        String text = ask(id, "recall");
        assertThat(text).contains("remembered:").contains("remember the harbour")
            .contains("has now been resumed, in a new container")
            .contains("cloned again at /opt/workspace/sample");
        JsonNode events = JSON.readTree("[" + String.join(",", eventLines(id)) + "]");
        assertThat(events.get(0).get("seq").asLong()).as("the transcript from the start").isEqualTo(1);
        for (int i = 1; i < events.size(); i++) {
            assertThat(events.get(i).get("seq").asLong()).as("contiguous").isEqualTo(events.get(i - 1).get("seq").asLong() + 1);
        }
        assertThat(events.get((int) before).get("seq").asLong()).isGreaterThan(before);
        assertThat(events.toString()).contains("\"from\":\"archive\"").contains("remember the harbour")
            .doesNotContain("could not resume");
    }

    /** Polls until the session has the status. */
    private void awaitStatus(String id, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).path("status").asString("")
                .equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("The session did not become " + status);
    }

    /** The session's events as the stream sends them, up to its last one now. */
    private List<String> eventLines(String id) throws Exception {
        long last = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        List<String> lines = new ArrayList<>();
        for (JsonNode event : events(id, 0, event -> event.get("seq").asLong() >= last)) {
            lines.add(event.toString());
        }
        return lines;
    }

    private String eventsText(String id) throws Exception {
        return String.join("\n", eventLines(id));
    }

    @Test
    void aSessionRunsWithItsOwnApiKey() throws Exception {
        String ownKey = "alices-own-key-that-must-never-leak";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("apiKey", ownKey);
        body.put("secrets", Map.of("GH_TOKEN", "a-token"));
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(body), alice);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).doesNotContain(ownKey).doesNotContain(API_KEY);
        JsonNode session = JSON.readTree(response.body());
        String id = session.get("id").asString();
        created.add(id);
        assertThat(session.get("ownApiKey").asBoolean()).isTrue();
        assertThat(session.get("secrets")).as("not one of the secret files").hasSize(1);

        // the agent has it where Bob reads it, in place of the server's
        for (String name : List.of("BOB_API_KEY", "BOBSHELL_API_KEY")) {
            assertThat(ask(id, "showenv " + name)).contains("env " + name + "=" + ownKey);
        }
        String containerId = session.get("containerId").asString();
        assertThat(execOutput(containerId, "ls", "/run/bobcrew/secrets").strip()).isEqualTo("GH_TOKEN");

        // it cannot be replaced like a secret, and nothing the server answers shows it
        HttpResponse<String> refresh = send("PUT", "/sessions/" + id + "/secrets",
                JSON.writeValueAsString(Map.of("secrets", Map.of("BOB_API_KEY", "another"))), alice);
        assertThat(refresh.statusCode()).isEqualTo(400);
        assertThat(send("GET", "/sessions/" + id, null, alice).body()).doesNotContain(ownKey);

        // a session without one still gets the server's
        JsonNode plain = createSession("plain");
        assertThat(plain.get("ownApiKey").asBoolean()).isFalse();
        assertThat(ask(plain.get("id").asString(), "showenv BOB_API_KEY")).contains("env BOB_API_KEY=" + API_KEY);
    }

    /** Prompts the agent of an idle session and returns what it said in that turn. */
    private String ask(String id, String text) throws Exception {
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        assertThat(send("POST", "/sessions/" + id + "/prompt", JSON.writeValueAsString(Map.of("text", text)), alice)
            .statusCode()).isEqualTo(202);
        return agentText(events(id, before, event -> isStatus(event, "IDLE")));
    }

    @Test
    void theOwnerReplacesTheSecretsOfARunningSession() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("secrets", Map.of("GH_TOKEN", "old-token", "GIT_USER_NAME", "Ada"));
        JsonNode session = create(body);
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();
        String gitName = "git config --file /home/bob/.gitconfig user.name";
        assertThat(execOutput(container, "sh", "-c", gitName).strip()).isEqualTo("Ada");
        // the agent is the same user: it can put a link where a write used to go through
        execOutput(container, "ln", "-s", "/opt/workspace/leak", "/run/bobcrew/secrets/GH_TOKEN.tmp");

        String secrets = "/sessions/" + id + "/secrets";
        HttpResponse<String> response = send("PUT", secrets,
                "{\"secrets\":{\"GH_TOKEN\":\"new-token\",\"GIT_USER_NAME\":\"Grace\"}}", alice);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).as("values are not echoed").doesNotContain("new-token").doesNotContain("Grace");
        assertThat(JSON.readTree(response.body()).get("secrets").toString())
            .isEqualTo("[\"GH_TOKEN\",\"GIT_USER_NAME\"]");

        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("new-token");
        assertThat(execOutput(container, "stat", "-c", "%a %u %F", "/run/bobcrew/secrets/GH_TOKEN"))
            .isEqualTo("400 1000 regular file\n");
        assertThat(execOutput(container, "git-credential-bobcrew", "get"))
            .as("git uses the new token at once").isEqualTo("username=x-access-token\npassword=new-token\n");
        assertThat(execOutput(container, "sh", "-c", gitName).strip())
            .as("the image's setup ran again with the new values").isEqualTo("Grace");
        assertThat(exists(container, "/opt/workspace/leak")).as("nothing went through the agent's link").isFalse();
        assertThat(execOutput(container, "ls", "-A", "/run/bobcrew/secrets").lines().sorted().toList())
            .as("no temporary file is left").containsExactly(".ready", "GH_TOKEN", "GH_TOKEN.tmp", "GIT_USER_NAME");

        List<JsonNode> events = events(id, 0, event -> event.get("type").asString().equals("secrets_refreshed"));
        JsonNode refreshed = first(events, "secrets_refreshed");
        assertThat(refreshed.get("user").asString()).isEqualTo("alice");
        assertThat(refreshed.get("data").get("names").toString()).isEqualTo("[\"GH_TOKEN\",\"GIT_USER_NAME\"]");
        assertThat(events.toString()).doesNotContain("new-token").doesNotContain("Grace");

        // one secret alone, and a link the agent left at the target: replaced, not followed
        execOutput(container, "sh", "-c", "cd /run/bobcrew/secrets && rm -f GH_TOKEN && ln -s /opt/workspace/leak GH_TOKEN");
        assertThat(send("PUT", secrets, "{\"secrets\":{\"GH_TOKEN\":\"third-token\"}}", alice).statusCode())
            .isEqualTo(200);
        assertThat(execOutput(container, "stat", "-c", "%F", "/run/bobcrew/secrets/GH_TOKEN"))
            .isEqualTo("regular file\n");
        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("third-token");
        assertThat(exists(container, "/opt/workspace/leak")).isFalse();
        assertThat(execOutput(container, "sh", "-c", gitName).strip()).as("the others stay").isEqualTo("Grace");

        // only the secrets the session has, and only well-formed ones
        response = send("PUT", secrets, "{\"secrets\":{\"GH_TOKEN\":\"x\",\"JIRA_TOKEN\":\"y\"}}", alice);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("not created with JIRA_TOKEN").doesNotContain("\"y\"");
        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).as("nothing changed")
            .isEqualTo("third-token");
        assertThat(send("PUT", secrets, "{}", alice).statusCode()).isEqualTo(400);
        assertThat(send("PUT", secrets, "{\"secrets\":{}}", alice).statusCode()).isEqualTo(400);
        assertThat(send("PUT", secrets, "{\"secrets\":{\"../x\":\"y\"}}", alice).statusCode()).isEqualTo(400);

        // the owner or an admin, nobody else: the session then acts with the caller's credentials
        String carol = token("carol");
        share(id, alice, "carol");
        response = send("PUT", secrets, "{\"secrets\":{\"GH_TOKEN\":\"carols\"}}", carol);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("Only the session's owner can refresh its secrets");
        assertThat(send("PUT", secrets, "{\"secrets\":{\"GH_TOKEN\":\"x\"}}", token("mallory")).statusCode())
            .isEqualTo(404);
        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("third-token");
        assertThat(send("PUT", secrets, "{\"secrets\":{\"GH_TOKEN\":\"admins\"}}", admin).statusCode())
            .isEqualTo(200);
        assertThat(execOutput(container, "cat", "/run/bobcrew/secrets/GH_TOKEN")).isEqualTo("admins");
    }

    @Test
    void writesUserProfileFilesIntoHomeDirectory() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        String settingsXml = "<settings><servers><server><id>central</id></server></servers></settings>";
        String customScript = "#!/bin/sh\necho custom-script\n";
        body.put("userProfile", List.of(
                Map.of("path", ".m2/settings.xml", "contentBase64",
                        Base64.getEncoder().encodeToString(settingsXml.getBytes(StandardCharsets.UTF_8)),
                        "executable", false),
                Map.of("path", "bin/tool.sh", "contentBase64",
                        Base64.getEncoder().encodeToString(customScript.getBytes(StandardCharsets.UTF_8)),
                        "executable", true)));

        JsonNode session = create(body);
        String containerId = session.get("containerId").asString();

        assertThat(execOutput(containerId, "cat", "/home/bob/.m2/settings.xml")).isEqualTo(settingsXml);
        assertThat(execOutput(containerId, "stat", "-c", "%a %u %F", "/home/bob/.m2/settings.xml",
                "/home/bob/.m2"))
            .isEqualTo("600 1000 regular file\n700 1000 directory\n");

        assertThat(execOutput(containerId, "cat", "/home/bob/bin/tool.sh")).isEqualTo(customScript);
        assertThat(execOutput(containerId, "stat", "-c", "%a %u %F", "/home/bob/bin/tool.sh",
                "/home/bob/bin"))
            .isEqualTo("700 1000 regular file\n700 1000 directory\n");
    }

    @Test
    void refusesCapabilitiesUnlessTheServerAllowsThem() throws Exception {
        JsonNode me = JSON.readTree(send("GET", "/me", null, alice).body());
        assertThat(me.get("capabilities")).isEmpty();
        assertThat(me.get("maxMemoryBytes").asLong()).isEqualTo(1024L * 1024 * 1024);
        assertThat(me.get("maxCpus").asDouble()).isEqualTo(2.0);
        HttpResponse<String> response = send("POST", "/sessions", "{\"capabilities\":[\"docker\"]}", alice);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("may not use the docker capability");
        assertThat(createStatus(Map.of("capabilities", List.of("root")))).isEqualTo(400);
        assertThat(TestDocker.client().listContainersCmd().withShowAll(true)
            .withLabelFilter(Map.of(DockerRuntime.LABEL_INSTANCE, instanceId)).exec()).isEmpty();
    }

    @Test
    void mountsNoHostDirectoryUnlessTheServerAllowsIt() throws Exception {
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(
                Map.of("inputs", List.of(Map.of("name", "data", "source", directory.toString())))), alice);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("mounts no host directories");
        assertThat(createSession(null).get("inputs")).isEmpty();
    }

    @Test
    void appliesTheResourcesASessionAsksForWithinTheServersCaps() throws Exception {
        JsonNode session = create(Map.of("resources", Map.of("memory", "256MB", "cpus", 0.5)));
        assertThat(session.get("resources").get("memoryBytes").asLong()).isEqualTo(256L * 1024 * 1024);
        assertThat(session.get("resources").get("cpus").asDouble()).isEqualTo(0.5);
        InspectContainerResponse container = TestDocker.client()
            .inspectContainerCmd(session.get("containerId").asString()).exec();
        assertThat(container.getHostConfig().getMemory()).isEqualTo(256L * 1024 * 1024);
        assertThat(container.getHostConfig().getNanoCPUs()).isEqualTo(500_000_000L);

        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("memory", "2GB"), Map.of("memory", "lots"),
                Map.of("memory", "1MB"), Map.of("cpus", 3), Map.of("cpus", 0), Map.of("cpus", -1))) {
            assertThat(createStatus(Map.of("resources", bad))).as(bad.toString()).isEqualTo(400);
        }
    }

    @Test
    void validatesImagesAndEnvironment() throws Exception {
        assertThat(createStatus(Map.of("image", "bobcrew-no-such-image:never"))).as("allowed, not present")
            .isEqualTo(400);
        assertThat(createStatus(Map.of("image", "bad image name"))).isEqualTo(400);
        // not on the server's list: refused before Docker is even asked
        HttpResponse<String> refused = send("POST", "/sessions",
                JSON.writeValueAsString(Map.of("image", "bobcrew-fake-agent:other")), alice);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("not allowed on this server");
        for (String name : List.of("BOB_API_KEY", "BOBSHELL_API_KEY", "PATH", "HOME", "BOBCREW_X", "LD_PRELOAD",
                "1BAD", "BAD-NAME", "")) {
            assertThat(createStatus(Map.of("env", Map.of(name, "x")))).as(name).isEqualTo(400);
        }
        assertThat(createStatus(Map.of("env", Map.of("BIG", "x".repeat(40_000))))).isEqualTo(400);
        for (String name : List.of("a/b", "..", ".ready", "1BAD", "")) {
            assertThat(createStatus(Map.of("secrets", Map.of(name, "x")))).as(name).isEqualTo(400);
        }
        assertThat(createStatus(Map.of("secrets", Map.of("BIG", "x".repeat(40_000))))).isEqualTo(400);
        // the API key is not a secret file, and must fit in an environment variable
        for (String name : List.of("BOB_API_KEY", "BOBSHELL_API_KEY")) {
            HttpResponse<String> notAFile = send("POST", "/sessions",
                    JSON.writeValueAsString(Map.of("secrets", Map.of(name, "x"))), alice);
            assertThat(notAFile.statusCode()).as(name).isEqualTo(400);
            assertThat(notAFile.body()).as(name).contains("apiKey");
        }
        assertThat(createStatus(Map.of("apiKey", "x".repeat(40_000)))).isEqualTo(400);
        assertThat(createStatus(Map.of("apiKey", "two\nlines"))).isEqualTo(400);
        assertThat(JSON.readTree(send("GET", "/sessions", null, alice).body())).isEmpty();
        assertThat(TestDocker.client().listContainersCmd().withShowAll(true)
            .withLabelFilter(Map.of(DockerRuntime.LABEL_INSTANCE, instanceId)).exec())
            .as("refused sessions leave no container").isEmpty();
    }

    @Test
    void reportsContainerMetrics() throws Exception {
        String id = createSession(null).get("id").asString();
        HttpResponse<String> response = send("GET", "/sessions/" + id + "/metrics", null, alice);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode metrics = JSON.readTree(response.body());
        assertThat(metrics.get("state").asString()).isEqualTo("running");
        assertThat(metrics.get("image").asString()).isEqualTo(TestDocker.IMAGE);
        assertThat(metrics.get("memoryUsageBytes").asLong()).isPositive();
        assertThat(metrics.get("memoryLimitBytes").asLong()).isEqualTo(512L * 1024 * 1024);
        assertThat(metrics.get("pids").asLong()).isPositive();
        assertThat(metrics.get("cpuPercent").isNumber()).isTrue();
        assertThat(metrics.get("uptimeSeconds").asLong()).isGreaterThanOrEqualTo(0);
        assertThat(send("GET", "/sessions/no-such-session/metrics", null, alice).statusCode()).isEqualTo(404);
    }

    @Test
    void removesLeftoverContainersOfThisInstanceOnly() throws Exception {
        String mine = TestDocker.client().createContainerCmd(TestDocker.IMAGE)
            .withLabels(Map.of(DockerRuntime.LABEL_MANAGED, "true", DockerRuntime.LABEL_INSTANCE, instanceId))
            .withCmd("true")
            .exec().getId();
        String other = TestDocker.client().createContainerCmd(TestDocker.IMAGE)
            .withLabels(Map.of(DockerRuntime.LABEL_MANAGED, "true", DockerRuntime.LABEL_INSTANCE, instanceId + "-other"))
            .withCmd("true")
            .exec().getId();
        try {
            docker.removeOrphans();
            try {
                TestDocker.client().inspectContainerCmd(mine).exec();
                fail("the leftover container is still there");
            } catch (NotFoundException e) {
                // removed
            }
            assertThat(TestDocker.client().inspectContainerCmd(other).exec().getId()).isEqualTo(other);
        } finally {
            TestDocker.client().removeContainerCmd(other).withForce(true).exec();
        }
    }

    @Test
    void clearingStartsOverAndWipesTheWorkspaceButKeepsTheSession() throws Exception {
        JsonNode session = createSession(null);
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"writefile\"}", alice);
        List<JsonNode> before = events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);
        assertThat(exists(container, "/opt/workspace/out/hello.txt")).isTrue();

        share(id, alice, "carol");
        HttpResponse<String> cleared = send("POST", "/sessions/" + id + "/clear", null, token("carol"));
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
        JsonNode info = JSON.readTree(cleared.body());
        assertThat(info.get("id").asString()).isEqualTo(id);
        assertThat(info.get("status").asString()).isEqualTo("IDLE");
        assertThat(info.get("owner").asString()).isEqualTo("alice");
        assertThat(exists(container, "/opt/workspace/out")).isFalse();
        assertThat(exists(container, "/opt/workspace")).isTrue();

        // a client that connects now sees the start of the new conversation, not the old one
        List<JsonNode> after = events(id, 0, event -> isStatus(event, "IDLE"));
        assertThat(types(after)).containsExactly("cleared", "status");
        assertThat(after.get(0).get("user").asString()).isEqualTo("carol");
        assertThat(after.get(0).get("data").get("workspaceWiped").asBoolean()).isTrue();
        assertThat(after.get(0).get("seq").asLong()).isGreaterThan(before.get(before.size() - 1).get("seq").asLong());
        assertThat(JSON.readTree(send("GET", "/sessions", null, alice).body())).hasSize(1);

        // the session works as before, in a fresh agent session
        long seen = after.get(after.size() - 1).get("seq").asLong();
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"second\"}", alice).statusCode())
            .isEqualTo(202);
        List<JsonNode> next = events(id, seen, event -> isStatus(event, "IDLE"));
        assertThat(agentText(next)).contains("second ", "[Environment: Running in a Bob Crew Docker container.");
    }

    @Test
    void clearingCanKeepTheWorkspace() throws Exception {
        JsonNode session = createSession(null);
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"writefile\"}", alice);
        events(id, 0, event -> isStatus(event, "IDLE") && event.get("seq").asLong() > 1);

        HttpResponse<String> cleared = send("POST", "/sessions/" + id + "/clear", "{\"wipeWorkspace\":false}", alice);
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
        assertThat(exists(container, "/opt/workspace/out/hello.txt")).isTrue();
        List<JsonNode> after = events(id, 0, event -> isStatus(event, "IDLE"));
        assertThat(types(after)).containsExactly("cleared", "status");
        assertThat(after.get(0).get("data").get("workspaceWiped").asBoolean()).isFalse();
    }

    @Test
    void clearingIsRefusedWhileBusy() throws Exception {
        JsonNode session = createSession(null);
        String busy = session.get("id").asString();
        send("POST", "/sessions/" + busy + "/prompt", "{\"text\":\"writefile and be slow\"}", alice);
        events(busy, 0, event -> "agent_message_chunk".equals(updateKind(event)));
        assertThat(send("POST", "/sessions/" + busy + "/clear", null, alice).statusCode()).isEqualTo(409);
        assertThat(exists(session.get("containerId").asString(), "/opt/workspace/out/hello.txt")).isTrue();
        send("POST", "/sessions/" + busy + "/cancel", null, alice);
        events(busy, 0, event -> "turn_end".equals(event.get("type").asString()));

        assertThat(send("POST", "/sessions/no-such-session/clear", null, alice).statusCode()).isEqualTo(404);
        assertThat(send("POST", "/sessions/" + busy + "/clear", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void compactingSummarisesTheConversationAndGoesOnFromTheSummaryInANewSession() throws Exception {
        String id = createSession(null).get("id").asString();
        ask(id, "lighthouse");
        share(id, alice, "carol");
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();

        HttpResponse<String> compact = send("POST", "/sessions/" + id + "/compact",
                "{\"instructions\":\"keep the colours\"}", token("carol"));
        assertThat(compact.statusCode()).as(compact.body()).isEqualTo(202);
        List<JsonNode> compaction = events(id, before, event -> isStatus(event, "IDLE"));
        assertThat(types(compaction)).startsWith("compacting", "status").contains("turn_end", "compacted")
            .doesNotContain("error", "user_prompt");
        JsonNode compacting = compaction.get(0);
        assertThat(compacting.get("user").asString()).isEqualTo("carol");
        assertThat(compacting.get("data").get("instructions").asString()).isEqualTo("keep the colours");
        // the agent's summary is in the transcript, as its answer
        assertThat(agentText(compaction)).startsWith("Summary: ").contains("lighthouse");

        // the agent goes on in a new session (an empty task), which gets the summary and the first prompt's notes
        String text = ask(id, "recall");
        assertThat(text).contains("remembered:  ", "the conversation so far was compacted", "Summary: ", "lighthouse");
        // only once
        String second = ask(id, "recall");
        assertThat(second.substring(second.indexOf("You said:"))).doesNotContain("compacted");

        // the transcript keeps what came before the compaction
        assertThat(events(id, 0, event -> event.get("seq").asLong() >= before).stream()
            .filter(event -> "user_prompt".equals(event.get("type").asString()))
            .map(event -> event.get("data").get("text").asString())).contains("lighthouse");
    }

    @Test
    void anAgentThatCompactsByItselfIsAskedToAndKeepsItsTask() throws Exception {
        // the fake agent then lists a compact command and answers /compact as Bob Shell 2.2.0 does
        Map<String, Object> native_ = Map.of("env", Map.of("FAKE_AGENT_NATIVE_COMPACT", "true"));
        String id = create(native_).get("id").asString();
        ask(id, "lighthouse");
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();

        HttpResponse<String> compact = send("POST", "/sessions/" + id + "/compact",
                "{\"instructions\":\"keep the colours\"}", alice);
        assertThat(compact.statusCode()).as(compact.body()).isEqualTo(202);
        List<JsonNode> compaction = events(id, before, event -> isStatus(event, "IDLE"));
        assertThat(types(compaction)).startsWith("compacting", "status").contains("turn_end", "compacted")
            .doesNotContain("error", "user_prompt");
        JsonNode compacted = compaction.stream().filter(event -> event.get("type").asString().equals("compacted"))
            .findFirst().orElseThrow();
        assertThat(compacted.get("data").get("sameTask").asBoolean()).isTrue();

        // the same task, compacted by the agent; the next prompt carries the first prompt's notes again
        String text = ask(id, "recall");
        assertThat(text).contains("remembered: compacted: ", "lighthouse", "(keep the colours)", "[Environment:");
        assertThat(usage(id).get("tasks").asInt()).isEqualTo(1);

        // an agent with nothing to compact says so, and the session goes on
        String empty = create(native_).get("id").asString();
        before = JSON.readTree(send("GET", "/sessions/" + empty, null, alice).body()).get("lastSeq").asLong();
        assertThat(send("POST", "/sessions/" + empty + "/compact", null, alice).statusCode()).isEqualTo(202);
        List<JsonNode> refused = events(empty, before, event -> isStatus(event, "IDLE"));
        assertThat(types(refused)).contains("error").doesNotContain("compacted");
        assertThat(refused.stream().filter(event -> event.get("type").asString().equals("error")).findFirst()
            .orElseThrow().get("data").get("message").asString()).contains("Nothing to compact", "goes on as before");
    }

    @Test
    void reportsWhatAllTheSessionsTasksCostWhenAsked() throws Exception {
        String id = createSession(null).get("id").asString();
        JsonNode usage = usage(id);
        assertThat(usage.get("cost").asDouble()).isZero();
        assertThat(usage.get("contextTokens").asLong()).isZero();
        assertThat(usage.get("contextWindow").asLong()).isEqualTo(270000);
        assertThat(usage.get("tasks").asInt()).isEqualTo(1);

        // the fake agent's task costs 0.25 and 1000 tokens of context per prompt
        ask(id, "hello");
        usage = usage(id);
        assertThat(usage.get("cost").asDouble()).isEqualTo(0.25);
        assertThat(usage.get("contextTokens").asLong()).isEqualTo(1000);

        // a compaction starts a new task: the context is the new one's, the cost counts both
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        send("POST", "/sessions/" + id + "/compact", null, alice);
        events(id, before, event -> isStatus(event, "IDLE"));
        ask(id, "again");
        usage = usage(id);
        assertThat(usage.get("tasks").asInt()).isEqualTo(2);
        assertThat(usage.get("tasksMissing").asInt()).isZero();
        assertThat(usage.get("cost").asDouble()).isEqualTo(0.5);
        assertThat(usage.get("contextTokens").asLong()).isEqualTo(1000);

        // an agent that reports usage as it goes (Bob Shell 2.2.0): its figures reach clients as they were sent
        before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        send("POST", "/sessions/" + id + "/prompt", JSON.writeValueAsString(Map.of("text", "usage")), alice);
        JsonNode live = events(id, before, event -> event.get("type").asString().equals("turn_end")).stream()
            .filter(event -> event.path("data").path("sessionUpdate").asString("").equals("usage_update"))
            .findFirst().orElseThrow().get("data");
        assertThat(live.get("used").asLong()).isEqualTo(2000);
        assertThat(live.get("size").asLong()).isEqualTo(200000);
        assertThat(live.get("cost").get("amount").asDouble()).isEqualTo(0.5);

        // nothing is recorded in the transcript
        long seq = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();
        usage(id);
        assertThat(JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong())
            .isEqualTo(seq);
        assertThat(send("GET", "/sessions/no-such-session/usage", null, alice).statusCode()).isEqualTo(404);
        assertThat(send("GET", "/sessions/" + id + "/usage", null, token("carol")).statusCode()).isEqualTo(404);
    }

    @Test
    void aSessionHasTheCostLimitAndContextWindowItWasCreatedWith() throws Exception {
        JsonNode plain = createSession("plain");
        assertThat(plain.get("agentSettings").get("maxCost").isNull()).as("no limit by default").isTrue();
        assertThat(plain.get("agentSettings").get("contextWindow").asLong()).isEqualTo(270000);
        assertThat(ask(plain.get("id").asString(), "showenv BOBCREW_MAX_COST")).contains("env BOBCREW_MAX_COST is unset");
        assertThat(send("DELETE", "/sessions/" + plain.get("id").asString(), null, alice).statusCode()).isEqualTo(204);

        JsonNode limited = create(Map.of("title", "limited", "maxCost", 2.5, "contextWindow", 200000));
        String id = limited.get("id").asString();
        assertThat(limited.get("agentSettings").get("maxCost").asDouble()).isEqualTo(2.5);
        assertThat(limited.get("agentSettings").get("contextWindow").asLong()).isEqualTo(200000);
        // what the image's profile.d puts in Bob's settings
        assertThat(ask(id, "showenv BOBCREW_MAX_COST")).contains("env BOBCREW_MAX_COST=2.5");
        JsonNode usage = usage(id);
        assertThat(usage.get("contextWindow").asLong()).isEqualTo(200000);
        assertThat(usage.get("maxCost").asDouble()).isEqualTo(2.5);

        assertThat(create(Map.of("maxCost", 0)).get("agentSettings").get("maxCost").isNull()).as("0 is no limit")
            .isTrue();
        for (String bad : new String[] {"{\"maxCost\":-1}", "{\"maxCost\":2000000}", "{\"contextWindow\":10}",
                "{\"contextWindow\":20000000}"}) {
            assertThat(send("POST", "/sessions", bad, alice).statusCode()).as(bad).isEqualTo(400);
        }
    }

    private JsonNode usage(String id) throws Exception {
        HttpResponse<String> response = send("GET", "/sessions/" + id + "/usage", null, alice);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    @Test
    void aStoppedCompactionLeavesTheConversationAsItWas() throws Exception {
        String id = createSession(null).get("id").asString();
        ask(id, "lighthouse");
        long before = JSON.readTree(send("GET", "/sessions/" + id, null, alice).body()).get("lastSeq").asLong();

        assertThat(send("POST", "/sessions/" + id + "/compact", "{\"instructions\":\"be slow\"}", alice).statusCode())
            .isEqualTo(202);
        events(id, before, event -> "agent_message_chunk".equals(updateKind(event)));
        assertThat(send("POST", "/sessions/" + id + "/compact", null, alice).statusCode()).isEqualTo(409);
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"hi\"}", alice).statusCode()).isEqualTo(409);
        send("POST", "/sessions/" + id + "/cancel", null, alice);

        List<JsonNode> stopped = events(id, before, event -> isStatus(event, "IDLE"));
        assertThat(types(stopped)).doesNotContain("compacted");
        assertThat(stopped.stream().filter(event -> "error".equals(event.get("type").asString())).findFirst()
            .orElseThrow().get("data").get("message").asString())
            .contains("not compacted", "cancelled", "goes on as before");
        // the same task as before: it remembers the prompt
        assertThat(ask(id, "recall")).contains("remembered: ").contains("lighthouse").doesNotContain("compacted");

        assertThat(send("POST", "/sessions/no-such-session/compact", null, alice).statusCode()).isEqualTo(404);
        assertThat(send("POST", "/sessions/" + id + "/compact", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void limitsTheNumberOfSessionsPerUserAndInAll() throws Exception {
        createSession("limit-1");
        createSession("limit-2");
        HttpResponse<String> response = send("POST", "/sessions", "{\"title\":\"limit-3\"}", alice);
        assertThat(response.statusCode()).as("alice's share is full").isEqualTo(429);
        assertThat(response.body()).contains("open sessions, the most you may have");

        response = send("POST", "/sessions", "{\"title\":\"bob's\"}", token("bob"));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        created.add(JSON.readTree(response.body()).get("id").asString());

        response = send("POST", "/sessions", "{\"title\":\"carol's\"}", token("carol"));
        assertThat(response.statusCode()).as("the server is full").isEqualTo(429);
        assertThat(response.body()).contains("close one first").doesNotContain("per user");
    }

    @Test
    void validatesPrompts() throws Exception {
        String id = createSession(null).get("id").asString();
        assertThat(send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"  \"}", alice).statusCode()).isEqualTo(400);
        assertThat(send("POST", "/sessions/no-such-session/prompt", "{\"text\":\"hi\"}", alice).statusCode())
            .isEqualTo(404);
    }

    // ---- repositories ------------------------------------------------------

    @Test
    void clonesTheRepositoryAndTellsTheAgentOnTheFirstPrompt() throws Exception {
        JsonNode session = create(Map.of("repository", Map.of("url", TestDocker.SAMPLE_REPOSITORY, "branch", "feature")));
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();
        assertThat(session.get("repository").get("url").asString()).isEqualTo(TestDocker.SAMPLE_REPOSITORY);
        assertThat(session.get("repository").get("branch").asString()).isEqualTo("feature");
        assertThat(session.get("repository").get("directory").asString()).isEqualTo("sample");

        assertThat(exists(container, "/opt/workspace/sample/FEATURE.md")).as("the branch is checked out").isTrue();
        assertThat(exists(container, "/opt/workspace/sample/.git/shallow")).as("a shallow clone").isTrue();
        assertThat(execOutput(container, "stat", "-c", "%u", "/opt/workspace/sample/README.md").strip())
            .as("owned by the session's user").isEqualTo("1000");

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"first\"}", alice);
        List<JsonNode> first = events(id, 0, event -> "turn_end".equals(event.get("type").asString()));
        JsonNode cloned = first(first, "repository_cloned");
        assertThat(cloned.get("data").get("path").asString()).isEqualTo("/opt/workspace/sample");
        assertThat(agentText(first)).contains("into /opt/workspace/sample", "(branch feature)",
                "shallow clone", "AGENTS.md and skills");
        assertThat(first(first, "user_prompt").get("data").get("text").asString())
            .as("the note is not shown as the user's text").isEqualTo("first");

        long seen = first.get(first.size() - 1).get("seq").asLong();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"second\"}", alice);
        assertThat(agentText(events(id, seen, event -> "turn_end".equals(event.get("type").asString()))))
            .isEqualTo("You said: second ");
    }

    @Test
    void clonesTheDefaultBranchWhenNoneIsGiven() throws Exception {
        JsonNode session = create(Map.of("repository", Map.of("url", TestDocker.SAMPLE_REPOSITORY)));
        String container = session.get("containerId").asString();
        assertThat(exists(container, "/opt/workspace/sample/README.md")).isTrue();
        assertThat(exists(container, "/opt/workspace/sample/FEATURE.md")).isFalse();
    }

    @Test
    void refusesBadRepositoriesAndLeavesNoContainer() throws Exception {
        for (Map<String, String> repository : List.of(
                Map.of("url", "http://example.com/repo.git"),
                Map.of("url", "ssh://git@example.com/repo.git"),
                Map.of("url", "https://user:secret@example.com/repo.git"),
                Map.of("url", "https://example.com/repo.git?x=1"),
                Map.of("url", "not a url"),
                Map.of("url", TestDocker.SAMPLE_REPOSITORY, "branch", "--upload-pack=touch /tmp/x"),
                Map.of("url", TestDocker.SAMPLE_REPOSITORY, "branch", "a..b"),
                Map.of("url", "", "branch", "main"))) {
            assertThat(createStatus(Map.of("repository", repository))).as(repository.toString()).isEqualTo(400);
        }
        HttpResponse<String> missing = send("POST", "/sessions", JSON.writeValueAsString(Map.of("repository",
                Map.of("url", TestDocker.SAMPLE_REPOSITORY, "branch", "no-such-branch"))), alice);
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(missing.body()).get("error").asString()).contains("could not be cloned", "no-such-branch");
        assertThat(JSON.readTree(send("GET", "/sessions", null, alice).body())).isEmpty();
        assertThat(TestDocker.client().listContainersCmd().withShowAll(true)
            .withLabelFilter(Map.of(DockerRuntime.LABEL_INSTANCE, instanceId)).exec())
            .as("refused sessions leave no container").isEmpty();
    }

    @Test
    void wipingTheWorkspaceDropsTheRepositoryNote() throws Exception {
        JsonNode session = create(Map.of("repository", Map.of("url", TestDocker.SAMPLE_REPOSITORY)));
        String id = session.get("id").asString();
        assertThat(send("POST", "/sessions/" + id + "/clear", "{\"wipeWorkspace\":false}", alice).statusCode())
            .isEqualTo(200);
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"kept\"}", alice);
        assertThat(agentText(events(id, 0, event -> "turn_end".equals(event.get("type").asString()))))
            .as("the repository is still there after a clear that keeps files").contains("into /opt/workspace/sample");

        assertThat(send("POST", "/sessions/" + id + "/clear", null, alice).statusCode()).isEqualTo(200);
        assertThat(exists(session.get("containerId").asString(), "/opt/workspace/sample")).isFalse();
        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"wiped\"}", alice);
        assertThat(agentText(events(id, 0, event -> "turn_end".equals(event.get("type").asString()))))
            .contains("wiped ")
            .doesNotContain("into /opt/workspace/sample");
    }

    // ---- uploads -----------------------------------------------------------

    @Test
    void uploadsAFileIntoTheWorkspace() throws Exception {
        JsonNode session = createSession(null);
        String id = session.get("id").asString();
        String container = session.get("containerId").asString();

        HttpResponse<String> response = upload(id, "docs/notes%20one.txt", "first line\nsecond line\n".getBytes(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode uploaded = JSON.readTree(response.body());
        assertThat(uploaded.get("path").asString()).isEqualTo("/opt/workspace/docs/notes one.txt");
        assertThat(uploaded.get("size").asLong()).isEqualTo(23);
        assertThat(execOutput(container, "cat", "/opt/workspace/docs/notes one.txt")).isEqualTo("first line\nsecond line\n");
        assertThat(execOutput(container, "stat", "-c", "%u", "/opt/workspace/docs/notes one.txt").strip())
            .as("written by the session's user").isEqualTo("1000");

        // replacing, an empty file, and an absolute path inside the workspace
        assertThat(upload(id, "/opt/workspace/docs/notes%20one.txt", "new".getBytes(StandardCharsets.UTF_8)).statusCode())
            .isEqualTo(201);
        assertThat(execOutput(container, "cat", "/opt/workspace/docs/notes one.txt")).isEqualTo("new");
        assertThat(upload(id, "empty", new byte[0]).statusCode()).isEqualTo(201);
        assertThat(exists(container, "/opt/workspace/empty")).isTrue();

        List<JsonNode> events = events(id, 0, event -> "file_uploaded".equals(event.get("type").asString())
                && event.get("data").get("path").asString().equals("/opt/workspace/empty"));
        JsonNode first = first(events, "file_uploaded");
        assertThat(first.get("user").asString()).isEqualTo("alice");
        assertThat(first.get("data").get("size").asLong()).isEqualTo(23);
    }

    @Test
    void refusesUploadsOutsideTheWorkspaceOntoLinksAndTooLarge() throws Exception {
        JsonNode session = createSession(null);
        String id = session.get("id").asString();
        byte[] small = "x".getBytes(StandardCharsets.UTF_8);
        assertThat(upload(id, "../../etc/evil", small).statusCode()).isEqualTo(400);
        assertThat(upload(id, "/etc/evil", small).statusCode()).isEqualTo(400);
        assertThat(upload(id, "", small).statusCode()).isEqualTo(400);

        send("POST", "/sessions/" + id + "/prompt", "{\"text\":\"makelink\"}", alice);
        events(id, 0, event -> "turn_end".equals(event.get("type").asString()));
        assertThat(upload(id, "out/link", small).statusCode()).as("a symbolic link").isEqualTo(400);
        assertThat(upload(id, "out", small).statusCode()).as("a directory").isEqualTo(400);
        assertThat(execOutput(session.get("containerId").asString(), "cat", "/etc/passwd")).doesNotStartWith("x");

        HttpResponse<String> large = upload(id, "large.bin", new byte[1024 * 1024 + 1]);
        assertThat(large.statusCode()).isEqualTo(413);
        assertThat(exists(session.get("containerId").asString(), "/opt/workspace/large.bin")).isFalse();
        assertThat(upload("no-such-session", "a.txt", small).statusCode()).isEqualTo(404);
        assertThat(http.send(request("/sessions/" + id + "/files?path=a.txt", null)
            .PUT(HttpRequest.BodyPublishers.ofByteArray(small)).build(), HttpResponse.BodyHandlers.ofString())
            .statusCode()).isEqualTo(401);
    }

    @Test
    void downloadingFilesWhenDisabledReturnsForbidden() throws Exception {
        String id = createSession(null).get("id").asString();

        HttpResponse<String> response = send("GET", "/sessions/" + id + "/file?path=hello.txt", null, alice);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("File downloads are disabled");
    }

    // ---- helpers -----------------------------------------------------------

    private static String token(String user) {
        return Tokens.issue(SECRET.getBytes(StandardCharsets.UTF_8), user, Duration.ofHours(1),
                Tokens.DEFAULT_ISSUER, Tokens.DEFAULT_AUDIENCE);
    }

    private static JWTClaimsSet.Builder claims(String user, Instant expiry) {
        return new JWTClaimsSet.Builder().subject(user)
            .issuer(Tokens.DEFAULT_ISSUER)
            .audience(Tokens.DEFAULT_AUDIENCE)
            .jwtID("test-" + System.nanoTime())
            .expirationTime(Date.from(expiry));
    }

    private static String sign(JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private HttpRequest.Builder request(String path, String token) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/api" + path))
            .timeout(Duration.ofSeconds(60));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder;
    }

    private HttpResponse<String> send(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder builder = request(path, token);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json");
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode createSession(String title) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (title != null) {
            body.put("title", title);
        }
        return create(body);
    }

    private JsonNode create(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(body), alice);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode session = JSON.readTree(response.body());
        created.add(session.get("id").asString());
        return session;
    }

    private void share(String id, String as, String... users) throws Exception {
        HttpResponse<String> response = send("PUT", "/sessions/" + id + "/sharing",
                JSON.writeValueAsString(Map.of("users", List.of(users))), as);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private int createStatus(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(body), alice);
        if (response.statusCode() == 201) {
            created.add(JSON.readTree(response.body()).get("id").asString());
        }
        return response.statusCode();
    }

    private HttpResponse<String> upload(String id, String encodedPath, byte[] content) throws Exception {
        return http.send(request("/sessions/" + id + "/files?path=" + encodedPath, alice)
            .PUT(HttpRequest.BodyPublishers.ofByteArray(content))
            .header("Content-Type", "application/octet-stream")
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** What a command run in a container prints on its standard output. */
    private static String execOutput(String container, String... command) throws Exception {
        String exec = TestDocker.client().execCreateCmd(container).withCmd(command)
            .withAttachStdout(true).withAttachStderr(true).exec().getId();
        StringBuilder output = new StringBuilder();
        TestDocker.client().execStartCmd(exec).exec(new com.github.dockerjava.api.async.ResultCallback.Adapter<
                com.github.dockerjava.api.model.Frame>() {
            @Override
            public void onNext(com.github.dockerjava.api.model.Frame frame) {
                if (frame.getStreamType() == com.github.dockerjava.api.model.StreamType.STDOUT) {
                    synchronized (output) {
                        output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }
            }
        }).awaitCompletion(30, TimeUnit.SECONDS);
        synchronized (output) {
            return output.toString();
        }
    }

    /** Whether a path exists in a container, checked with {@code test -e} run in it. */
    private static boolean exists(String container, String path) throws Exception {
        String exec = TestDocker.client().execCreateCmd(container).withCmd("test", "-e", path)
            .withAttachStdout(true).withAttachStderr(true).exec().getId();
        TestDocker.client().execStartCmd(exec).start().awaitCompletion(30, TimeUnit.SECONDS);
        for (int i = 0; i < 100; i++) {
            var inspected = TestDocker.client().inspectExecCmd(exec).exec();
            if (!Boolean.TRUE.equals(inspected.isRunning()) && inspected.getExitCodeLong() != null) {
                return inspected.getExitCodeLong() == 0;
            }
            Thread.sleep(50);
        }
        return fail("the exec did not finish");
    }

    /** Reads the session's events after {@code after} until one matches; fails after 30 seconds. */
    private List<JsonNode> events(String id, long after, Predicate<JsonNode> until) throws Exception {
        HttpResponse<InputStream> response = http.send(request("/sessions/" + id + "/events?after=" + after, alice)
            .build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        List<JsonNode> events = new ArrayList<>();
        Thread reader = Thread.currentThread();
        Thread watchdog = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(30_000);
                reader.interrupt();
                response.body().close();
            } catch (Exception e) {
                // finished in time
            }
        });
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.startsWith("data: ") && !line.equals("data: {}")) {
                    JsonNode event = JSON.readTree(line.substring(6));
                    events.add(event);
                    if (until.test(event)) {
                        return events;
                    }
                }
            }
        } catch (java.io.IOException e) {
            // closed by the watchdog
        } finally {
            watchdog.interrupt();
            Thread.interrupted();
        }
        return fail("The expected event did not arrive; got " + events);
    }

    private List<String> rawStream(String id) {
        try {
            HttpResponse<InputStream> response = http.send(request("/sessions/" + id + "/events", alice).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                return lines.lines().toList();
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isStatus(JsonNode event, String status) {
        return event.get("type").asString().equals("status")
                && event.get("data").get("status").asString().equals(status);
    }

    private static String updateKind(JsonNode event) {
        return event.get("type").asString().equals("update") ? event.get("data").path("sessionUpdate").asString("")
                : "";
    }

    private static List<String> types(List<JsonNode> events) {
        return events.stream().map(event -> event.get("type").asString()).toList();
    }

    private static JsonNode first(List<JsonNode> events, String type) {
        return events.stream().filter(event -> event.get("type").asString().equals(type)).findFirst().orElseThrow();
    }

    private static String agentText(List<JsonNode> events) {
        StringBuilder text = new StringBuilder();
        for (JsonNode event : events) {
            if ("agent_message_chunk".equals(updateKind(event))) {
                text.append(event.get("data").get("content").get("text").asString());
            }
        }
        return text.toString();
    }
}

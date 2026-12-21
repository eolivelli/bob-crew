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
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A server set up for unattended runs, as CI mode starts it: permission requests approved automatically, and host
 * directories that sessions may mount read-only as inputs. Skipped without Docker.
 */
@ExtendWith(TestDocker.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UnattendedIntegrationTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef-unattended";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Path directory;

    private static final Path allowed;

    private static final Path outside;

    private static final TestTls tls;

    static {
        try {
            directory = Files.createTempDirectory("bobcrew-unattended-test");
            tls = TestTls.generate(directory);
            Files.writeString(directory.resolve("jwt.secret"), SECRET + "\n");
            // readable by the container's user, whatever the uid running the tests
            allowed = Files.createDirectories(directory.resolve("inputs/data"));
            Files.writeString(allowed.resolve("hello.txt"), "input-content-42\n");
            outside = Files.createDirectories(directory.resolve("outside"));
            Files.createSymbolicLink(allowed.resolve("escape"), outside);
            for (Path path : List.of(directory, directory.resolve("inputs"), allowed)) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            Files.setPosixFilePermissions(allowed.resolve("hello.txt"), PosixFilePermissions.fromString("rw-r--r--"));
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
        registry.add("bobcrew.permissions.auto-approve", () -> "true");
        registry.add("bobcrew.docker.allowed-mounts", () -> directory.resolve("inputs").toString());
        registry.add("bobcrew.allowed-capabilities", () -> "docker");
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().sslContext(tls.clientContext).build();

    private final String alice = Tokens.issue(SECRET.getBytes(StandardCharsets.UTF_8), "alice", Duration.ofHours(1),
            Tokens.DEFAULT_ISSUER, Tokens.DEFAULT_AUDIENCE);

    @Test
    void permissionRequestsAreApprovedAtOnceWithAlwaysAllow() throws Exception {
        String id = create(Map.of());
        try {
            send("POST", "/sessions/" + id + "/prompt", JSON.writeValueAsString(Map.of("text", "use a tool")));
            List<JsonNode> events = events(id, event -> event.get("type").asString().equals("turn_end"));
            JsonNode resolved = events.stream().filter(event -> event.get("type").asString().equals("permission_resolved"))
                .findFirst().orElseThrow();
            assertThat(resolved.has("user")).isFalse();
            assertThat(resolved.get("data").get("optionId").asString()).isEqualTo("allow-always");
            assertThat(resolved.get("data").get("auto").asBoolean()).isTrue();
            assertThat(resolved.get("data").get("timedOut").asBoolean()).isFalse();
            assertThat(agentText(events)).contains("Tool ran with option allow-always");
        } finally {
            send("DELETE", "/sessions/" + id, null);
        }
    }

    @Test
    void anInputIsMountedReadOnly() throws Exception {
        String id = create(Map.of("inputs", List.of(Map.of("name", "data", "source", allowed.toString()))));
        try {
            JsonNode info = JSON.readTree(send("GET", "/sessions/" + id, null).body());
            assertThat(info.get("inputs").toString()).isEqualTo("[{\"name\":\"data\",\"path\":\"/opt/inputs/data\"}]");
            assertThat(info.toString()).doesNotContain(directory.toString());

            send("POST", "/sessions/" + id + "/prompt", JSON.writeValueAsString(Map.of("text",
                    "shell: echo inputs-env=$BOBCREW_INPUTS_DIR; cat /opt/inputs/data/hello.txt; touch /opt/inputs/data/new.txt || echo refused-write")));
            List<JsonNode> events = events(id, event -> event.get("type").asString().equals("turn_end"));
            JsonNode mounted = events.stream().filter(event -> event.get("type").asString().equals("inputs_mounted"))
                .findFirst().orElseThrow();
            assertThat(mounted.get("data").get("inputs").get(0).get("path").asString()).isEqualTo("/opt/inputs/data");
            assertThat(agentText(events)).contains("inputs-env=/opt/inputs", "input-content-42", "refused-write");
            assertThat(Files.exists(allowed.resolve("new.txt"))).isFalse();
        } finally {
            send("DELETE", "/sessions/" + id, null);
        }
    }

    @Test
    void refusesInputsOutsideTheAllowedDirectoriesAndOnPrivilegedSessions() throws Exception {
        assertThat(createStatus(Map.of("inputs", List.of(Map.of("name", "x", "source", outside.toString())))))
            .isEqualTo(403);
        assertThat(createStatus(Map.of("inputs", List.of(Map.of("name", "x",
                "source", allowed.resolve("escape").toString()))))).as("a link out of it").isEqualTo(403);
        assertThat(createStatus(Map.of("inputs", List.of(Map.of("name", "x", "source", allowed.toString())),
                "capabilities", List.of("docker")))).isEqualTo(400);
    }

    private String create(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body()).get("id").asString();
    }

    private int createStatus(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = send("POST", "/sessions", JSON.writeValueAsString(body));
        if (response.statusCode() == 201) {
            send("DELETE", "/sessions/" + JSON.readTree(response.body()).get("id").asString(), null);
        }
        return response.statusCode();
    }

    /** The session's events from the start until one matches; the stream never ends by itself. */
    private List<JsonNode> events(String id, java.util.function.Predicate<JsonNode> until) throws Exception {
        HttpResponse<InputStream> response = http.send(HttpRequest
            .newBuilder(URI.create("https://localhost:" + port + "/api/sessions/" + id + "/events?after=0"))
            .header("Authorization", "Bearer " + alice)
            .timeout(Duration.ofSeconds(60))
            .build(), HttpResponse.BodyHandlers.ofInputStream());
        List<JsonNode> events = new ArrayList<>();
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
        }
        throw new AssertionError("The expected event did not arrive; got " + events);
    }

    private static String agentText(List<JsonNode> events) {
        StringBuilder text = new StringBuilder();
        for (JsonNode event : events) {
            if (event.get("type").asString().equals("update")
                    && "agent_message_chunk".equals(event.get("data").path("sessionUpdate").asString(""))) {
                text.append(event.get("data").get("content").get("text").asString());
            }
        }
        return text.toString();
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

package bobcrew.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The UI in CI mode, over HTTPS: the job's login, the launcher's token, and what session creation forwards. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CiModeUiTest {

    private static final String TOKEN = "fedcba9876543210fedcba9876543210-ci-ui";

    private static final Path directory;

    private static final TestHttps upstream;

    private static final AtomicReference<String> lastCreate = new AtomicReference<>();

    private static final SSLContext trust;

    static {
        try {
            directory = Files.createTempDirectory("bobcrew-ci-ui-test");
            Files.writeString(directory.resolve("ui-token"), TOKEN);
            Files.writeString(directory.resolve("secrets.json"), "{\"GH_TOKEN\": \"gh-value\"}");
            Files.setPosixFilePermissions(directory.resolve("secrets.json"), PosixFilePermissions.fromString("rw-------"));
            Files.createDirectory(directory.resolve("roles"));
            Files.writeString(directory.resolve("roles/ci.md"), "---\nname: CI\nsecrets: GH_TOKEN\n---\nGo.\n");
            upstream = TestHttps.start(directory, "/api/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().equals("/api/sessions")) {
                    lastCreate.set(body);
                    TestHttps.respond(exchange, 201, "application/json", "{\"id\":\"s1\"}");
                } else {
                    TestHttps.respond(exchange, 200, "application/json", "[]");
                }
            });
            // the same throwaway certificate serves the UI's HTTPS, and is what the test's client trusts
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(directory.resolve("upstream.p12"))) {
                keyStore.load(in, "changeit".toCharArray());
            }
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(keyStore);
            trust = SSLContext.getInstance("TLS");
            trust.init(null, trustManagers.getTrustManagers(), null);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @AfterAll
    static void stop() {
        upstream.server.stop(0);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("bobcrew.ui.server-url", upstream::url);
        registry.add("bobcrew.ui.token", () -> "server.token");
        registry.add("bobcrew.ui.ca-file", upstream.caFile::toString);
        registry.add("bobcrew.ui.roles-dir", () -> directory.resolve("roles").toString());
        registry.add("bobcrew.ui.secrets-file", () -> directory.resolve("secrets.json").toString());
        registry.add("bobcrew.ui.user-profile-dir", () -> directory.resolve("no-profile").toString());
        registry.add("bobcrew.ui.ci.enabled", () -> "true");
        registry.add("bobcrew.ui.ci.token-file", () -> directory.resolve("ui-token").toString());
        registry.add("bobcrew.ui.ci.inputs", () -> "data=/srv/ci/data");
        registry.add("server.ssl.key-store", () -> "file:" + directory.resolve("upstream.p12"));
        registry.add("server.ssl.key-store-password", () -> "changeit");
        registry.add("server.ssl.key-store-type", () -> "PKCS12");
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().sslContext(trust).build();

    @Test
    void aBrowserLogsInWithTheTokenAndGetsACookie() throws Exception {
        HttpResponse<String> page = send(builder("/").GET());
        assertThat(page.statusCode()).isEqualTo(303);
        assertThat(send(builder("/ci-login.html").GET()).body()).contains("ci-login.js");
        assertThat(send(builder("/api/ci").GET()).body()).isEqualTo("{\"enabled\":true}");

        assertThat(send(builder("/api/ci/login").POST(json("{\"token\":\"" + TOKEN + "\"}"))).statusCode())
            .as("no X-BobCrew").isEqualTo(403);
        assertThat(send(builder("/api/ci/login").header("X-BobCrew", "1").POST(json("{\"token\":\"wrong\"}")))
            .statusCode()).isEqualTo(401);
        HttpResponse<String> login = send(builder("/api/ci/login").header("X-BobCrew", "1")
            .POST(json("{\"token\":\"" + TOKEN + "\"}")));
        assertThat(login.statusCode()).isEqualTo(204);
        String setCookie = login.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(setCookie).startsWith(CiMode.COOKIE + "=").contains("Secure", "HttpOnly", "SameSite=Strict",
                "Path=/").doesNotContain(TOKEN);
        String cookie = setCookie.substring(0, setCookie.indexOf(';'));

        assertThat(send(builder("/api/sessions").header("Cookie", cookie).GET()).statusCode()).isEqualTo(200);
        assertThat(send(builder("/").header("Cookie", cookie).GET()).statusCode()).isEqualTo(200);
        // only the job starts the session
        HttpResponse<String> create = send(builder("/api/sessions").header("Cookie", cookie).header("X-BobCrew", "1")
            .POST(json("{\"role\":\"ci\"}")));
        assertThat(create.statusCode()).isEqualTo(403);
    }

    @Test
    void theLauncherCreatesTheSessionWithTheJobsInputs() throws Exception {
        HttpResponse<String> refused = send(builder("/api/sessions").header("Authorization", "Bearer " + TOKEN)
            .header("X-BobCrew", "1").POST(json("{\"inputs\":[{\"name\":\"x\",\"source\":\"/etc\"}]}")));
        assertThat(refused.statusCode()).isEqualTo(400);

        HttpResponse<String> created = send(builder("/api/sessions").header("Authorization", "Bearer " + TOKEN)
            .header("X-BobCrew", "1").POST(json("{\"role\":\"ci\",\"title\":\"job 1\"}")));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(lastCreate.get()).contains("\"inputs\":[{\"name\":\"data\",\"source\":\"/srv/ci/data\"}]",
                "\"GH_TOKEN\":\"gh-value\"");
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + port + path));
    }

    private static HttpRequest.BodyPublisher json(String body) {
        return HttpRequest.BodyPublishers.ofString(body);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.header("Content-Type", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }
}

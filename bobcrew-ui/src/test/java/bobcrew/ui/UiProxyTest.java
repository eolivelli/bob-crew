package bobcrew.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Runs the UI app against a stand-in HTTPS server and checks what the proxy forwards. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UiProxyTest {

    private static final String TOKEN = "test.token.value";

    private static final String PASSWORD = "changeit";

    private static final HttpsServer upstream;

    private static final Path caFile;

    private static final Path rolesDir;

    private static final Path secretsFile;

    private static final Path userProfileDir;

    static {
        try {
            Path directory = Files.createTempDirectory("bobcrew-ui-test");
            rolesDir = Files.createDirectory(directory.resolve("roles"));
            secretsFile = directory.resolve("secrets.json");
            userProfileDir = Files.createDirectory(directory.resolve("user-profile"));
            Files.setPosixFilePermissions(userProfileDir, PosixFilePermissions.fromString("rwx------"));
            Files.writeString(secretsFile, "{\"GH_TOKEN\": \"secret-gh-token\", \"UNUSED\": \"not-for-this-role\"}");
            Files.setPosixFilePermissions(secretsFile, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(rolesDir.resolve("qa-tester.md"),
                    "---\nname: QA Tester\ndescription: Finds defects\n---\nTest the app.\n");
            Files.writeString(rolesDir.resolve("builder.md"),
                    "---\nname: Builder\nimage: bobcrew/bob-java:latest\nsecrets: GH_TOKEN, NOT_SET_HERE\n---\nBuild it.\n");
            Files.writeString(rolesDir.resolve("cloner.md"),
                    "---\nname: Cloner\nrepository: https://github.com/datastax/cassandra\nbranch: main\n---\nFix it.\n");
            Files.writeString(rolesDir.resolve("power.md"),
                    "---\nname: Power\nimage: bobcrew/bob-power:latest\ncapabilities: docker\nmemory: 8GB\ncpus: 2\n---\nRun VMs.\n");
            Path keyStoreFile = directory.resolve("upstream.p12");
            Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                    "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                    "-keystore", keyStoreFile.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD)
                .redirectErrorStream(true)
                .start();
            String output = new String(keytool.getInputStream().readAllBytes());
            if (keytool.waitFor() != 0) {
                throw new IllegalStateException("keytool failed: " + output);
            }
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keyStoreFile)) {
                keyStore.load(in, PASSWORD.toCharArray());
            }
            caFile = directory.resolve("ca.crt");
            Files.writeString(caFile, "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(keyStore.getCertificate("server").getEncoded())
                    + "\n-----END CERTIFICATE-----\n");
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, PASSWORD.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);

            upstream = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.setHttpsConfigurator(new HttpsConfigurator(context));
            upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            upstream.createContext("/api/", UiProxyTest::handle);
            upstream.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The stand-in server: refuses a wrong token, echoes requests, and streams two events slowly. */
    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, "text/plain", "no");
        } else if (path.equals("/api/unauthorized")) {
            respond(exchange, 401, "text/plain", "expired");
        } else if (path.endsWith("/events")) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("id: 1\ndata: first after " + exchange.getRequestHeaders().getFirst("Last-Event-ID") + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(1500);
                out.write("id: 2\ndata: second\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else if (path.endsWith("/files")) {
            respond(exchange, 201, "application/json", "{\"method\":\"" + exchange.getRequestMethod()
                    + "\",\"uri\":\"" + exchange.getRequestURI() + "\",\"received\":" + body.length
                    + ",\"sum\":" + java.util.Arrays.hashCode(body) + "}");
        } else if (path.equals("/api/missing") || path.startsWith("/api/sessions/gone")) {
            respond(exchange, 404, "application/json", "{\"error\":\"No such session\"}");
        } else if (exchange.getRequestMethod().equals("GET") && path.equals("/api/sessions/with-secrets")) {
            respond(exchange, 200, "application/json", "{\"id\":\"with-secrets\",\"secrets\":[\"GH_TOKEN\",\"NOT_SET_HERE\"]}");
        } else if (exchange.getRequestMethod().equals("GET") && path.equals("/api/sessions/only-missing")) {
            respond(exchange, 200, "application/json", "{\"id\":\"only-missing\",\"secrets\":[\"NOT_SET_HERE\"]}");
        } else if (exchange.getRequestMethod().equals("GET") && path.equals("/api/archives/archived")) {
            respond(exchange, 200, "application/json", "{\"id\":\"archived\",\"secrets\":[\"GH_TOKEN\",\"NOT_SET_HERE\"]}");
        } else if (exchange.getRequestMethod().equals("GET") && path.equals("/api/sessions/no-secrets")) {
            respond(exchange, 200, "application/json", "{\"id\":\"no-secrets\",\"secrets\":[]}");
        } else {
            respond(exchange, 200, "application/json", "{\"method\":\"" + exchange.getRequestMethod() + "\",\"uri\":\""
                    + exchange.getRequestURI() + "\",\"contentType\":\""
                    + exchange.getRequestHeaders().getFirst("Content-Type") + "\",\"body\":"
                    + (body.length == 0 ? "null" : new String(body, StandardCharsets.UTF_8)) + "}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("bobcrew.ui.server-url", () -> "https://localhost:" + upstream.getAddress().getPort() + "/");
        registry.add("bobcrew.ui.token", () -> TOKEN);
        registry.add("bobcrew.ui.ca-file", caFile::toString);
        registry.add("bobcrew.ui.roles-dir", rolesDir::toString);
        registry.add("bobcrew.ui.secrets-file", secretsFile::toString);
        registry.add("bobcrew.ui.user-profile-dir", userProfileDir::toString);
    }

    @LocalServerPort
    int port;

    private final HttpClient browser = HttpClient.newHttpClient();

    @Test
    void servesThePage() throws Exception {
        HttpResponse<String> page = get("/");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("<title>bob-crew</title>");
        assertThat(page.headers().firstValue("Content-Security-Policy")).isPresent();
        assertThat(get("/app.js").body()).doesNotContain(TOKEN);
    }

    @Test
    void servesTheFavicon() throws Exception {
        assertThat(get("/").body()).contains("<link rel=\"icon\" href=\"icon.svg\"").contains("href=\"favicon.ico\"")
            .contains("href=\"apple-touch-icon.png\"");
        for (String icon : new String[] {"/icon.svg", "/favicon.ico", "/apple-touch-icon.png"}) {
            assertThat(get(icon).statusCode()).as(icon).isEqualTo(200);
        }
    }

    @Test
    void servesTheTranscriptExportAndLinks() throws Exception {
        // the behaviour itself is checked by src/test/js/transcript-export.test.js and links.test.js
        assertThat(get("/").body()).contains("id=\"export\"").contains("id=\"clear\"").contains("id=\"compact\"").contains("src=\"transcript-export.js\"")
            .contains("src=\"links.js\"");
        assertThat(get("/links.js").body()).contains("function linkify");
        HttpResponse<String> script = get("/transcript-export.js");
        assertThat(script.statusCode()).isEqualTo(200);
        assertThat(script.body()).contains("function buildTranscriptHtml").doesNotContain(TOKEN);
    }

    @Test
    void servesTheUploadProgress() throws Exception {
        // progress, cancel and failures are checked by src/test/js/upload.test.js
        assertThat(get("/").body()).contains("id=\"upload-progress\"").contains("id=\"upload-cancel\"")
            .contains("src=\"upload.js\"");
        HttpResponse<String> script = get("/upload.js");
        assertThat(script.statusCode()).isEqualTo(200);
        assertThat(script.body()).contains("function sendUpload").doesNotContain(TOKEN);
    }

    @Test
    void servesTheAttentionBell() throws Exception {
        // the decision to ring is checked by src/test/js/bell.test.js
        assertThat(get("/").body()).contains("id=\"bell-toggle\"").contains("src=\"bell.js\"")
            .doesNotContain("id=\"bell-toggle\" checked");
        HttpResponse<String> script = get("/bell.js");
        assertThat(script.statusCode()).isEqualTo(200);
        assertThat(script.body()).contains("function shouldRing").doesNotContain(TOKEN);
    }

    @Test
    void servesTheThemeSelector() throws Exception {
        // the choice and its storage are checked by src/test/js/theme.test.js; the script is in the head, so that the
        // theme is set before the page is painted (an inline script would be refused by the Content-Security-Policy)
        String page = get("/").body();
        assertThat(page).contains("id=\"theme-select\"").contains("value=\"dark\"").contains("src=\"theme.js\"");
        assertThat(page.indexOf("src=\"theme.js\"")).isLessThan(page.indexOf("<body>"));
        HttpResponse<String> script = get("/theme.js");
        assertThat(script.statusCode()).isEqualTo(200);
        assertThat(script.body()).contains("function applyTheme").doesNotContain(TOKEN);
        assertThat(get("/app.css").body()).contains(":root[data-theme=dark]");
    }

    @Test
    void servesThePageWithTheRoleControls() throws Exception {
        // the behaviour is in app.js and is checked by hand; here only that the page offers it
        assertThat(get("/").body()).contains("id=\"new-role\"").contains("id=\"show-roles\"").contains("id=\"roles-view\"");
        assertThat(get("/app.js").body()).contains("function showRoles").doesNotContain("innerHTML");
        // the agent's command list is not shown as a raw JSON card
        assertThat(get("/app.js").body()).contains("case 'available_commands_update':");
        // nor is the agent's session title update
        assertThat(get("/app.js").body()).contains("case 'session_info_update':");
    }

    @Test
    void servesRolesLocallyWithoutForwardingThem() throws Exception {
        HttpResponse<String> listed = get("/api/roles");
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(listed.body()).contains("\"id\":\"qa-tester\"").contains("\"name\":\"QA Tester\"")
            .contains("\"description\":\"Finds defects\"").doesNotContain("Test the app.").doesNotContain("\"method\"");

        HttpResponse<String> detail = get("/api/roles/qa-tester");
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"prompt\":\"Test the app.\"").contains("\"manifest\":\"---\\nname: QA Tester")
            .doesNotContain("\"method\"");

        HttpResponse<String> unknown = get("/api/roles/nope");
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(unknown.body()).contains("No such role").doesNotContain("\"method\"");
        assertThat(get("/api/roles/a.b").statusCode()).isEqualTo(404);
        assertThat(get("/api/roles/%2e%2e").statusCode()).isIn(400, 404);
    }

    @Test
    void rolesAreOnlyServedToTheLocalBrowser() throws Exception {
        HttpResponse<String> foreign = browser.send(HttpRequest.newBuilder(uri("/api/roles"))
            .header("Origin", "https://evil.example").build(), HttpResponse.BodyHandlers.ofString());
        assertThat(foreign.statusCode()).isEqualTo(403);
    }

    @Test
    void forwardsRequestsWithTheToken() throws Exception {
        HttpResponse<String> listed = get("/api/sessions?x=1&y=a%20b");
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(listed.body()).contains("\"method\":\"GET\"").contains("\"uri\":\"/api/sessions?x=1&y=a%20b\"");
        assertThat(listed.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");

        HttpResponse<String> posted = browser.send(HttpRequest.newBuilder(uri("/api/sessions"))
            .header("X-BobCrew", "1")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"demo\"}"))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(posted.statusCode()).isEqualTo(200);
        assertThat(posted.body()).contains("\"method\":\"POST\"")
            .contains("\"contentType\":\"application/json\"")
            .contains("\"body\":{\"text\":\"demo\"}");
    }

    @Test
    void turnsARoleIntoTheImageAndSecretsOfANewSession() throws Exception {
        HttpResponse<String> created = post("/api/sessions", "{\"title\":\"t\",\"role\":\"builder\"}");
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.body()).contains("\"body\":{\"title\":\"t\",\"image\":\"bobcrew/bob-java:latest\","
                + "\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}")
            .as("only what the role names").doesNotContain("not-for-this-role");
        assertThat(created.headers().firstValue(ProxyController.MISSING_SECRETS_HEADER)).hasValue("NOT_SET_HERE");

        // on a named server too
        HttpResponse<String> routed = post("/api/servers/localhost/sessions", "{\"role\":\"builder\"}");
        assertThat(routed.body()).contains("\"uri\":\"/api/sessions\"").contains("secret-gh-token");

        // a role with a repository to clone
        assertThat(post("/api/sessions", "{\"role\":\"cloner\"}").body()).contains("\"body\":{\"repository\":"
                + "{\"url\":\"https://github.com/datastax/cassandra\",\"branch\":\"main\"}}");

        // the user may pick another repository or branch, or none, and may do so without a role
        assertThat(post("/api/sessions", "{\"role\":\"cloner\",\"repository\":{\"url\":\"https://github.com/o/r\","
                + "\"branch\":\"feature/x\"}}").body())
            .contains("\"body\":{\"repository\":{\"url\":\"https://github.com/o/r\",\"branch\":\"feature/x\"}}");
        assertThat(post("/api/sessions", "{\"role\":\"cloner\",\"repository\":{\"url\":\"https://github.com/o/r\"}}")
            .body()).as("the role's branch does not follow another repository")
            .contains("\"body\":{\"repository\":{\"url\":\"https://github.com/o/r\"}}");
        assertThat(post("/api/sessions", "{\"role\":\"cloner\",\"repository\":null}").body()).contains("\"body\":{}");
        assertThat(post("/api/sessions", "{\"repository\":{\"url\":\"https://github.com/o/r\"}}").body())
            .contains("\"body\":{\"repository\":{\"url\":\"https://github.com/o/r\"}}");
        for (String bad : new String[] {"{\"repository\":\"https://github.com/o/r\"}", "{\"repository\":{}}",
                "{\"repository\":{\"url\":\"http://github.com/o/r\"}}", "{\"repository\":{\"url\":\"file:///etc\"}}",
                "{\"repository\":{\"url\":\"https://user:pw@github.com/o/r\"}}",
                "{\"repository\":{\"url\":\"https://github.com/o/r\",\"branch\":\"--upload-pack=x\"}}",
                "{\"repository\":{\"url\":\"https://github.com/o/r\",\"branch\":\"a..b\"}}",
                "{\"repository\":{\"url\":\"https://github.com/o/r\",\"branch\":1}}",
                "{\"repository\":{\"url\":\"https://github.com/o/r\",\"directory\":\"x\"}}",
                "{\"role\":\"cloner\",\"repository\":{\"branch\":\"main\"}}"}) {
            assertThat(post("/api/sessions", bad).statusCode()).as(bad).isEqualTo(400);
        }

        // a role's capabilities are a default that the page's list replaces; its resources unless the page sends its own
        assertThat(post("/api/sessions", "{\"role\":\"power\"}").body())
            .contains("\"body\":{\"image\":\"bobcrew/bob-power:latest\",\"capabilities\":[\"docker\"],"
                    + "\"resources\":{\"memory\":\"8GB\",\"cpus\":2.0}}");
        assertThat(post("/api/sessions", "{\"role\":\"power\",\"capabilities\":[\"libvirt\"],"
                + "\"resources\":{\"cpus\":4}}").body())
            .contains("\"capabilities\":[\"libvirt\"]")
            .contains("\"resources\":{\"memory\":\"8GB\",\"cpus\":4}");
        assertThat(post("/api/sessions", "{\"role\":\"power\",\"capabilities\":[]}").body())
            .as("a role's capabilities can all be deselected")
            .contains("\"body\":{\"capabilities\":[],\"image\":\"bobcrew/bob-power:latest\",");
        // without a role the page may ask for them itself; the server decides
        assertThat(post("/api/sessions", "{\"capabilities\":[\"docker\"],\"resources\":{\"memory\":\"1GB\"}}").body())
            .contains("\"body\":{\"capabilities\":[\"docker\"],\"resources\":{\"memory\":\"1GB\"}}");
        for (String bad : new String[] {"{\"capabilities\":\"docker\"}", "{\"capabilities\":[1]}",
                "{\"resources\":{\"memory\":8}}", "{\"resources\":{\"cpus\":\"2\"}}", "{\"resources\":{\"disk\":\"1GB\"}}",
                "{\"resources\":[]}", "{\"maxCost\":\"5\"}", "{\"contextWindow\":2.5}",
                "{\"contextWindow\":\"270000\"}"}) {
            assertThat(post("/api/sessions", bad).statusCode()).as(bad).isEqualTo(400);
        }
        // and the agent's cost limit and context window, which the server checks
        assertThat(post("/api/sessions", "{\"maxCost\":2.5,\"contextWindow\":200000}").body())
            .contains("\"body\":{\"maxCost\":2.5,\"contextWindow\":200000}");
        assertThat(get("/api/roles").body()).contains("\"id\":\"power\"").contains("\"capabilities\":[\"docker\"]")
            .contains("\"memory\":\"8GB\"").contains("\"cpus\":2.0");

        // a role without image or env, and no role at all
        assertThat(post("/api/sessions", "{\"role\":\"qa-tester\"}").body()).contains("\"body\":{}");
        assertThat(post("/api/sessions", "{\"title\":\"plain\"}").body()).contains("\"body\":{\"title\":\"plain\"}");
        assertThat(post("/api/sessions", "").body()).contains("\"body\":{}");
    }

    @Test
    void thePageCannotChooseTheImageOrEnvironmentItself() throws Exception {
        for (String body : new String[] {"{\"image\":\"evil/image\"}", "{\"env\":{\"X\":\"1\"}}",
                "{\"secrets\":{\"X\":\"1\"}}", "{\"userProfile\":[]}", "{\"role\":\"builder\",\"secrets\":{}}",
                "{\"apiKey\":\"mine\"}", "{\"role\":\"builder\",\"apiKey\":null}",
                "{\"role\":\"builder\",\"env\":{}}"}) {
            HttpResponse<String> refused = post("/api/sessions", body);
            assertThat(refused.statusCode()).as(body).isEqualTo(400);
            assertThat(refused.body()).as(body).doesNotContain("\"method\"").doesNotContain("secret-gh-token");
        }
        HttpResponse<String> unknown = post("/api/sessions", "{\"role\":\"nope\"}");
        assertThat(unknown.statusCode()).isEqualTo(400);
        assertThat(unknown.body()).contains("No such role");
        assertThat(post("/api/sessions", "[1]").statusCode()).isEqualTo(400);
        assertThat(post("/api/sessions", "not json").statusCode()).isEqualTo(400);
        // the role list shows names, never values
        assertThat(get("/api/roles").body()).contains("\"secrets\":[\"GH_TOKEN\",\"NOT_SET_HERE\"]")
            .contains("\"image\":\"bobcrew/bob-java:latest\"").doesNotContain("secret-gh-token");
    }

    @Test
    void passesTheApiKeyOfTheSecretsFileWithEverySession() throws Exception {
        String before = Files.readString(secretsFile);
        Files.writeString(rolesDir.resolve("keyed.md"),
                "---\nname: Keyed\nsecrets: GH_TOKEN, BOB_API_KEY\n---\nWork.\n");
        try {
            Files.writeString(secretsFile, "{\"GH_TOKEN\": \"secret-gh-token\", \"BOB_API_KEY\": \"my-own-bob-key\"}");
            // whatever the role, and without one: as apiKey, never as one of the secrets
            HttpResponse<String> created = post("/api/sessions", "{\"title\":\"t\",\"role\":\"builder\"}");
            assertThat(created.body()).contains("\"body\":{\"title\":\"t\",\"apiKey\":\"my-own-bob-key\","
                    + "\"image\":\"bobcrew/bob-java:latest\",\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}");
            assertThat(post("/api/sessions", "{\"role\":\"qa-tester\"}").body())
                .contains("\"body\":{\"apiKey\":\"my-own-bob-key\"}");
            assertThat(post("/api/sessions", "").body()).contains("\"body\":{\"apiKey\":\"my-own-bob-key\"}");
            // a role that lists it gets it the same way, not as a file
            HttpResponse<String> keyed = post("/api/sessions", "{\"role\":\"keyed\"}");
            assertThat(keyed.body()).contains("\"body\":{\"apiKey\":\"my-own-bob-key\","
                    + "\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}");
            assertThat(keyed.headers().firstValue(ProxyController.MISSING_SECRETS_HEADER)).isEmpty();

            // without it in the file the server's key applies, and a role that lists it is told
            Files.writeString(secretsFile, before);
            HttpResponse<String> unkeyed = post("/api/sessions", "{\"role\":\"keyed\"}");
            assertThat(unkeyed.body()).contains("\"body\":{\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}");
            assertThat(unkeyed.headers().firstValue(ProxyController.MISSING_SECRETS_HEADER)).hasValue("BOB_API_KEY");
        } finally {
            Files.writeString(secretsFile, before);
            Files.delete(rolesDir.resolve("keyed.md"));
        }
    }

    @Test
    void refusesASecretsFileOthersCanRead() throws Exception {
        Files.setPosixFilePermissions(secretsFile, PosixFilePermissions.fromString("rw-r--r--"));
        try {
            HttpResponse<String> refused = post("/api/sessions", "{\"role\":\"builder\"}");
            assertThat(refused.statusCode()).isEqualTo(500);
            assertThat(refused.body()).contains("chmod 600").doesNotContain("\"method\"")
                .doesNotContain("secret-gh-token");
            // nor for a role without secrets: the file may hold the user's API key, which every session takes
            assertThat(post("/api/sessions", "{\"role\":\"qa-tester\"}").statusCode()).isEqualTo(500);
            // nor are a session's secrets refreshed from such a file
            HttpResponse<String> refresh = put("/api/sessions/with-secrets/secrets", "");
            assertThat(refresh.statusCode()).isEqualTo(500);
            assertThat(refresh.body()).contains("chmod 600").doesNotContain("\"method\"")
                .doesNotContain("secret-gh-token");
        } finally {
            Files.setPosixFilePermissions(secretsFile, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void restartsAndResumesWithTheSecretsFilesValues() throws Exception {
        String before = Files.readString(secretsFile);
        Files.writeString(userProfileDir.resolve(".resume-profile"), "from the profile");
        try {
            // a restart: the session's secrets again, nothing else
            HttpResponse<String> restarted = post("/api/sessions/with-secrets/restart", "");
            assertThat(restarted.statusCode()).as(restarted.body()).isEqualTo(200);
            assertThat(restarted.body()).contains("\"uri\":\"/api/sessions/with-secrets/restart\"")
                .contains("\"contentType\":\"application/json\"")
                .contains("\"body\":{\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}");
            assertThat(restarted.headers().firstValue(ProxyController.MISSING_SECRETS_HEADER)).hasValue("NOT_SET_HERE");
            // a session without secrets restarts with none, and needs no file
            assertThat(post("/api/sessions/no-secrets/restart", "").body()).contains("\"body\":{\"secrets\":{}}");

            // a resume: also the API key and the user profile files, as for a new session
            Files.writeString(secretsFile, "{\"GH_TOKEN\": \"secret-gh-token\", \"BOB_API_KEY\": \"my-own-bob-key\"}");
            HttpResponse<String> resumed = post("/api/servers/localhost/archives/archived/resume", "");
            assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(200);
            assertThat(resumed.body()).contains("\"uri\":\"/api/archives/archived/resume\"")
                .contains("\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"},\"apiKey\":\"my-own-bob-key\"")
                .contains("\"path\":\".resume-profile\"");

            // the page sends no values of its own
            for (String path : new String[] {"/api/sessions/with-secrets/restart", "/api/archives/archived/resume"}) {
                for (String body : new String[] {"{\"secrets\":{\"GH_TOKEN\":\"x\"}}", "{\"apiKey\":\"x\"}", "[]"}) {
                    HttpResponse<String> refused = post(path, body);
                    assertThat(refused.statusCode()).as(path + " " + body).isEqualTo(400);
                    assertThat(refused.body()).as(body).doesNotContain("\"method\"").doesNotContain("secret-gh-token");
                }
            }
            assertThat(post("/api/sessions/gone/restart", "").statusCode()).isEqualTo(404);
        } finally {
            Files.writeString(secretsFile, before);
            Files.delete(userProfileDir.resolve(".resume-profile"));
        }
    }

    @Test
    void refreshesASessionsSecretsFromTheSecretsFile() throws Exception {
        // the page sends nothing: the names are the session's, the values the file's
        HttpResponse<String> refreshed = put("/api/sessions/with-secrets/secrets", "");
        assertThat(refreshed.statusCode()).as(refreshed.body()).isEqualTo(200);
        assertThat(refreshed.body()).contains("\"method\":\"PUT\"")
            .contains("\"uri\":\"/api/sessions/with-secrets/secrets\"")
            .contains("\"contentType\":\"application/json\"")
            .contains("\"body\":{\"secrets\":{\"GH_TOKEN\":\"secret-gh-token\"}}")
            .as("only the session's secrets").doesNotContain("not-for-this-role");
        assertThat(refreshed.headers().firstValue(ProxyController.MISSING_SECRETS_HEADER)).hasValue("NOT_SET_HERE");

        // on a named server too
        HttpResponse<String> routed = put("/api/servers/localhost/sessions/with-secrets/secrets", "{}");
        assertThat(routed.body()).contains("\"uri\":\"/api/sessions/with-secrets/secrets\"")
            .contains("secret-gh-token");

        // the page cannot send values, or pick the names
        for (String body : new String[] {"{\"secrets\":{\"GH_TOKEN\":\"x\"}}", "{\"secrets\":{}}", "{\"names\":[\"UNUSED\"]}",
                "[]", "not json"}) {
            HttpResponse<String> refused = put("/api/sessions/with-secrets/secrets", body);
            assertThat(refused.statusCode()).as(body).isEqualTo(400);
            assertThat(refused.body()).as(body).doesNotContain("\"method\"").doesNotContain("secret-gh-token");
        }

        // nothing to send: said here, the server is not asked to replace anything
        HttpResponse<String> none = put("/api/sessions/no-secrets/secrets", "");
        assertThat(none.statusCode()).isEqualTo(400);
        assertThat(none.body()).contains("created without secrets").doesNotContain("\"method\"");
        HttpResponse<String> missing = put("/api/sessions/only-missing/secrets", "");
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(missing.body()).contains("NOT_SET_HERE").doesNotContain("\"method\"");

        // a session the user may not use is as the server says
        HttpResponse<String> gone = put("/api/sessions/gone/secrets", "");
        assertThat(gone.statusCode()).isEqualTo(404);
        assertThat(gone.body()).contains("No such session");
    }

    @Test
    void forwardsUserProfileFilesToUpstreamServer() throws Exception {
        Path m2Dir = Files.createDirectories(userProfileDir.resolve(".m2"));
        Path settings = Files.writeString(m2Dir.resolve("settings.xml"), "<settings/>");
        try {
            HttpResponse<String> response = post("/api/sessions", "{\"role\":\"builder\"}");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"userProfile\":[{\"path\":\".m2/settings.xml\"");
            assertThat(response.body()).contains(Base64.getEncoder().encodeToString("<settings/>".getBytes(StandardCharsets.UTF_8)));

            // also forwards for session without a role
            HttpResponse<String> noRole = post("/api/sessions", "{\"title\":\"my session\"}");
            assertThat(noRole.statusCode()).isEqualTo(200);
            assertThat(noRole.body()).contains("\"userProfile\":[{\"path\":\".m2/settings.xml\"");
        } finally {
            Files.deleteIfExists(settings);
            Files.deleteIfExists(m2Dir);
        }
    }

    @Test
    void streamsUploadsLargerThanOtherRequestsMayBe() throws Exception {
        byte[] content = new byte[3 * 1024 * 1024];
        new java.util.Random(7).nextBytes(content);
        HttpResponse<String> uploaded = browser.send(HttpRequest.newBuilder(uri("/api/sessions/abc/files?path=a%20b.bin"))
            .header("X-BobCrew", "1")
            .header("Content-Type", "application/octet-stream")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(content))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(uploaded.statusCode()).isEqualTo(201);
        assertThat(uploaded.body()).contains("\"method\":\"PUT\"", "\"uri\":\"/api/sessions/abc/files?path=a%20b.bin\"",
                "\"received\":" + content.length, "\"sum\":" + java.util.Arrays.hashCode(content));

        // other requests are still limited
        HttpResponse<String> large = browser.send(HttpRequest.newBuilder(uri("/api/sessions/abc/prompt"))
            .header("X-BobCrew", "1")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(content))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(large.statusCode()).isEqualTo(413);

        // and an upload needs the page's header like any change
        assertThat(browser.send(HttpRequest.newBuilder(uri("/api/sessions/abc/files?path=x"))
            .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[1]))
            .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("X-BobCrew", "1");
        if (body.isEmpty()) {
            request.PUT(HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body));
        }
        return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return browser.send(HttpRequest.newBuilder(uri(path))
            .header("X-BobCrew", "1")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void listsConfiguredServersAndRoutesByServerName() throws Exception {
        HttpResponse<String> servers = get("/api/servers");
        assertThat(servers.statusCode()).isEqualTo(200);
        assertThat(servers.body()).contains("\"name\":\"localhost\"")
            .contains("https://localhost:" + upstream.getAddress().getPort());

        HttpResponse<String> serverRouted = get("/api/servers/localhost/sessions");
        assertThat(serverRouted.statusCode()).isEqualTo(200);
        assertThat(serverRouted.body()).contains("\"method\":\"GET\"").contains("\"uri\":\"/api/sessions\"");

        HttpResponse<String> unknownServer = get("/api/servers/nonexistent/sessions");
        assertThat(unknownServer.statusCode()).isEqualTo(404);
        assertThat(unknownServer.body()).contains("Unknown server: nonexistent");
    }

    @Test
    void passesOnErrorsAndExplainsARejectedToken() throws Exception {
        HttpResponse<String> missing = get("/api/missing");
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("No such session");

        HttpResponse<String> rejected = get("/api/unauthorized");
        assertThat(rejected.statusCode()).isEqualTo(502);
        assertThat(rejected.body()).contains("rejected the configured token");
    }

    @Test
    void streamsEventsAsTheyArrive() throws Exception {
        HttpResponse<InputStream> response = browser.send(HttpRequest.newBuilder(uri("/api/sessions/abc/events"))
            .header("Last-Event-ID", "7")
            .build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        long start = System.nanoTime();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(lines.readLine()).isEqualTo("id: 1");
            assertThat(lines.readLine()).isEqualTo("data: first after 7");
            // the first event must not wait for the second, which comes 1.5 seconds later
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1200));
            assertThat(lines.lines().toList()).contains("data: second");
        }
    }

    @Test
    void refusesPathsOutsideTheApiAndUnmarkedChanges() throws Exception {
        assertThat(get("/api/%2e%2e/secret").statusCode()).isIn(400, 404);
        assertThat(get("/api/a;b").statusCode()).isIn(400, 404);
        HttpResponse<String> unmarked = browser.send(HttpRequest.newBuilder(uri("/api/sessions"))
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(unmarked.statusCode()).isEqualTo(403);
    }

    @Test
    void doesNotTrustAnUnknownCertificate() {
        // without the CA file the stand-in server's certificate is not trusted
        ServerConnection connection = new ServerConnection(new UiProperties(
                "https://localhost:" + upstream.getAddress().getPort(), TOKEN, null, null));
        assertThatThrownBy(() -> connection.client().send(
                HttpRequest.newBuilder(URI.create(connection.baseUri() + "/api/me")).build(),
                HttpResponse.BodyHandlers.ofString()))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("PKIX");
    }

    @Test
    void requiresHttpsAndAToken() {
        assertThatThrownBy(() -> new ServerConnection(new UiProperties("http://localhost:1", TOKEN, null, null)))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("https");
        assertThatThrownBy(() -> new ServerConnection(new UiProperties("https://localhost:1", " ", null, null)))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("token");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return browser.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }
}

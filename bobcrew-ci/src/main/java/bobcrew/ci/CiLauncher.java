package bobcrew.ci;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;

import tools.jackson.databind.JsonNode;

/**
 * {@code bobcrew-ci}: one bob-crew session for a CI job. It starts a server and a UI of their own (the jars as they
 * are, as child processes, configured on their command lines), creates the session through the UI as the job (its
 * token), sends the prompt, and prints the session's events until the agent is done: its turn over, no wake-up
 * pending. Then it archives the session into the output directory, stops both, and exits with a code that says how
 * the session ended ({@link CiOptions#USAGE}).
 *
 * <p>The server answers on the loopback interface only, with a throwaway certificate and JWT secret, approves
 * permission requests by itself and mounts the job's inputs read-only; the UI is the one way in from other machines,
 * over HTTPS, with the job's UI token. Key material lives in a temporary directory (mode 700) that is deleted at the
 * end; the output directory gets logs, events and the archive, and the UI token only if the launcher made it.
 */
public final class CiLauncher {

    static final int OK = 0;

    static final int FAILED = 1;

    static final int REFUSED = 2;

    static final int TIMED_OUT = 3;

    static final int SETUP = 4;

    static final int INTERRUPTED = 130;

    /** The user the session belongs to on the job's server. */
    static final String USER = "ci";

    static final String UI_TOKEN_ENV = "BOBCREW_CI_UI_TOKEN";

    private static final Duration STARTUP = Duration.ofMinutes(3);

    private static final Duration STOP = Duration.ofSeconds(30);

    private static final Pattern SECRET_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

    /** Why the launcher cannot go on; the message is for the job's log. */
    static final class SetupException extends Exception {

        SetupException(String message) {
            super(message);
        }
    }

    private final CiOptions options;

    private final Map<String, String> env;

    private final PrintStream out;

    private final List<Process> children = new ArrayList<>();

    private final SessionState state = new SessionState();

    private Path work;

    private UiClient ui;

    private volatile String sessionId;

    private boolean cleanedUp;

    CiLauncher(CiOptions options, Map<String, String> env, PrintStream out) {
        this.options = options;
        this.env = env;
        this.out = out;
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                StandardCharsets.UTF_8);
        System.exit(run(args, System.getenv(), out));
    }

    /** Runs a job; returns the exit code. A SIGTERM (Jenkins' Abort) archives and stops everything first. */
    static int run(String[] args, Map<String, String> env, PrintStream out) {
        CiOptions options;
        try {
            options = CiOptions.parse(args, env);
        } catch (CiOptions.UsageException e) {
            if (!e.getMessage().isEmpty()) {
                out.println("bobcrew-ci: " + e.getMessage());
            }
            out.print(CiOptions.USAGE);
            return e.getMessage().isEmpty() ? OK : SETUP;
        }
        CiLauncher launcher = new CiLauncher(options, env, out);
        Thread main = Thread.currentThread();
        Thread hook = new Thread(() -> {
            launcher.say("interrupted: archiving the session and stopping");
            main.interrupt();
            launcher.cleanUp(true);
            Runtime.getRuntime().halt(INTERRUPTED);
        }, "bobcrew-ci-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            return launcher.runJob();
        } finally {
            launcher.cleanUp(false);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // shutting down already: the hook ends the process
            }
        }
    }

    private int runJob() {
        try {
            setUp();
        } catch (SetupException e) {
            say("ERROR: " + e.getMessage());
            return SETUP;
        } catch (IOException | GeneralSecurityException e) {
            say("ERROR: " + e);
            return SETUP;
        } catch (InterruptedException e) {
            return INTERRUPTED;
        }
        try {
            return followJob();
        } catch (InterruptedException e) {
            return INTERRUPTED;
        } catch (IOException e) {
            say("ERROR: " + e.getMessage());
            return FAILED;
        }
    }

    // ---- setting up --------------------------------------------------------

    private void setUp() throws SetupException, IOException, GeneralSecurityException, InterruptedException {
        Path serverJar = jar(options.serverJar(), "bobcrew-server.jar");
        Path uiJar = jar(options.uiJar(), "bobcrew-ui.jar");
        if (!Files.isDirectory(options.configDir())) {
            throw new SetupException("--config-dir " + options.configDir() + " is not a directory");
        }
        for (Map.Entry<String, Path> input : options.inputs().entrySet()) {
            if (!Files.isDirectory(input.getValue())) {
                throw new SetupException("--input " + input.getKey() + ": " + input.getValue() + " is not a directory");
            }
            if (!Files.isReadable(input.getValue())) {
                say("warning: --input " + input.getKey() + ": " + input.getValue() + " is not readable by this user; "
                        + "the agent (uid 1000 in its container) may not read it either");
            }
        }
        if (options.role() != null && !Files.isRegularFile(options.configDir().resolve("roles")
                .resolve(options.role() + ".md"))) {
            throw new SetupException("No role " + options.role() + " in " + options.configDir().resolve("roles"));
        }
        Files.createDirectories(options.outputDir().resolve("logs"));
        // key material: never in the output directory, which CI jobs archive
        work = Files.createTempDirectory("bobcrew-ci-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));

        String uiToken = env.get(UI_TOKEN_ENV);
        String tokenWhere;
        if (uiToken != null && !uiToken.isBlank()) {
            if (uiToken.strip().length() < 32) {
                throw new SetupException(UI_TOKEN_ENV + " is too short (at least 32 characters)");
            }
            uiToken = uiToken.strip();
            tokenWhere = "$" + UI_TOKEN_ENV;
        } else {
            uiToken = random(32);
            Path published = options.outputDir().resolve("ui-token");
            Files.deleteIfExists(published);
            privateFile(published, uiToken + "\n");
            tokenWhere = published.toString();
        }
        privateFile(work.resolve("ui.token"), uiToken + "\n");
        privateFile(work.resolve("jwt.secret"), random(48) + "\n");

        Certificates.Pem serverTls = Certificates.selfSigned(work, "server", List.of("localhost", "127.0.0.1"));
        String uiHost = options.uiHost() != null ? options.uiHost() : localHostName();
        Certificates.Pem uiTls;
        String fingerprint = null;
        if (options.uiCert() != null) {
            uiTls = new Certificates.Pem(options.uiCert(), options.uiKey());
        } else {
            List<String> names = new ArrayList<>(List.of(uiHost, "localhost", "127.0.0.1"));
            if (!wildcard(options.uiAddress()) && !names.contains(options.uiAddress())) {
                names.add(options.uiAddress());
            }
            uiTls = Certificates.selfSigned(work, "ui", names);
            Path published = options.outputDir().resolve("ui-cert.pem");
            Files.copy(uiTls.certificate(), published, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            fingerprint = Certificates.fingerprint(uiTls.certificate());
        }

        String serverToken = issueToken(serverJar);
        privateFile(work.resolve("server.token"), serverToken + "\n");
        Path roles = roles();
        int serverPort = freePort();

        Map<String, String> server = new LinkedHashMap<>();
        server.put("server.address", "127.0.0.1");
        server.put("server.port", Integer.toString(serverPort));
        server.put("bobcrew.tls.certificate", "file:" + serverTls.certificate());
        server.put("bobcrew.tls.private-key", "file:" + serverTls.privateKey());
        server.put("bobcrew.auth.jwt-secret-file", work.resolve("jwt.secret").toString());
        server.put("bobcrew.auth.oidc.issuer-uri", "");
        server.put("bobcrew.max-sessions", "1");
        server.put("bobcrew.max-sessions-per-user", "1");
        server.put("bobcrew.idle-timeout", "0");
        server.put("bobcrew.admin-users", "");
        server.put("bobcrew.archive.dir", options.outputDir().resolve("archive").toString());
        server.put("bobcrew.permissions.auto-approve", "true");
        server.put("bobcrew.docker.instance-id", "ci-" + random(6));
        server.put("bobcrew.docker.allowed-mounts", String.join(",", options.inputs().values().stream()
            .map(Path::toString).toList()));
        if (options.image() != null) {
            String allowed = env.getOrDefault("BOBCREW_ALLOWED_IMAGES", "bobcrew/*");
            server.put("bobcrew.docker.allowed-images", allowed.isBlank() ? options.image() : allowed + "," + options.image());
        }
        for (String property : options.serverProperties()) {
            int equals = property.indexOf('=');
            server.put(property.substring(0, equals), property.substring(equals + 1));
        }
        start("server", List.of("-jar", serverJar.toString()), server);

        Map<String, String> uiSettings = new LinkedHashMap<>();
        uiSettings.put("server.address", options.uiAddress());
        uiSettings.put("server.port", Integer.toString(options.uiPort()));
        uiSettings.put("server.ssl.certificate", "file:" + uiTls.certificate());
        uiSettings.put("server.ssl.certificate-private-key", "file:" + uiTls.privateKey());
        uiSettings.put("bobcrew.ui.server-url", "https://127.0.0.1:" + serverPort);
        uiSettings.put("bobcrew.ui.token", "");
        uiSettings.put("bobcrew.ui.token-file", work.resolve("server.token").toString());
        uiSettings.put("bobcrew.ui.ca-file", serverTls.certificate().toString());
        uiSettings.put("bobcrew.ui.oidc.issuer-uri", "");
        uiSettings.put("bobcrew.ui.roles-dir", roles.toString());
        uiSettings.put("bobcrew.ui.secrets-file", options.configDir().resolve("secrets.json").toString());
        uiSettings.put("bobcrew.ui.user-profile-dir", options.configDir().resolve("user-profile").toString());
        uiSettings.put("bobcrew.ui.ci.enabled", "true");
        uiSettings.put("bobcrew.ui.ci.token-file", work.resolve("ui.token").toString());
        uiSettings.put("bobcrew.ui.ci.hosts", uiHost);
        uiSettings.put("bobcrew.ui.ci.inputs", String.join(",", options.inputs().entrySet().stream()
            .map(input -> input.getKey() + "=" + input.getValue()).toList()));
        // a home of its own: the UI must not read the machine user's ~/.bobcrew/ui.properties (other servers)
        Path home = Files.createDirectory(work.resolve("home"));
        start("ui", List.of("-Duser.home=" + home, "-jar", uiJar.toString()), uiSettings);

        String connectHost = options.uiCert() != null ? uiHost
                : wildcard(options.uiAddress()) || loopback(options.uiAddress()) ? "127.0.0.1" : options.uiAddress();
        SSLContext trust = Certificates.trusting(uiTls.certificate());
        ui = new UiClient(URI.create("https://" + hostInUrl(connectHost) + ":" + options.uiPort()), trust, uiToken);
        awaitReady();
        say("bob-crew CI session UI: https://" + hostInUrl(uiHost) + ":" + options.uiPort() + "/  (log in with the "
                + "token in " + tokenWhere + ")");
        if (fingerprint != null) {
            say("UI certificate (self-signed, also in " + options.outputDir().resolve("ui-cert.pem") + ") SHA-256: "
                    + fingerprint);
        }
    }

    /** The jar given, or the one in {@code lib/} next to the launcher's own. */
    private static Path jar(Path given, String name) throws SetupException {
        Path jar = given;
        if (jar == null) {
            try {
                Path self = Path.of(CiLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                jar = self.getParent().resolve(name);
            } catch (Exception e) {
                throw new SetupException("Cannot find " + name + "; give its path");
            }
        }
        if (!Files.isRegularFile(jar)) {
            throw new SetupException(jar + " does not exist; give --server-jar and --ui-jar, or run the launcher from "
                    + "its distribution's lib/");
        }
        return jar;
    }

    /**
     * The roles the UI reads: the configuration's, for {@code --role}; otherwise one made from the options, with the
     * image and every secret of secrets.json (the repository goes with the request).
     */
    private Path roles() throws IOException, SetupException {
        if (options.role() != null) {
            return options.configDir().resolve("roles");
        }
        Path roles = Files.createDirectory(work.resolve("roles"));
        StringBuilder manifest = new StringBuilder("---\nname: CI job\n");
        if (options.image() != null) {
            manifest.append("image: ").append(options.image()).append('\n');
        }
        TreeSet<String> names = new TreeSet<>();
        Path secrets = options.configDir().resolve("secrets.json");
        if (Files.isRegularFile(secrets)) {
            JsonNode root;
            try {
                root = UiClient.JSON.readTree(Files.readAllBytes(secrets));
            } catch (RuntimeException e) {
                throw new SetupException(secrets + " is not valid JSON");
            }
            root.propertyNames().stream()
                .filter(name -> SECRET_NAME.matcher(name).matches() && !name.equals("BOB_API_KEY"))
                .forEach(names::add);
        }
        if (!names.isEmpty()) {
            manifest.append("secrets: ").append(String.join(", ", names)).append('\n');
        }
        manifest.append("---\nCI job\n");
        Files.writeString(roles.resolve("ci.md"), manifest);
        return roles;
    }

    private String issueToken(Path serverJar) throws IOException, InterruptedException, SetupException {
        Process process = new ProcessBuilder(java(), "-jar", serverJar.toString(), "issue-token", "--user", USER,
                "--ttl", "30d", "--secret-file", work.resolve("jwt.secret").toString())
            .redirectError(ProcessBuilder.Redirect.appendTo(options.outputDir().resolve("logs/server.log").toFile()))
            .start();
        String token = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0 || token.isEmpty()) {
            throw new SetupException("The server could not issue its token; see " + options.outputDir()
                    .resolve("logs/server.log"));
        }
        return token;
    }

    /** Starts a child with the settings as {@code --name=value} arguments, which win over its environment. */
    private void start(String name, List<String> jvm, Map<String, String> settings) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(java());
        command.addAll(jvm);
        settings.forEach((key, value) -> command.add("--" + key + "=" + value));
        Path log = options.outputDir().resolve("logs/" + name + ".log");
        Process process = new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
            .start();
        synchronized (this) {
            children.add(process);
        }
    }

    /** Waits for the UI to answer, and the server behind it. */
    private void awaitReady() throws SetupException, InterruptedException {
        Instant deadline = Instant.now().plus(STARTUP);
        String last = "no answer";
        while (Instant.now().isBefore(deadline)) {
            synchronized (this) {
                for (Process child : children) {
                    if (!child.isAlive()) {
                        String name = children.indexOf(child) == 0 ? "server" : "ui";
                        throw new SetupException("The " + name + " stopped while starting (exit code "
                                + child.exitValue() + "). The end of " + options.outputDir().resolve("logs/" + name
                                + ".log") + ":\n" + tail(options.outputDir().resolve("logs/" + name + ".log"), 15));
                    }
                }
            }
            try {
                JsonNode me = ui.call("GET", "/me", null, Duration.ofSeconds(10));
                if (me != null && USER.equals(me.path("user").asString(""))) {
                    return;
                }
            } catch (IOException e) {
                last = e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new SetupException("The server and the UI did not start in " + STARTUP.toMinutes() + " minutes (" + last
                + "); see " + options.outputDir().resolve("logs"));
    }

    // ---- the job -----------------------------------------------------------

    private int followJob() throws IOException, InterruptedException {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("role", options.role() != null ? options.role() : "ci");
        create.put("title", options.title());
        if (options.repository() != null) {
            Map<String, String> repository = new LinkedHashMap<>();
            repository.put("url", options.repository());
            if (options.branch() != null) {
                repository.put("branch", options.branch());
            }
            create.put("repository", repository);
        }
        Instant started = Instant.now();
        JsonNode session;
        try {
            // creation clones the repository: it may take minutes
            session = ui.call("POST", "/sessions", create, Duration.ofMinutes(15));
        } catch (UiClient.CallException e) {
            say("ERROR: the session could not be created: " + e.getMessage());
            return FAILED;
        }
        sessionId = session.path("id").asString();
        say("session " + sessionId + " started (image " + session.path("image").asString("?") + ")");

        ConsoleRenderer renderer = new ConsoleRenderer(this::say, options.showThoughts(), options.showToolOutput());
        Path events = options.outputDir().resolve("events.ndjson");
        Files.deleteIfExists(events);
        Thread follower = Thread.ofVirtual().name("bobcrew-ci-events").start(() -> follow(renderer, events));
        try {
            ui.call("POST", "/sessions/" + UiClient.encode(sessionId) + "/prompt", Map.of("text", options.prompt()),
                    Duration.ofMinutes(2));
            if (!options.linger().isZero()) {
                say("once the agent is done, the UI stays up for " + options.linger() + " of quiet");
            }
            Instant deadline = options.timeout() == null ? null : started.plus(options.timeout());
            SessionState.Outcome outcome = state.awaitDone(deadline, options.linger());
            if (outcome == null) {
                say("timeout: the job ran for " + options.timeout() + "; stopping the agent");
                return TIMED_OUT;
            }
            return switch (outcome.ending()) {
                case FAILED -> {
                    say("the session failed");
                    yield FAILED;
                }
                case CLOSED, DONE -> {
                    String reason = outcome.stopReason();
                    say("done: the agent's last turn ended with " + (reason == null ? "no turn" : reason));
                    yield "end_turn".equals(reason) ? OK : "refusal".equals(reason) ? REFUSED : FAILED;
                }
            };
        } finally {
            renderer.flush();
            follower.interrupt();
        }
    }

    /** Reads the session's events, again after a dropped connection, until the session is closed. */
    private void follow(ConsoleRenderer renderer, Path file) {
        while (!Thread.currentThread().isInterrupted() && !state.closed()) {
            try {
                ui.events(sessionId, state.lastSeq(), event -> {
                    try {
                        Files.write(file, (UiClient.JSON.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8),
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } catch (IOException e) {
                        // the console still has it
                    }
                    synchronized (out) {
                        renderer.render(event);
                    }
                    state.apply(event);
                });
                synchronized (out) {
                    renderer.flush();
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {
                if (state.closed() || Thread.currentThread().isInterrupted()) {
                    return;
                }
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ---- the end -----------------------------------------------------------

    /**
     * Stops the agent if it is working, archives the session into the output directory, stops the server and the UI,
     * and deletes the key material. Once only, from the end of {@link #run} or from the shutdown hook.
     */
    synchronized void cleanUp(boolean interrupted) {
        if (cleanedUp) {
            return;
        }
        cleanedUp = true;
        Thread.interrupted();
        String id = sessionId;
        if (id != null && !state.closed() && ui != null) {
            String path = "/sessions/" + UiClient.encode(id);
            try {
                if (state.running() || interrupted) {
                    ui.call("POST", path + "/cancel", null, Duration.ofSeconds(30));
                }
            } catch (IOException | InterruptedException e) {
                // archived as it is
            }
            try {
                ui.call("DELETE", path + "?archive=true", null, Duration.ofMinutes(2));
                say("session archived in " + options.outputDir().resolve("archive").resolve(id));
            } catch (IOException | InterruptedException e) {
                say("warning: the session could not be archived: " + e.getMessage());
            }
        }
        List<Process> running;
        synchronized (this) {
            running = new ArrayList<>(children);
        }
        // the UI first: it holds the event streams of the server
        for (Process child : running.reversed()) {
            child.destroy();
        }
        for (Process child : running) {
            try {
                if (!child.waitFor(STOP.toSeconds(), TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                }
            } catch (InterruptedException e) {
                child.destroyForcibly();
            }
        }
        if (work != null) {
            try (Stream<Path> files = Files.walk(work)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (IOException e) {
                say("warning: could not delete " + work);
            }
        }
    }

    // ---- helpers -----------------------------------------------------------

    void say(String line) {
        synchronized (out) {
            out.println(line);
            out.flush();
        }
    }

    /** The last lines of a log, for the job's console. */
    private static String tail(Path log, int lines) {
        try {
            List<String> all = Files.readAllLines(log, StandardCharsets.UTF_8);
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException | RuntimeException e) {
            return "(unreadable)";
        }
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static String random(int bytes) {
        byte[] value = new byte[bytes];
        new SecureRandom().nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private static void privateFile(Path path, String content) throws IOException {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (OutputStream file = Files.newOutputStream(path)) {
            file.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getCanonicalHostName();
        } catch (UnknownHostException e) {
            return "localhost";
        }
    }

    private static boolean wildcard(String address) {
        return address.equals("0.0.0.0") || address.equals("::") || address.equals("[::]");
    }

    private static boolean loopback(String address) {
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static String hostInUrl(String host) {
        return host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
    }
}

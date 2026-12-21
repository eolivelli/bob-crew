package bobcrew.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The launcher end to end: the distribution's server and UI jars, the fake agent in Docker, from the command line to
 * the exit code. It uses the fake agent's image that bobcrew-server's tests build ({@code bobcrew-fake-agent:test}),
 * so it runs after them (in {@code mvn install}); without Docker or that image it is skipped, unless
 * {@code BOBCREW_REQUIRE_DOCKER=true}.
 */
class CiLauncherIT {

    private static final String IMAGE = "bobcrew-fake-agent:test";

    private static DockerClient docker;

    @TempDir
    Path directory;

    @BeforeAll
    static void docker() {
        String reason = null;
        try {
            var config = DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(System.getenv().getOrDefault("DOCKER_HOST", "unix:///var/run/docker.sock"))
                .withApiVersion("1.44")
                .build();
            docker = DockerClientImpl.getInstance(config, new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost()).connectionTimeout(Duration.ofSeconds(5)).build());
            docker.inspectImageCmd(IMAGE).exec();
        } catch (NotFoundException e) {
            reason = IMAGE + " is not built (bobcrew-server's tests build it)";
        } catch (RuntimeException e) {
            reason = "No Docker daemon: " + e.getMessage();
        }
        if (reason != null && Boolean.parseBoolean(System.getenv("BOBCREW_REQUIRE_DOCKER"))) {
            throw new IllegalStateException(reason);
        }
        Assumptions.assumeTrue(reason == null, reason);
    }

    @Test
    void runsTheSessionWithItsSecretsAndInputsAndPrintsIt() throws Exception {
        Path inputs = Files.createDirectories(directory.resolve("in/data"));
        Files.writeString(inputs.resolve("hello.txt"), "input-content-42\n");
        for (Path path : List.of(directory, directory.resolve("in"), inputs)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Files.setPosixFilePermissions(inputs.resolve("hello.txt"), PosixFilePermissions.fromString("rw-r--r--"));
        Run run = run("shell: cat /opt/inputs/data/hello.txt; ls /run/bobcrew/secrets", "--input", "data=" + inputs);

        assertThat(run.exitCode).as(run.output).isEqualTo(CiLauncher.OK);
        assertThat(run.output).contains(">> prompt (ci):", "read-only inputs: /opt/inputs/data", "input-content-42",
                "GH_TOKEN", "== turn ended: end_turn", "done: the agent's last turn ended with end_turn",
                "bob-crew CI session UI: https://localhost:", "UI certificate (self-signed");
        Path output = directory.resolve("out");
        String token = Files.readString(output.resolve("ui-token")).strip();
        assertThat(Files.getPosixFilePermissions(output.resolve("ui-token")))
            .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(run.output).doesNotContain(token, "gh-secret-value");
        assertThat(Files.readAllLines(output.resolve("events.ndjson"))).anyMatch(line -> line.contains("\"turn_end\""));
        String sessionId = run.output.replaceAll("(?s).*session ([0-9a-f-]{36}) started.*", "$1");
        assertThat(output.resolve("archive").resolve(sessionId).resolve("info.json")).exists();
        assertThat(Files.readString(output.resolve("logs/server.log"))).doesNotContain(token, "gh-secret-value");
        assertNoContainerLeft(sessionId);
    }

    @Test
    void approvesToolsByItselfAndStopsTheAgentAtTheTimeout() throws Exception {
        Run run = run("use a tool, then go slow", "--timeout", "20s");
        assertThat(run.exitCode).as(run.output).isEqualTo(CiLauncher.TIMED_OUT);
        assertThat(run.output).contains("permission: Run `echo hello` -> approved automatically (allow-always)",
                "tool done: Run `echo hello`", "timeout: the job ran for PT20S", "session archived in");
    }

    @Test
    void aSessionWhoseAgentDiesFailsTheJob() throws Exception {
        Run run = run("crash");
        assertThat(run.exitCode).as(run.output).isEqualTo(CiLauncher.FAILED);
        assertThat(run.output).contains("status: failed", "the session failed");
    }

    private record Run(int exitCode, String output) {
    }

    private Run run(String prompt, String... extra) throws Exception {
        Path config = Files.createDirectories(directory.resolve("config"));
        Path secrets = config.resolve("secrets.json");
        if (!Files.exists(secrets)) {
            Files.writeString(secrets, "{\"GH_TOKEN\": \"gh-secret-value\"}");
            Files.setPosixFilePermissions(secrets, PosixFilePermissions.fromString("rw-------"));
        }
        Path lib = Path.of(System.getProperty("bobcrew.ci.lib"));
        List<String> args = new ArrayList<>(List.of("--config-dir", config.toString(), "--prompt", prompt,
                "--image", IMAGE, "--ui-address", "127.0.0.1", "--ui-port", Integer.toString(freePort()),
                "--ui-host", "localhost", "--output-dir", directory.resolve("out").toString(),
                "--server-jar", lib.resolve("bobcrew-server.jar").toString(),
                "--ui-jar", lib.resolve("bobcrew-ui.jar").toString(),
                "--server-property", "bobcrew.agent.command=java,-jar,/opt/fake-agent.jar",
                "--server-property", "bobcrew.docker.memory-limit=512MB",
                "--server-property", "bobcrew.docker.stop-timeout=1s"));
        if (!List.of(extra).contains("--timeout")) {
            args.addAll(List.of("--timeout", "3m"));
        }
        args.addAll(List.of(extra));
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                captured.write(b);
                System.out.write(b);
            }
        }, true, StandardCharsets.UTF_8);
        int code = CiLauncher.run(args.toArray(String[]::new), Map.of(), out);
        out.flush();
        return new Run(code, captured.toString(StandardCharsets.UTF_8));
    }

    private static void assertNoContainerLeft(String sessionId) {
        assertThat(docker.listContainersCmd().withShowAll(true)
            .withLabelFilter(Map.of("bobcrew.session", sessionId)).exec()).isEmpty();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}

package bobcrew.server;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.BlkioStatEntry;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.CpuStatsConfig;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.MemoryStatsConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.SELContext;
import com.github.dockerjava.api.model.Statistics;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The server's only connection to Docker: creates, attaches to, inspects and removes the containers that
 * run the agents. Every container it creates carries {@link #LABEL_MANAGED} and {@link #LABEL_INSTANCE},
 * which is how containers left behind by an earlier run of this server (one killed with -9, say) are
 * recognised and removed at startup.
 *
 * <p>Containers get no host directories (but the read-only {@link Inputs} a server allows), no host environment and
 * no capabilities; they run as a fixed
 * non-root user, on a network of their own where they cannot reach one another. Images are never pulled: one that is not on the Docker host is refused, so what can run is
 * decided by whoever manages that host.
 *
 * <p>The exception is a session with {@link Capabilities} (allowed by the server, and asked for at creation),
 * whose agent runs Docker or virtual machines of its own: its container is privileged and starts as root, so
 * that the image's entrypoint can start the daemons named in {@code BOBCREW_CAPABILITIES}, and gets
 * {@code BOBCREW_AGENT_USER} to drop to before the agent starts. Whoever drives such a session can become root
 * on the Docker host.
 */
@Component
class DockerRuntime implements Closeable {

    /** The agent's working directory inside every container. */
    static final String WORKSPACE = "/opt/workspace";

    /**
     * Where a session's secrets are, one file per secret named after it: a tmpfs (memory, not a host directory)
     * owned by the session's user, gone with the container. The entrypoint waits for {@link #SECRETS_READY} in it.
     */
    static final String SECRETS_DIR = "/run/bobcrew/secrets";

    /**
     * Where {@code bobcrew-wakeup} leaves the agent's wake-up requests ({@code *.req}) and reads the server's
     * {@link #WAKEUP_STATE}: a tmpfs owned by the session's user, like {@link #SECRETS_DIR}.
     */
    static final String WAKEUPS_DIR = "/run/bobcrew/wakeups";

    /** What the server last applied of the wake-ups, for {@code bobcrew-wakeup --list}. */
    static final String WAKEUP_STATE = "state";

    /** Written last into {@link #SECRETS_DIR}, so the entrypoint knows every secret is there. */
    static final String SECRETS_READY = ".ready";

    /** The session's user as {@code uid[:gid]}, numbers only: tmpfs ownership needs them. */
    private static final Pattern NUMERIC_USER = Pattern.compile("([0-9]+)(?::([0-9]+))?");

    static final String LABEL_MANAGED = "bobcrew.managed";

    static final String LABEL_INSTANCE = "bobcrew.instance";

    static final String LABEL_SESSION = "bobcrew.session";

    static final String LABEL_OWNER = "bobcrew.owner";

    static final String LABEL_CAPABILITIES = "bobcrew.capabilities";

    /** The network sessions join unless configured otherwise; created at startup if missing. */
    static final String DEFAULT_NETWORK = "bobcrew";

    /** Docker's own networks, which give sessions either a shared bridge or no isolation at all. */
    private static final Set<String> BUILT_IN_NETWORKS = Set.of("bridge", "host", "none", "default");

    /** Docker's bridge option that, when false, stops containers on the network from reaching one another. */
    static final String ICC_OPTION = "com.docker.network.bridge.enable_icc";

    static final Pattern IMAGE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,254}");

    private static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,62}");

    private static final Logger log = LoggerFactory.getLogger(DockerRuntime.class);

    /** What a session's container is made of. */
    record ContainerSpec(String sessionId, String owner, String image, Map<String, String> env,
            List<String> capabilities, Resources resources, AgentSettings agentSettings, List<Inputs.Input> inputs) {

        ContainerSpec {
            inputs = inputs == null ? List.of() : List.copyOf(inputs);
        }

        /** Any capability needs a privileged container. */
        boolean privileged() {
            return !capabilities.isEmpty();
        }

        @Override
        public String toString() {
            // the values may be secrets: names only
            return "ContainerSpec[session=" + sessionId + ", owner=" + owner + ", image=" + image + ", env="
                    + env.keySet() + ", capabilities=" + capabilities + ", resources=" + resources + ", agentSettings="
                    + agentSettings + ", inputs=" + inputs + "]";
        }
    }

    /** A file read out of a container; closing it closes the stream from Docker. */
    record ContainerFile(String name, long size, InputStream content) implements Closeable {

        @Override
        public void close() throws IOException {
            content.close();
        }
    }

    private final DockerClient client;

    private final BobCrewProperties.Docker settings;

    private final BobCrewProperties.Agent agent;

    /** Whether containers get {@link #WAKEUPS_DIR}: the agent may ask for wake-ups. */
    private final boolean wakeups;

    private final BobCrewProperties.Wakeups wakeupSettings;

    private final String secretsMountOptions;

    DockerRuntime(BobCrewProperties properties) {
        this.settings = properties.docker();
        this.agent = properties.agent();
        this.wakeups = properties.wakeups() != null && properties.wakeups().enabled();
        this.wakeupSettings = properties.wakeups();
        if (!INSTANCE_ID.matcher(settings.instanceId()).matches()) {
            throw new IllegalStateException("bobcrew.docker.instance-id must be letters, digits, '.', '_' or '-'");
        }
        String user = settings.user() == null ? "" : settings.user().strip();
        String uid = user.contains(":") ? user.substring(0, user.indexOf(':')) : user;
        if (uid.isEmpty() || uid.equals("0") || uid.equals("root")) {
            throw new IllegalStateException("bobcrew.docker.user must name a non-root user, as uid:gid");
        }
        java.util.regex.Matcher numeric = NUMERIC_USER.matcher(user);
        if (!numeric.matches()) {
            throw new IllegalStateException("bobcrew.docker.user must be numeric, as uid:gid (such as 1000:1000)");
        }
        this.secretsMountOptions = "rw,nosuid,nodev,noexec,size=4m,mode=0700,uid=" + numeric.group(1) + ",gid="
                + (numeric.group(2) != null ? numeric.group(2) : numeric.group(1));
        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
            .withDockerHost(settings.host())
            .withApiVersion(settings.apiVersion())
            .build();
        ApacheDockerHttpClient http = new ApacheDockerHttpClient.Builder()
            .dockerHost(config.getDockerHost())
            .sslConfig(config.getSSLConfig())
            // one long-lived attach connection per session, plus short calls
            .maxConnections(properties.maxSessions() * 2 + 20)
            .connectionTimeout(Duration.ofSeconds(10))
            .build();
        this.client = DockerClientImpl.getInstance(config, http);
        try {
            client.pingCmd().exec();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot reach the Docker daemon at " + settings.host() + ": "
                    + e.getMessage(), e);
        }
        log.info("Docker daemon at {} (instance id {}, default image {})", settings.host(), settings.instanceId(),
                settings.defaultImage());
        List<String> capabilities = Capabilities.allowed(properties.allowedCapabilities());
        if (!capabilities.isEmpty()) {
            log.warn("Sessions may ask for {}: their containers are privileged, and their users can become root on "
                    + "this Docker host", capabilities);
        }
        ensureNetwork();
        removeOrphans();
    }

    /**
     * Makes sure the sessions' network exists, creating it as a bridge on which containers cannot talk to one
     * another: a session must not reach another session's agent, files or services. Docker's built-in networks
     * are refused. A network that already exists is used as it is, with a warning if it lets containers talk.
     */
    private void ensureNetwork() {
        String name = settings.network() == null ? "" : settings.network().strip();
        if (name.isEmpty() || BUILT_IN_NETWORKS.contains(name) || name.startsWith("container:")) {
            throw new IllegalStateException("bobcrew.docker.network must name a network of its own (default "
                    + DEFAULT_NETWORK + "), not '" + name + "': Docker's built-in networks let sessions reach one "
                    + "another, or the host's network");
        }
        Network network;
        try {
            network = client.inspectNetworkCmd().withNetworkId(name).exec();
        } catch (NotFoundException e) {
            try {
                client.createNetworkCmd()
                    .withName(name)
                    .withDriver("bridge")
                    .withOptions(Map.of(ICC_OPTION, "false"))
                    .withLabels(Map.of(LABEL_MANAGED, "true"))
                    .exec();
                log.info("Created the Docker network {} for sessions (containers cannot reach one another)", name);
                return;
            } catch (ConflictException conflict) {
                // another server created it at the same moment
                network = client.inspectNetworkCmd().withNetworkId(name).exec();
            }
        }
        if ("bridge".equals(network.getDriver()) && (network.getOptions() == null
                || !"false".equals(network.getOptions().get(ICC_OPTION)))) {
            log.warn("The Docker network {} lets containers reach one another; sessions can talk to each other's "
                    + "containers. Recreate it with -o {}=false, or remove it and let the server create it", name,
                    ICC_OPTION);
        }
    }

    String defaultImage() {
        return settings.defaultImage();
    }

    /** The Docker host's memory and CPUs, as its daemon reports them. */
    record HostResources(long memoryBytes, int cpus) {
    }

    HostResources hostResources() {
        com.github.dockerjava.api.model.Info info = client.infoCmd().exec();
        return new HostResources(info.getMemTotal() == null ? 0 : info.getMemTotal(),
                info.getNCPU() == null ? 0 : info.getNCPU());
    }

    /**
     * Removes every container labelled as this server instance's: at startup they can only be left over
     * from an earlier run, whose sessions are gone.
     */
    void removeOrphans() {
        List<Container> orphans = client.listContainersCmd()
            .withShowAll(true)
            .withLabelFilter(Map.of(LABEL_MANAGED, "true", LABEL_INSTANCE, settings.instanceId()))
            .exec();
        for (Container orphan : orphans) {
            log.info("Removing container {} ({}) left by an earlier run", shortId(orphan.getId()),
                    orphan.getLabels() == null ? "?" : orphan.getLabels().get(LABEL_SESSION));
            removeQuietly(orphan.getId());
        }
    }

    /**
     * Creates (but does not start) the container for a session.
     * {@code spec}'s capabilities and resources must already be checked ({@link Capabilities}, {@link Resources}).
     * @param apiKey the Bob API key of this session, used in place of the server's; null for the server's. It is
     * the one credential that goes into the container's environment, since Bob reads it from nowhere else; it
     * is not part of {@code spec}, which lives as long as the session.
     * @throws ApiException 400 if the image is not on the Docker host, 502 if Docker refuses
     */
    String create(ContainerSpec spec, String apiKey) {
        if (!IMAGE.matcher(spec.image()).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid image name");
        }
        try {
            client.inspectImageCmd(spec.image()).exec();
        } catch (NotFoundException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The image " + spec.image()
                    + " is not present on the server; images are never pulled (see scripts/push-images.sh)");
        }
        List<String> env = new ArrayList<>();
        spec.env().forEach((name, value) -> env.add(name + "=" + value));
        String key = apiKey != null ? apiKey : agent.apiKey();
        if (key != null && !key.isBlank()) {
            env.add("BOB_API_KEY=" + key);
            env.add("BOBSHELL_API_KEY=" + key);
        }
        env.add("BOBCREW_SESSION_ID=" + spec.sessionId());
        env.add("BOBCREW_SECRETS_DIR=" + SECRETS_DIR);
        if (wakeups) {
            env.add("BOBCREW_WAKEUP_DIR=" + WAKEUPS_DIR);
            // so that bobcrew-wakeup refuses at once what the server would refuse when the turn ends
            env.add("BOBCREW_WAKEUP_MIN_INTERVAL=" + wakeupSettings.minInterval().toSeconds());
            env.add("BOBCREW_WAKEUP_MAX_DURATION=" + wakeupSettings.maxDuration().toSeconds());
        }
        if (!spec.inputs().isEmpty()) {
            // profile.d/30-bob-settings.sh lets Bob's file readers reach it (they refuse paths outside the workspace)
            env.add("BOBCREW_INPUTS_DIR=" + Inputs.DIR);
        }
        if (spec.agentSettings().maxCostText() != null) {
            // profile.d/30-bob-settings.sh puts it in Bob's settings (session.maxCost)
            env.add("BOBCREW_MAX_COST=" + spec.agentSettings().maxCostText());
        }
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(LABEL_MANAGED, "true");
        labels.put(LABEL_INSTANCE, settings.instanceId());
        labels.put(LABEL_SESSION, spec.sessionId());
        labels.put(LABEL_OWNER, spec.owner());
        HostConfig host = HostConfig.newHostConfig()
            .withInit(true)
            .withNetworkMode(settings.network().strip())
            .withAutoRemove(false)
            .withTmpFs(wakeups ? Map.of(SECRETS_DIR, secretsMountOptions, WAKEUPS_DIR, secretsMountOptions)
                    : Map.of(SECRETS_DIR, secretsMountOptions));
        if (spec.resources().memoryBytes() != null) {
            host.withMemory(spec.resources().memoryBytes());
        }
        if (spec.resources().cpus() != null) {
            host.withNanoCPUs(Math.round(spec.resources().cpus() * 1_000_000_000L));
        }
        if (settings.pidsLimit() > 0) {
            host.withPidsLimit(settings.pidsLimit());
        }
        if (!spec.inputs().isEmpty()) {
            if (spec.privileged()) {
                // Inputs.check refuses this already; a privileged root could mount them again read-write
                throw new IllegalStateException("inputs on a privileged session");
            }
            // read-only, and relabelled (shared) so that SELinux lets containers read them
            host.withBinds(spec.inputs().stream()
                .map(input -> new Bind(input.source().toString(), new Volume(input.target()), AccessMode.ro,
                        SELContext.shared))
                .toList());
        }
        String user;
        if (spec.privileged()) {
            // root only until the entrypoint has started the image's daemons; it then runs the agent as
            // BOBCREW_AGENT_USER (and refuses to start without it)
            user = "0:0";
            env.add("BOBCREW_AGENT_USER=" + settings.user());
            env.add("BOBCREW_CAPABILITIES=" + String.join(",", spec.capabilities()));
            labels.put(LABEL_CAPABILITIES, String.join(",", spec.capabilities()));
            host.withPrivileged(true);
        } else {
            user = settings.user();
            host.withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges"));
        }
        try {
            CreateContainerResponse created = client.createContainerCmd(spec.image())
                .withName("bobcrew-" + settings.instanceId() + "-" + spec.sessionId())
                .withCmd(agent.command())
                .withEnv(env)
                .withLabels(labels)
                .withUser(user)
                .withWorkingDir(WORKSPACE)
                .withTty(false)
                .withAttachStdin(true)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .withStdinOpen(true)
                // the agent's input ends when the server detaches: an ACP agent then exits
                .withStdInOnce(true)
                .withHostConfig(host)
                .exec();
            return created.getId();
        } catch (RuntimeException e) {
            log.warn("Creating a container from {} failed: {}", spec.image(), e.getMessage());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Docker could not create the container: " + e.getMessage());
        }
    }

    /**
     * Attaches to a created container's standard streams, waiting until the attachment is in place, so that
     * nothing the container writes after {@link #start} is missed.
     * @param stdin read by Docker and written to the container's standard input until it ends
     * @param frames receives the container's output, demultiplexed (the container has no TTY)
     */
    <T extends ResultCallback<Frame>> T attach(String containerId, InputStream stdin, T frames) {
        T callback = client.attachContainerCmd(containerId)
            .withStdIn(stdin)
            .withStdOut(true)
            .withStdErr(true)
            .withFollowStream(true)
            .exec(frames);
        return callback;
    }

    void start(String containerId) {
        client.startContainerCmd(containerId).exec();
    }

    /** Whether the container is still there (running or not). */
    boolean exists(String containerId) {
        try {
            client.inspectContainerCmd(containerId).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /** The container's exit code, or null if it is still running or gone. */
    Long exitCode(String containerId) {
        try {
            InspectContainerResponse.ContainerState state = client.inspectContainerCmd(containerId).exec().getState();
            return Boolean.TRUE.equals(state.getRunning()) ? null : state.getExitCodeLong();
        } catch (NotFoundException e) {
            return null;
        }
    }

    /** Stops the container (it gets {@code stop-timeout} to exit) and removes it with its anonymous volumes. */
    void remove(String containerId) {
        try {
            client.stopContainerCmd(containerId).withTimeout((int) Math.max(0, settings.stopTimeout().toSeconds())).exec();
        } catch (NotFoundException | NotModifiedException e) {
            // already gone, or already stopped
        } catch (RuntimeException e) {
            log.debug("Stopping container {} failed: {}", shortId(containerId), e.toString());
        }
        removeQuietly(containerId);
    }

    private void removeQuietly(String containerId) {
        try {
            client.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
        } catch (NotFoundException e) {
            // already gone
        } catch (RuntimeException e) {
            log.warn("Removing container {} failed: {}", shortId(containerId), e.toString());
        }
    }

    /**
     * Deletes everything inside the container's workspace, hidden files included, and keeps the directory.
     * {@code rm} removes symbolic links without following them.
     * @param asRoot run as the container's root rather than the session's user: in privileged sessions, the
     * agent's own containers leave files owned by root in the workspace, and root there gains nothing
     * @throws ApiException 500 if the command fails
     */
    void wipeWorkspace(String containerId, boolean asRoot) {
        int exit = exec(containerId, Duration.ofMinutes(2), asRoot ? "0:0" : settings.user(), null, List.of(),
                List.of("sh", "-c", "rm -rf -- " + WORKSPACE + "/* " + WORKSPACE + "/.[!.]* " + WORKSPACE + "/..?*"))
            .exitCode();
        if (exit != 0) {
            log.warn("Wiping the workspace of container {} exited with {}", shortId(containerId), exit);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "The workspace could not be wiped completely; see the server log");
        }
    }

    /** How an exec ended: its exit code (-1 if it did not finish) and the tail of what it printed. */
    record ExecResult(int exitCode, String output) {
    }

    /**
     * Runs a command in the container as {@code user} and waits for it.
     * @param stdin written to the command's standard input, or null for none. docker-java never closes the
     * command's input when this stream ends, so the command must know by itself how much to read
     * @param env extra environment variables, {@code NAME=value}
     */
    private ExecResult exec(String containerId, Duration timeout, String user, InputStream stdin, List<String> env,
            List<String> command) {
        return exec(containerId, timeout, user, stdin, env, command, 4096);
    }

    /** As above, keeping the last {@code outputLimit} bytes of the output. */
    private ExecResult exec(String containerId, Duration timeout, String user, InputStream stdin, List<String> env,
            List<String> command, int outputLimit) {
        OutputTail output = new OutputTail(outputLimit);
        try {
            ExecCreateCmdResponse exec = client.execCreateCmd(containerId)
                .withCmd(command.toArray(String[]::new))
                .withUser(user)
                .withWorkingDir(WORKSPACE)
                .withEnv(env)
                .withAttachStdin(stdin != null)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec();
            ResultCallback.Adapter<Frame> frames = new ResultCallback.Adapter<>() {
                @Override
                public void onNext(Frame frame) {
                    output.add(frame.getPayload());
                }
            };
            var start = client.execStartCmd(exec.getId());
            if (stdin != null) {
                start.withStdIn(stdin);
            }
            try (ResultCallback.Adapter<Frame> running = start.exec(frames)) {
                if (!running.awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    return new ExecResult(-1, output.text());
                }
            }
            // the output can end a moment before Docker records the exit code
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (true) {
                InspectExecResponse inspected = client.inspectExecCmd(exec.getId()).exec();
                if (!Boolean.TRUE.equals(inspected.isRunning()) && inspected.getExitCodeLong() != null) {
                    return new ExecResult(inspected.getExitCodeLong().intValue(), output.text());
                }
                if (System.nanoTime() > deadline) {
                    return new ExecResult(-1, output.text());
                }
                Thread.sleep(50);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExecResult(-1, output.text());
        } catch (IOException | RuntimeException e) {
            log.warn("Running a command in container {} failed: {}", shortId(containerId), e.toString());
            return new ExecResult(-1, output.text());
        }
    }

    /** Keeps the last bytes a command printed, for error messages. */
    private static final class OutputTail {

        private final int limit;

        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

        OutputTail(int limit) {
            this.limit = limit;
        }

        synchronized void add(byte[] payload) {
            if (payload == null) {
                return;
            }
            bytes.write(payload, 0, payload.length);
            if (bytes.size() > limit * 2) {
                byte[] all = bytes.toByteArray();
                bytes.reset();
                bytes.write(all, all.length - limit, limit);
            }
        }

        synchronized String text() {
            byte[] all = bytes.toByteArray();
            int from = Math.max(0, all.length - limit);
            return new String(all, from, all.length - from, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /**
     * Writes a file into the container as the session's user, creating its directory if needed and replacing
     * a file already there. Running as that user (rather than through Docker's archive API, which writes as
     * root) means the upload can only go where the agent itself could write. {@code path} must already be
     * checked by {@link ContainerPaths}; a symbolic link or a directory at that path is refused.
     * @param size the exact number of bytes {@code content} holds: the command reads that many and stops,
     * since docker-java does not close its input
     * @throws ApiException 400 if the path is a link or a directory, 500 if writing fails
     */
    void writeFile(String containerId, String path, InputStream content, long size, Duration timeout) {
        String script = """
                [ -L "$1" ] && exit 3
                [ -d "$1" ] && exit 4
                mkdir -p -- "$(dirname -- "$1")" || exit 5
                umask 022
                head -c "$2" > "$1" || exit 6
                [ "$(wc -c < "$1")" -eq "$2" ] || exit 7
                """;
        ExecResult result = exec(containerId, timeout, settings.user(), content, List.of(),
                List.of("sh", "-c", script, "bobcrew-upload", path, Long.toString(size)));
        switch (result.exitCode()) {
            case 0 -> {
            }
            case 3 -> throw new ApiException(HttpStatus.BAD_REQUEST, "The target is a symbolic link");
            case 4 -> throw new ApiException(HttpStatus.BAD_REQUEST, "The target is a directory");
            default -> {
                log.warn("Writing {} in container {} exited with {}: {}", path, shortId(containerId),
                        result.exitCode(), result.output().strip());
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "The file could not be written"
                        + (result.output().isBlank() ? "" : ": " + lastLine(result.output())));
            }
        }
    }

    /**
     * Writes the session's user profile files into /home/bob of the started container before the agent starts.
     * Each file goes through a unique temporary name in the target directory, so a file is never seen
     * half-written. The contents reach the container on an exec's standard input, never on a command line.
     *
     * @param files validated profile files with relative paths under /home/bob
     * @throws ApiException 500 if a file cannot be written; the contents are never logged
     */
    void writeUserProfile(String containerId, List<ProfileFile> files, Duration timeout) {
        if (files == null || files.isEmpty()) {
            return;
        }
        String script = """
                umask 077
                dir=$(dirname -- "$1")
                mkdir -p -- "$dir" || exit 4
                if [ -d "$1" ]; then
                    exit 8
                fi
                tmp=$(mktemp "$dir/profile.XXXXXX") || exit 5
                head -c "$2" > "$tmp" || { rm -f -- "$tmp"; exit 5; }
                if [ "$(wc -c < "$tmp")" -ne "$2" ]; then
                    rm -f -- "$tmp"
                    exit 6
                fi
                chmod "$3" "$tmp" && mv -f -- "$tmp" "$1" || { rm -f -- "$tmp"; exit 7; }
                """;
        for (ProfileFile file : files) {
            byte[] value = Base64.getDecoder().decode(file.contentBase64());
            String targetPath = "/home/bob/" + file.path();
            String mode = file.executable() ? "700" : "600";
            ExecResult result = exec(containerId, timeout, settings.user(), new java.io.ByteArrayInputStream(value),
                    List.of(), List.of("sh", "-c", script, "bobcrew-profile", targetPath,
                            Integer.toString(value.length), mode));
            if (result.exitCode() != 0) {
                log.warn("Writing profile file {} in container {} exited with {}", file.path(), shortId(containerId),
                        result.exitCode());
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "The user profile file " + file.path()
                        + " could not be given to the session");
            }
        }
    }

    /**
     * Writes the session's secrets into {@link #SECRETS_DIR} of the started container, one file per secret
     * readable only by the session's user, then {@link #SECRETS_READY}, which the entrypoint waits for before it
     * sets anything up or starts the agent. Each file goes through a temporary name, so a file is never seen
     * half-written. The values reach the container on an exec's standard input, never on a command line.
     *
     * <p>It also runs on a session whose agent is already at work, to replace secrets
     * ({@link AgentSession#refreshSecrets}). The agent is the same user and can write in that directory, so the
     * temporary name is a fresh one from {@code mktemp}, not one the agent could have put a link at, and the
     * rename replaces whatever is at the target instead of following it ({@code mv -T}: a link there is
     * replaced, a directory makes it fail). That keeps a new value out of places the agent prepared; it does
     * not keep it from the agent, which reads these files anyway.
     * @param secrets names already checked (they are file names here), values as given
     * @throws ApiException 500 if a file cannot be written; the values are never part of the message or the log
     */
    void writeSecrets(String containerId, Map<String, String> secrets, Duration timeout) {
        String script = """
                umask 077
                tmp=$(mktemp "$1.XXXXXX") || exit 5
                head -c "$2" > "$tmp" || { rm -f -- "$tmp"; exit 5; }
                if [ "$(wc -c < "$tmp")" -ne "$2" ]; then
                    rm -f -- "$tmp"
                    exit 6
                fi
                chmod 400 "$tmp" && mv -fT -- "$tmp" "$1" || { rm -f -- "$tmp"; exit 7; }
                """;
        for (Map.Entry<String, String> secret : secrets.entrySet()) {
            byte[] value = secret.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ExecResult result = exec(containerId, timeout, settings.user(), new java.io.ByteArrayInputStream(value),
                    List.of(), List.of("sh", "-c", script, "bobcrew-secret", SECRETS_DIR + "/" + secret.getKey(),
                            Integer.toString(value.length)));
            if (result.exitCode() != 0) {
                log.warn("Writing the secret {} in container {} exited with {}", secret.getKey(), shortId(containerId),
                        result.exitCode());
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "The secret " + secret.getKey()
                        + " could not be given to the session");
            }
        }
        ExecResult ready = exec(containerId, timeout, settings.user(), null, List.of(),
                List.of("touch", "--", SECRETS_DIR + "/" + SECRETS_READY));
        if (ready.exitCode() != 0) {
            log.warn("Marking the secrets of container {} ready exited with {}: {}", shortId(containerId),
                    ready.exitCode(), ready.output().strip());
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "The session's secrets could not be set up");
        }
    }

    /**
     * Runs the image's {@code profile.d} setup again, as the session's user: what an image derives from the
     * secrets when the container starts (bob-base sets git's {@code user.name} and {@code user.email} from
     * {@code GIT_USER_NAME} and {@code GIT_USER_EMAIL}) would otherwise keep the values of before a refresh.
     * It runs the entrypoint with a command that does nothing, as {@link #cloneRepository} runs it with git; an
     * image without an entrypoint has no such setup, and nothing is run.
     * @throws ApiException 500 if the setup fails
     */
    void applyProfile(String containerId, Duration timeout) {
        String[] entrypoint = client.inspectContainerCmd(containerId).exec().getConfig().getEntrypoint();
        if (entrypoint == null || entrypoint.length == 0) {
            return;
        }
        List<String> command = new ArrayList<>(List.of(entrypoint));
        command.add("true");
        ExecResult result = exec(containerId, timeout, settings.user(), null, List.of(), command);
        if (result.exitCode() != 0) {
            log.warn("Running the setup of container {} again exited with {}: {}", shortId(containerId),
                    result.exitCode(), result.output().strip());
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "The secrets were replaced, but the session's setup could not be run again with them");
        }
    }

    /**
     * Takes the agent's wake-up requests out of {@link #WAKEUPS_DIR}: each {@code *.req} file (regular files only,
     * oldest first by name, at most 20, 8 KB each) is read and deleted, as the session's user.
     * @return the files' contents, oldest first; empty if there are none or they cannot be read
     */
    List<String> takeWakeupRequests(String containerId, Duration timeout) {
        String script = """
                cd "$1" 2>/dev/null || exit 0
                n=0
                for f in *.req; do
                    [ -f "$f" ] && [ ! -L "$f" ] || continue
                    n=$((n + 1))
                    [ "$n" -le 20 ] || break
                    printf '\\036'
                    head -c 8192 -- "$f"
                    rm -f -- "$f"
                done
                """;
        ExecResult result = exec(containerId, timeout, settings.user(), null, List.of(),
                List.of("sh", "-c", script, "bobcrew-wakeups", WAKEUPS_DIR), 256 * 1024);
        if (result.exitCode() != 0) {
            log.warn("Reading the wake-up requests of container {} exited with {}", shortId(containerId),
                    result.exitCode());
            return List.of();
        }
        List<String> requests = new ArrayList<>();
        for (String part : result.output().split("\u001e")) {
            if (!part.isBlank()) {
                requests.add(part);
            }
        }
        return requests;
    }

    /**
     * Replaces {@link #WAKEUP_STATE} in {@link #WAKEUPS_DIR}. The agent is the same user and may have put anything
     * there, so the file is written to a fresh {@code mktemp} name and renamed over the target, as secrets are.
     */
    void writeWakeupState(String containerId, String text, Duration timeout) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String script = """
                umask 077
                tmp=$(mktemp "$1.XXXXXX") || exit 5
                head -c "$2" > "$tmp" && mv -fT -- "$tmp" "$1" || { rm -f -- "$tmp"; exit 7; }
                """;
        ExecResult result = exec(containerId, timeout, settings.user(), new java.io.ByteArrayInputStream(bytes),
                List.of(), List.of("sh", "-c", script, "bobcrew-wakeups", WAKEUPS_DIR + "/" + WAKEUP_STATE,
                        Integer.toString(bytes.length)));
        if (result.exitCode() != 0) {
            log.warn("Writing the wake-up state of container {} exited with {}", shortId(containerId),
                    result.exitCode());
        }
    }

    /**
     * Runs a wake-up's condition ({@code bobcrew-wakeup --until}) as the session's user, through the image's
     * entrypoint so that its {@code profile.d} setup applies, as for {@link #cloneRepository}. {@code timeout(1)}
     * ends it, and what it started, in time. The command is the agent's own, run with the agent's rights.
     * @return its exit code (-1 if it did not finish in time) and the tail of its output
     */
    ExecResult runCheck(String containerId, String command, Duration timeout) {
        List<String> argv = new ArrayList<>();
        String[] entrypoint = client.inspectContainerCmd(containerId).exec().getConfig().getEntrypoint();
        if (entrypoint != null) {
            argv.addAll(List.of(entrypoint));
        }
        argv.addAll(List.of("timeout", "-k", "5", Long.toString(Math.max(1, timeout.toSeconds())), "sh", "-c", command));
        ExecResult result = exec(containerId, timeout.plusSeconds(15), settings.user(), null, List.of(), argv);
        // timeout(1) exits 124 when the command ran out of time, 137 when it had to kill it
        return result.exitCode() == 124 || result.exitCode() == 137 ? new ExecResult(-1, result.output()) : result;
    }

    /**
     * Clones a repository into the workspace, shallow and with one branch, as the session's user. The command
     * runs through the image's entrypoint, so the image's {@code profile.d} setup applies: with bob-base, a
     * {@code GH_TOKEN} secret gives access to private GitHub repositories.
     * @throws ApiException 400 if git fails, with git's last line of output
     */
    void cloneRepository(String containerId, GitRepository repository, Duration timeout) {
        List<String> command = new ArrayList<>();
        String[] entrypoint = client.inspectContainerCmd(containerId).exec().getConfig().getEntrypoint();
        if (entrypoint != null) {
            command.addAll(List.of(entrypoint));
        }
        command.addAll(List.of("git", "clone", "--depth", "1", "--single-branch", "--no-tags"));
        if (repository.branch() != null) {
            command.addAll(List.of("--branch", repository.branch()));
        }
        command.addAll(List.of("--", repository.url(), repository.path()));
        ExecResult result = exec(containerId, timeout, settings.user(), null, List.of("GIT_TERMINAL_PROMPT=0"), command);
        if (result.exitCode() != 0) {
            log.warn("Cloning {} in container {} exited with {}: {}", repository.url(), shortId(containerId),
                    result.exitCode(), result.output().strip());
            String reason = result.exitCode() == -1 && result.output().isBlank() ? "it did not finish in time"
                    : lastLine(result.output());
            throw new ApiException(HttpStatus.BAD_REQUEST, "The repository " + repository.url()
                    + " could not be cloned: " + reason);
        }
    }

    private static String lastLine(String output) {
        String[] lines = output.strip().split("\\R");
        String last = lines.length == 0 ? "" : lines[lines.length - 1].strip();
        return last.length() > 300 ? last.substring(0, 300) + "…" : last;
    }

    /**
     * Opens one regular file of the container. {@code path} must already be checked by {@link ContainerPaths}.
     * Anything that is not a regular file, a symbolic link included, is refused, so that a link cannot reach
     * files outside the workspace.
     * @throws ApiException 404 if there is no such file, 400 if it is not a regular file
     */
    ContainerFile readFile(String containerId, String path) {
        InputStream archive;
        try {
            archive = client.copyArchiveFromContainerCmd(containerId, path).exec();
        } catch (NotFoundException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "File not found");
        }
        boolean handedOver = false;
        try {
            TarArchiveInputStream tar = new TarArchiveInputStream(archive);
            TarArchiveEntry entry = tar.getNextEntry();
            if (entry == null) {
                throw new ApiException(HttpStatus.NOT_FOUND, "File not found");
            }
            if (!entry.isFile() || entry.isSymbolicLink() || entry.isLink()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "The requested path is not a file");
            }
            String name = entry.getName();
            int slash = name.lastIndexOf('/');
            ContainerFile file = new ContainerFile(slash >= 0 ? name.substring(slash + 1) : name, entry.getSize(), tar);
            handedOver = true;
            return file;
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "The file could not be read from the container");
        } finally {
            if (!handedOver) {
                try {
                    archive.close();
                } catch (IOException e) {
                    // nothing to do
                }
            }
        }
    }

    /**
     * A snapshot of the container's resource use. Docker takes two samples for it, so it takes about a
     * second or two.
     * @throws ApiException 502 if Docker gives no figures
     */
    ContainerMetrics metrics(String containerId) {
        InspectContainerResponse inspected;
        try {
            inspected = client.inspectContainerCmd(containerId).exec();
        } catch (NotFoundException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "The session's container is gone");
        }
        AtomicReference<Statistics> sample = new AtomicReference<>();
        try (ResultCallback.Adapter<Statistics> callback = client.statsCmd(containerId)
            .withNoStream(true)
            .exec(new ResultCallback.Adapter<>() {
                @Override
                public void onNext(Statistics statistics) {
                    sample.compareAndSet(null, statistics);
                }
            })) {
            callback.awaitCompletion(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log.debug("Reading the stats of container {} failed: {}", shortId(containerId), e.toString());
        }
        Statistics stats = sample.get();
        if (stats == null) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Docker returned no statistics for the session's container");
        }
        InspectContainerResponse.ContainerState state = inspected.getState();
        Instant startedAt = parseInstant(state.getStartedAt());
        return new ContainerMetrics(shortId(containerId), inspected.getConfig().getImage(), state.getStatus(),
                startedAt, startedAt == null ? null : Duration.between(startedAt, Instant.now()).toSeconds(),
                cpuPercent(stats), memoryUsage(stats.getMemoryStats()),
                stats.getMemoryStats() == null ? null : stats.getMemoryStats().getLimit(),
                stats.getPidsStats() == null ? null : stats.getPidsStats().getCurrent(),
                sumNetwork(stats, true), sumNetwork(stats, false), sumBlkio(stats, "read"), sumBlkio(stats, "write"));
    }

    private static Double cpuPercent(Statistics stats) {
        CpuStatsConfig now = stats.getCpuStats();
        CpuStatsConfig before = stats.getPreCpuStats();
        if (now == null || before == null || now.getCpuUsage() == null || before.getCpuUsage() == null
                || now.getSystemCpuUsage() == null || before.getSystemCpuUsage() == null
                || now.getCpuUsage().getTotalUsage() == null || before.getCpuUsage().getTotalUsage() == null) {
            return null;
        }
        double cpuDelta = now.getCpuUsage().getTotalUsage() - before.getCpuUsage().getTotalUsage();
        double systemDelta = now.getSystemCpuUsage() - before.getSystemCpuUsage();
        if (systemDelta <= 0 || cpuDelta < 0) {
            return 0.0;
        }
        long cpus = now.getOnlineCpus() != null ? now.getOnlineCpus()
                : now.getCpuUsage().getPercpuUsage() != null ? now.getCpuUsage().getPercpuUsage().size() : 1;
        return Math.round(cpuDelta / systemDelta * cpus * 1000.0) / 10.0;
    }

    /** Memory in use as {@code docker stats} shows it: the page cache that can be dropped is not counted. */
    private static Long memoryUsage(MemoryStatsConfig memory) {
        if (memory == null || memory.getUsage() == null) {
            return null;
        }
        long usage = memory.getUsage();
        if (memory.getStats() != null) {
            Long inactive = memory.getStats().getInactiveFile() != null ? memory.getStats().getInactiveFile()
                    : memory.getStats().getTotalInactiveFile();
            if (inactive != null && inactive < usage) {
                usage -= inactive;
            }
        }
        return usage;
    }

    private static Long sumNetwork(Statistics stats, boolean received) {
        if (stats.getNetworks() == null) {
            return null;
        }
        return stats.getNetworks().values().stream()
            .map(net -> received ? net.getRxBytes() : net.getTxBytes())
            .filter(Objects::nonNull)
            .mapToLong(Long::longValue)
            .sum();
    }

    private static Long sumBlkio(Statistics stats, String op) {
        if (stats.getBlkioStats() == null || stats.getBlkioStats().getIoServiceBytesRecursive() == null) {
            return null;
        }
        return stats.getBlkioStats().getIoServiceBytesRecursive().stream()
            .filter(entry -> entry.getOp() != null && entry.getOp().equalsIgnoreCase(op))
            .map(BlkioStatEntry::getValue)
            .filter(Objects::nonNull)
            .mapToLong(Long::longValue)
            .sum();
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank() || text.startsWith("0001-")) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String shortId(String containerId) {
        return containerId == null ? null : containerId.substring(0, Math.min(12, containerId.length()));
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}

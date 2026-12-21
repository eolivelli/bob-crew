package bobcrew.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;

/**
 * Host directories a session reads from, mounted read-only at {@code /opt/inputs/<name>} (CI mode's {@code --input}).
 * They are the one kind of host mount, so they are narrow: only directories under {@code
 * bobcrew.docker.allowed-mounts} (none by default), compared after symbolic links are resolved, never writable, and
 * never for privileged sessions, whose root could mount them again read-write.
 *
 * <p>Docker relabels each one for SELinux (shared, {@code :z}), so that containers may read it on hosts that enforce
 * SELinux. That changes the labels of the host's files for good, which is why the allowed directories cannot be
 * system directories, {@code /home} or the server user's home directory, nor contain one.
 */
final class Inputs {

    /** Where inputs are in the container. */
    static final String DIR = "/opt/inputs";

    static final int MAX_INPUTS = 8;

    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

    /** Trees whose relabelling would break the host: refused, and so is anything in them. */
    private static final List<String> SYSTEM_TREES = List.of("/usr", "/etc", "/boot", "/dev", "/proc", "/sys", "/run",
            "/bin", "/sbin", "/lib", "/lib64", "/var/lib/docker", "/var/lib/containers");

    /** Directories that may hold inputs further down, but not be one, nor be inside one. */
    private static final List<String> SHARED_ROOTS = List.of("/", "/home", "/var", "/opt", "/root", "/tmp", "/srv",
            "/mnt", "/media");

    /** An input of a session: a host directory (its real path) and its name. */
    record Input(String name, Path source) {

        String target() {
            return DIR + "/" + name;
        }

        @Override
        public String toString() {
            return name + "=" + source;
        }
    }

    /** What clients see of an input: never the host path. */
    record View(String name, String path) {
    }

    /** An input a client asks for. */
    record Request(String name, String source) {
    }

    private final List<Path> allowed;

    private Inputs(List<Path> allowed) {
        this.allowed = allowed;
    }

    /**
     * @param configured {@code bobcrew.docker.allowed-mounts}; null, empty or blank entries for none
     * @throws IllegalStateException for an entry that is not an existing directory, or one whose relabelling could
     * break the host
     */
    static Inputs allowed(List<String> configured) {
        List<Path> roots = new ArrayList<>();
        if (configured != null) {
            for (String entry : configured) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                Path path;
                try {
                    path = Path.of(entry.strip());
                    if (!path.isAbsolute()) {
                        throw new IllegalStateException("bobcrew.docker.allowed-mounts: " + entry + " is not absolute");
                    }
                    path = path.toRealPath();
                } catch (IOException | InvalidPathException e) {
                    throw new IllegalStateException("bobcrew.docker.allowed-mounts: " + entry + " does not exist");
                }
                if (!Files.isDirectory(path)) {
                    throw new IllegalStateException("bobcrew.docker.allowed-mounts: " + entry + " is not a directory");
                }
                if (protectedHostPath(path)) {
                    throw new IllegalStateException("bobcrew.docker.allowed-mounts: " + entry + " is a system or home "
                            + "directory, or contains one: inputs are relabelled for SELinux, which would change the "
                            + "labels of all its files. Name a directory of its own");
                }
                roots.add(path);
            }
        }
        return new Inputs(List.copyOf(roots));
    }

    boolean enabled() {
        return !allowed.isEmpty();
    }

    /** Whether relabelling {@code path} (a real path) could break the host. */
    static boolean protectedHostPath(Path path) {
        List<Path> roots = new ArrayList<>();
        for (String root : SHARED_ROOTS) {
            roots.add(Path.of(root));
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            roots.add(Path.of(home));
            try {
                roots.add(Path.of(home).toRealPath());
            } catch (IOException e) {
                // no such directory: nothing to protect there
            }
        }
        for (String tree : SYSTEM_TREES) {
            roots.add(Path.of(tree));
            if (path.startsWith(tree)) {
                return true;
            }
        }
        // the root itself, or one containing it
        return roots.stream().anyMatch(root -> root.startsWith(path));
    }

    /**
     * Checks the inputs a client asks for.
     * @param privileged whether the session's container is privileged (it has capabilities)
     * @return the inputs, in the order asked, with their sources' real paths
     * @throws ApiException 400 for a bad name or source, too many inputs, or inputs on a privileged session; 403 for
     * a source outside the allowed directories
     */
    List<Input> check(List<Request> requested, boolean privileged) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        if (!enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "This server mounts no host directories into sessions");
        }
        if (privileged) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Inputs cannot be mounted into a session with "
                    + "capabilities: its container is privileged, so they would not stay read-only");
        }
        if (requested.size() > MAX_INPUTS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Too many inputs (at most " + MAX_INPUTS + ")");
        }
        Set<String> names = new HashSet<>();
        List<Input> checked = new ArrayList<>();
        for (Request request : requested) {
            if (request == null || request.name() == null || !NAME.matcher(request.name()).matches()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "An input's name must be lower-case letters, digits, "
                        + "'-' or '_', at most 32");
            }
            if (!names.add(request.name())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Two inputs are named " + request.name());
            }
            checked.add(new Input(request.name(), source(request)));
        }
        return List.copyOf(checked);
    }

    private Path source(Request request) {
        String source = request.source();
        // Docker takes binds as source:target:options, so these would change what is mounted
        if (source == null || source.isBlank() || source.contains(":") || source.contains(",")
                || source.chars().anyMatch(Character::isISOControl)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid source for the input " + request.name());
        }
        Path path;
        try {
            path = Path.of(source);
            if (!path.isAbsolute()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "The source of the input " + request.name()
                        + " must be an absolute path");
            }
            path = path.toRealPath();
        } catch (IOException | InvalidPathException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The source of the input " + request.name()
                    + " does not exist on the server");
        }
        if (allowed.stream().noneMatch(path::startsWith)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "The source of the input " + request.name()
                    + " is not in a directory this server may mount");
        }
        if (!Files.isDirectory(path)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The source of the input " + request.name()
                    + " is not a directory");
        }
        if (path.toString().contains(":") || path.toString().contains(",")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid source for the input " + request.name());
        }
        return path;
    }

    static List<View> views(List<Input> inputs) {
        return inputs.stream().map(input -> new View(input.name(), input.target())).toList();
    }
}

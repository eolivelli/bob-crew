package bobcrew.ci;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The launcher's command line. Values are checked here only as far as the launcher needs them; the server and the UI
 * check them again as for any session.
 *
 * @param configDir secrets.json, user-profile/ and roles/, as in {@code ~/.bobcrew}
 * @param prompt the first prompt's text
 * @param role a role of {@code configDir/roles}, or null for one made from the options
 * @param image the session's image, without a role; null for the server's default
 * @param inputs read-only inputs, name to host directory
 * @param uiAddress the address the UI listens on
 * @param uiHost the host name people reach the UI by, which its certificate names
 * @param uiCert, uiKey a PEM certificate (chain) and key for the UI, or null to make a throwaway one
 * @param timeout how long the job may run, or null for no limit
 * @param linger how long the UI stays up after the session is done, for people to look at it
 * @param serverProperties extra server settings ({@code --name=value}), for setups the options do not cover
 */
record CiOptions(Path configDir, String prompt, String role, String image, String repository, String branch,
        String title, Map<String, Path> inputs, String uiAddress, int uiPort, String uiHost, Path uiCert, Path uiKey,
        Duration timeout, Duration linger, Path outputDir, boolean showThoughts, boolean showToolOutput,
        Path serverJar, Path uiJar, List<String> serverProperties) {

    static final Pattern INPUT_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

    static final Pattern PROPERTY = Pattern.compile("[a-z][a-z0-9.\\[\\]-]*=.*");

    static final String USAGE = """
            Usage: bobcrew-ci --config-dir DIR (--prompt TEXT | --prompt-file FILE) [options]

            Runs one bob-crew session for a CI job: a server and a UI of its own, the agent in a container of an
            image already on this machine, permission requests approved automatically. The session's events go to
            standard output; the exit code says how it ended.

              --config-dir DIR        secrets.json (mode 600), user-profile/ and roles/, as in ~/.bobcrew
              --prompt TEXT           the task
              --prompt-file FILE      the task, from a file
              --role ID               a role of DIR/roles (image, secrets, repository)
              --image IMAGE           without a role: the image (default: the server's); every secret of
                                      secrets.json is given to the session
              --repository URL        https repository to clone (replaces the role's)
              --branch NAME           its branch
              --title TEXT            the session's title (default: $BUILD_TAG, or "CI job")
              --input NAME=DIR        a host directory mounted read-only at /opt/inputs/NAME (repeatable)
              --ui-address ADDR       address the UI listens on (default 0.0.0.0)
              --ui-port PORT          its port (default 8642)
              --ui-host NAME          the host name people use to reach the UI (default: this machine's name)
              --ui-tls-cert FILE      PEM certificate (chain) for the UI; with --ui-tls-key. Without them a
              --ui-tls-key FILE       throwaway self-signed one is made, and its fingerprint printed
              --timeout DURATION      the most the job may run (such as 90m, 2h); default no limit
              --linger DURATION       keep the UI up this long after the session is done (default 0)
              --output-dir DIR        logs, events, archive, ui-token (default ./bobcrew-ci-output)
              --show-thoughts         print the agent's thoughts too
              --show-tool-output      print what the agent's tools output
              --server-jar FILE       the server's jar (default: lib/ next to this one)
              --ui-jar FILE           the UI's jar (default: lib/ next to this one)
              --server-property K=V   an extra server setting, such as bobcrew.docker.memory-limit=16GB (repeatable)

            The UI asks for a token: $BOBCREW_CI_UI_TOKEN when set (a Jenkins credential), otherwise one written to
            OUTPUT_DIR/ui-token (mode 600). It is never printed.

            Exit codes: 0 the agent ended its turn, 1 the session failed or ended otherwise, 2 the agent refused
            (Bob's cost limit), 3 --timeout reached, 4 bad options or setup, 130 interrupted.
            """;

    /** A command line the launcher cannot run with. */
    static final class UsageException extends Exception {

        UsageException(String message) {
            super(message);
        }
    }

    static CiOptions parse(String[] args, Map<String, String> env) throws UsageException {
        Map<String, String> single = new LinkedHashMap<>();
        Map<String, Path> inputs = new LinkedHashMap<>();
        List<String> serverProperties = new ArrayList<>();
        boolean showThoughts = false;
        boolean showToolOutput = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--show-thoughts" -> showThoughts = true;
                case "--show-tool-output" -> showToolOutput = true;
                case "--help", "-h" -> throw new UsageException("");
                default -> {
                    if (!arg.startsWith("--") || i + 1 >= args.length) {
                        throw new UsageException("Unexpected argument: " + arg);
                    }
                    String name = arg.substring(2);
                    String value = args[++i];
                    switch (name) {
                        case "input" -> {
                            int equals = value.indexOf('=');
                            String inputName = equals < 0 ? "" : value.substring(0, equals);
                            if (!INPUT_NAME.matcher(inputName).matches() || equals == value.length() - 1) {
                                throw new UsageException("--input must be NAME=DIR, NAME lower-case letters, digits, "
                                        + "'-' or '_': " + value);
                            }
                            if (inputs.put(inputName, Path.of(value.substring(equals + 1)).toAbsolutePath()) != null) {
                                throw new UsageException("Two inputs are named " + inputName);
                            }
                        }
                        case "server-property" -> {
                            if (!PROPERTY.matcher(value).matches()) {
                                throw new UsageException("--server-property must be name=value: " + value);
                            }
                            serverProperties.add(value);
                        }
                        case "config-dir", "prompt", "prompt-file", "role", "image", "repository", "branch", "title",
                                "ui-address", "ui-port", "ui-host", "ui-tls-cert", "ui-tls-key", "timeout", "linger",
                                "output-dir", "server-jar", "ui-jar" -> {
                            if (single.put(name, value) != null) {
                                throw new UsageException("--" + name + " is given twice");
                            }
                        }
                        default -> throw new UsageException("Unknown option: " + arg);
                    }
                }
            }
        }
        String configDir = single.get("config-dir");
        if (configDir == null) {
            throw new UsageException("--config-dir is required");
        }
        String prompt = single.get("prompt");
        String promptFile = single.get("prompt-file");
        if ((prompt == null) == (promptFile == null)) {
            throw new UsageException("Give one of --prompt and --prompt-file");
        }
        if (promptFile != null) {
            try {
                prompt = java.nio.file.Files.readString(Path.of(promptFile));
            } catch (java.io.IOException e) {
                throw new UsageException("Cannot read --prompt-file " + promptFile + ": " + e.getMessage());
            }
        }
        if (prompt.isBlank()) {
            throw new UsageException("The prompt is empty");
        }
        if (single.containsKey("role") && single.containsKey("image")) {
            throw new UsageException("--image comes from the role: give --role or --image, not both");
        }
        if (single.containsKey("branch") && !single.containsKey("repository") && !single.containsKey("role")) {
            throw new UsageException("--branch needs --repository");
        }
        if (single.containsKey("ui-tls-cert") != single.containsKey("ui-tls-key")) {
            throw new UsageException("--ui-tls-cert and --ui-tls-key go together");
        }
        int uiPort;
        try {
            uiPort = Integer.parseInt(single.getOrDefault("ui-port", "8642"));
        } catch (NumberFormatException e) {
            throw new UsageException("--ui-port must be a number");
        }
        if (uiPort < 1 || uiPort > 65535) {
            throw new UsageException("--ui-port must be between 1 and 65535");
        }
        String title = single.get("title");
        if (title == null) {
            title = env.getOrDefault("BUILD_TAG", "CI job");
        }
        return new CiOptions(Path.of(configDir).toAbsolutePath(), prompt, single.get("role"), single.get("image"),
                single.get("repository"), single.get("branch"), title, Map.copyOf(inputs),
                single.getOrDefault("ui-address", "0.0.0.0"), uiPort, single.get("ui-host"),
                path(single.get("ui-tls-cert")), path(single.get("ui-tls-key")),
                single.containsKey("timeout") ? duration("timeout", single.get("timeout")) : null,
                single.containsKey("linger") ? duration("linger", single.get("linger")) : Duration.ZERO,
                Path.of(single.getOrDefault("output-dir", "bobcrew-ci-output")).toAbsolutePath(), showThoughts,
                showToolOutput, path(single.get("server-jar")), path(single.get("ui-jar")), List.copyOf(serverProperties));
    }

    private static Path path(String value) {
        return value == null ? null : Path.of(value).toAbsolutePath();
    }

    /** {@code 90s}, {@code 45m}, {@code 2h}, {@code 1d}, or ISO-8601 ({@code PT2H}). */
    static Duration duration(String option, String value) throws UsageException {
        try {
            if (value.startsWith("P") || value.startsWith("p")) {
                return Duration.parse(value);
            }
            var matcher = Pattern.compile("([0-9]{1,9})(ms|s|m|h|d)").matcher(value.strip());
            if (matcher.matches()) {
                long amount = Long.parseLong(matcher.group(1));
                return switch (matcher.group(2)) {
                    case "ms" -> Duration.ofMillis(amount);
                    case "s" -> Duration.ofSeconds(amount);
                    case "m" -> Duration.ofMinutes(amount);
                    case "h" -> Duration.ofHours(amount);
                    default -> Duration.ofDays(amount);
                };
            }
        } catch (RuntimeException e) {
            // reported below
        }
        throw new UsageException("--" + option + " must be a duration such as 90s, 45m or 2h: " + value);
    }
}

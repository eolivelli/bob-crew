package bobcrew.ui;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * CI mode: this UI shows the one session of a CI job ({@code bobcrew-ci}) to whoever has the job's token, from other
 * machines too. Outside CI mode the UI is loopback-only and has no login of its own; in CI mode it must use HTTPS
 * (refused otherwise), answers to the host names it is given besides the loopback ones, and every request but the
 * login page and its assets needs either the session cookie {@link #COOKIE} that {@code POST /api/ci/login} gives
 * for the token, or the token itself as {@code Authorization: Bearer} (the launcher's way in). {@link LocalOnlyFilter}
 * applies both, before its other checks, which stay as they are: no other origin, {@code X-BobCrew} on changes.
 * Logins last as long as this process, which is the job.
 */
@Component
class CiMode {

    private static final Logger log = LoggerFactory.getLogger(CiMode.class);

    /** {@code __Host-}: the browser keeps it only if it is Secure, for this host alone, for every path. */
    static final String COOKIE = "__Host-bobcrew-ci";

    /** The request attribute that marks a request made with the token itself: the launcher, not a browser. */
    static final String LAUNCHER = CiMode.class.getName() + ".launcher";

    static final String LOGIN_PAGE = "/ci-login.html";

    /** What a request may reach without a login: the login page and what it loads. */
    private static final Set<String> OPEN_PATHS = Set.of(LOGIN_PAGE, "/ci-login.js", "/app.css", "/theme.js",
            "/icon.svg", "/favicon.ico", "/apple-touch-icon.png", "/api/ci", "/api/ci/login");

    private static final Pattern INPUT = Pattern.compile("([a-z0-9][a-z0-9_-]{0,31})=(/.+)");

    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,252})");

    static final int MAX_LOGINS = 1000;

    /** One of the session's read-only inputs. */
    record Input(String name, String source) {
    }

    private final boolean enabled;

    private final byte[] token;

    private final Set<String> hosts;

    private final List<Input> inputs;

    private final Set<String> logins = ConcurrentHashMap.newKeySet();

    private final SecureRandom random = new SecureRandom();

    private CiMode() {
        this.enabled = false;
        this.token = null;
        this.hosts = Set.of();
        this.inputs = List.of();
    }

    @Autowired
    CiMode(UiProperties properties, Environment environment) {
        UiProperties.Ci ci = properties.ci();
        String address = environment.getProperty("server.address", "");
        if (ci == null || !ci.enabled()) {
            this.enabled = false;
            this.token = null;
            this.hosts = Set.of();
            this.inputs = List.of();
            if (!loopback(address)) {
                throw new IllegalStateException("server.address is " + address + ": this UI acts with its user's "
                        + "token or login, so it answers on the loopback interface only (CI mode aside)");
            }
            return;
        }
        this.enabled = true;
        boolean tls = !"false".equals(environment.getProperty("server.ssl.enabled"))
                && (has(environment, "server.ssl.certificate") || has(environment, "server.ssl.bundle")
                        || has(environment, "server.ssl.key-store"));
        if (!tls) {
            throw new IllegalStateException("CI mode needs HTTPS: set server.ssl.certificate and "
                    + "server.ssl.certificate-private-key (bobcrew-ci does)");
        }
        if (ci.tokenFile() == null || ci.tokenFile().isBlank()) {
            throw new IllegalStateException("CI mode needs bobcrew.ui.ci.token-file");
        }
        String value;
        try {
            value = Files.readString(Path.of(ci.tokenFile()), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read bobcrew.ui.ci.token-file " + ci.tokenFile());
        }
        if (value.length() < 32) {
            throw new IllegalStateException("The CI token in " + ci.tokenFile() + " is too short (at least 32 characters)");
        }
        this.token = value.getBytes(StandardCharsets.UTF_8);
        List<String> names = new ArrayList<>();
        if (ci.hosts() != null) {
            for (String host : ci.hosts()) {
                if (host == null || host.isBlank()) {
                    continue;
                }
                if (!HOST.matcher(host.strip()).matches()) {
                    throw new IllegalStateException("bobcrew.ui.ci.hosts: invalid host name " + host);
                }
                names.add(host.strip().toLowerCase(Locale.ROOT));
            }
        }
        this.hosts = Set.copyOf(names);
        List<Input> parsed = new ArrayList<>();
        if (ci.inputs() != null) {
            for (String input : ci.inputs()) {
                if (input == null || input.isBlank()) {
                    continue;
                }
                var matcher = INPUT.matcher(input.strip());
                if (!matcher.matches()) {
                    throw new IllegalStateException("bobcrew.ui.ci.inputs: " + input + " is not name=/directory");
                }
                parsed.add(new Input(matcher.group(1), matcher.group(2)));
            }
        }
        this.inputs = List.copyOf(parsed);
        log.info("CI mode: answering on {} for host names {} besides the loopback ones; logins need the job's token",
                address.isBlank() ? "every interface" : address, hosts);
    }

    /** Off: for code and tests that make a {@link LocalOnlyFilter} by hand. */
    static CiMode disabled() {
        return new CiMode();
    }

    private static boolean has(Environment environment, String name) {
        String value = environment.getProperty(name);
        return value != null && !value.isBlank();
    }

    private static boolean loopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    boolean enabled() {
        return enabled;
    }

    List<Input> inputs() {
        return inputs;
    }

    /** Whether the UI answers to this host name (lower case, without port), besides the loopback ones. */
    boolean allowedHost(String name) {
        return enabled && hosts.contains(name);
    }

    /** Whether {@code candidate} is the job's token, compared in constant time. */
    boolean validToken(String candidate) {
        return enabled && candidate != null
                && MessageDigest.isEqual(token, candidate.strip().getBytes(StandardCharsets.UTF_8));
    }

    /** A new login, the value of its cookie; null when there are too many already. */
    String login() {
        if (logins.size() >= MAX_LOGINS) {
            return null;
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String id = HexFormat.of().formatHex(bytes);
        logins.add(id);
        return id;
    }

    /**
     * Whether the request may go on: CI mode is off, it is for the login page, or it carries a login's cookie or the
     * token. A request with the token is marked as the launcher's ({@link #LAUNCHER}).
     */
    boolean admits(HttpServletRequest request) {
        if (!enabled || OPEN_PATHS.contains(request.getRequestURI())) {
            return true;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")
                && validToken(authorization.substring("Bearer ".length()))) {
            request.setAttribute(LAUNCHER, Boolean.TRUE);
            return true;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (COOKIE.equals(cookie.getName()) && cookie.getValue() != null && logins.contains(cookie.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean fromLauncher(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(LAUNCHER));
    }

    @Override
    public String toString() {
        // never the token
        return "CiMode[enabled=" + enabled + ", hosts=" + hosts + ", inputs=" + inputs + "]";
    }
}

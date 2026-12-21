package bobcrew.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** {@link LocalOnlyFilter} with {@link CiMode} on: host names, HTTPS origins, and the job's login. */
class CiModeFilterTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef-ci-token";

    @TempDir
    Path directory;

    private CiMode ci(MockEnvironment environment) throws Exception {
        Path tokenFile = directory.resolve("ui-token");
        Files.writeString(tokenFile, TOKEN + "\n");
        return new CiMode(new UiProperties(null, null, null, null, null, null, null, null, null,
                new UiProperties.Ci(true, tokenFile.toString(), List.of("ci-agent.example"),
                        List.of("data=/srv/ci/data"))), environment);
    }

    private static MockEnvironment tls() {
        return new MockEnvironment().withProperty("server.address", "0.0.0.0")
            .withProperty("server.ssl.certificate", "file:/x.crt");
    }

    @Test
    void needsHttpsAndALongTokenAndOtherwiseLoopback() throws Exception {
        assertThatThrownBy(() -> ci(new MockEnvironment())).hasMessageContaining("needs HTTPS");
        assertThatThrownBy(() -> ci(tls().withProperty("server.ssl.enabled", "false")))
            .hasMessageContaining("needs HTTPS");
        Path shortToken = directory.resolve("short");
        Files.writeString(shortToken, "short");
        assertThatThrownBy(() -> new CiMode(new UiProperties(null, null, null, null, null, null, null, null, null,
                new UiProperties.Ci(true, shortToken.toString(), null, null)), tls()))
            .hasMessageContaining("too short");
        // outside CI mode, the UI must not answer other machines
        assertThatThrownBy(() -> new CiMode(new UiProperties(null, null, null, null),
                new MockEnvironment().withProperty("server.address", "0.0.0.0")))
            .hasMessageContaining("loopback");
        assertThat(new CiMode(new UiProperties(null, null, null, null),
                new MockEnvironment().withProperty("server.address", "127.0.0.1")).enabled()).isFalse();
        assertThat(ci(tls()).inputs()).containsExactly(new CiMode.Input("data", "/srv/ci/data"));
        assertThat(ci(tls()).toString()).doesNotContain(TOKEN);
    }

    @Test
    void answersTheJobsHostNamesOnlyWithItsLogin() throws Exception {
        CiMode ci = ci(tls());
        LocalOnlyFilter filter = new LocalOnlyFilter(ci);

        MockHttpServletResponse page = run(filter, request("GET", "/", "ci-agent.example:8642"));
        assertThat(page.getStatus()).isEqualTo(303);
        assertThat(page.getHeader("Location")).isEqualTo(CiMode.LOGIN_PAGE);
        MockHttpServletResponse api = run(filter, request("GET", "/api/sessions", "ci-agent.example:8642"));
        assertThat(api.getStatus()).isEqualTo(401);
        assertThat(api.getContentAsString()).contains("\"login\":\"/ci-login.html\"");
        assertThat(run(filter, request("GET", CiMode.LOGIN_PAGE, "ci-agent.example:8642")).getStatus()).isEqualTo(200);
        assertThat(run(filter, request("GET", "/ci-login.html", "evil.example:8642")).getStatus())
            .as("DNS rebinding").isEqualTo(403);

        MockHttpServletRequest launcher = request("GET", "/api/sessions", "127.0.0.1:8642");
        launcher.addHeader("Authorization", "Bearer " + TOKEN);
        assertThat(run(filter, launcher).getStatus()).isEqualTo(200);
        assertThat(CiMode.fromLauncher(launcher)).isTrue();
        MockHttpServletRequest wrong = request("GET", "/api/sessions", "127.0.0.1:8642");
        wrong.addHeader("Authorization", "Bearer " + TOKEN + "x");
        assertThat(run(filter, wrong).getStatus()).isEqualTo(401);

        String login = ci.login();
        MockHttpServletRequest browser = request("GET", "/api/sessions", "ci-agent.example:8642");
        browser.setCookies(new Cookie(CiMode.COOKIE, login));
        assertThat(run(filter, browser).getStatus()).isEqualTo(200);
        assertThat(CiMode.fromLauncher(browser)).isFalse();
        MockHttpServletRequest forged = request("GET", "/api/sessions", "ci-agent.example:8642");
        forged.setCookies(new Cookie(CiMode.COOKIE, "0".repeat(64)));
        assertThat(run(filter, forged).getStatus()).isEqualTo(401);

        // the other checks still apply: an https origin of this host, the marker header on changes
        MockHttpServletRequest post = request("POST", "/api/sessions/x/prompt", "ci-agent.example:8642");
        post.setCookies(new Cookie(CiMode.COOKIE, login));
        post.addHeader("Origin", "https://ci-agent.example:8642");
        assertThat(run(filter, post).getStatus()).as("no X-BobCrew").isEqualTo(403);
        post.addHeader(LocalOnlyFilter.MARKER_HEADER, "1");
        assertThat(run(filter, post).getStatus()).isEqualTo(200);
        MockHttpServletRequest foreign = request("POST", "/api/ci/login", "ci-agent.example:8642");
        foreign.addHeader("Origin", "https://evil.example");
        foreign.addHeader(LocalOnlyFilter.MARKER_HEADER, "1");
        assertThat(run(filter, foreign).getStatus()).isEqualTo(403);
    }

    private static MockHttpServletRequest request(String method, String path, String host) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("Host", host);
        request.setSecure(true);
        request.setScheme("https");
        return request;
    }

    private static MockHttpServletResponse run(LocalOnlyFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}

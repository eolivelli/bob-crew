package bobcrew.ui;

import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * CI mode's own endpoints ({@link CiMode}): whether the UI is in CI mode, for the page, and the login that turns the
 * job's token into a cookie. Both are reachable without a login, and answered locally.
 */
@RestController
class CiController {

    private static final Logger log = LoggerFactory.getLogger(CiController.class);

    record LoginRequest(String token) {

        @Override
        public String toString() {
            return "LoginRequest[token=<hidden>]";
        }
    }

    private final CiMode ci;

    CiController(CiMode ci) {
        this.ci = ci;
    }

    @GetMapping("/api/ci")
    Map<String, Object> mode() {
        return Map.of("enabled", ci.enabled());
    }

    /**
     * Gives a login cookie for the job's token. The page sends it with {@code X-BobCrew} (as every change must), so
     * another site cannot log a browser in, and the cookie is {@code SameSite=Strict}, so it cannot use one either.
     */
    @PostMapping("/api/ci/login")
    ResponseEntity<Map<String, String>> login(@RequestBody(required = false) LoginRequest request,
            HttpServletResponse response) {
        if (!ci.enabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "This UI is not in CI mode"));
        }
        if (request == null || !ci.validToken(request.token())) {
            log.warn("A CI login with a wrong token was refused");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Wrong token"));
        }
        String login = ci.login();
        if (login == null) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "Too many logins"));
        }
        response.addHeader("Set-Cookie", CiMode.COOKIE + "=" + login + "; Path=/; Secure; HttpOnly; SameSite=Strict");
        log.info("A browser logged in to the CI session's UI");
        return ResponseEntity.noContent().build();
    }
}

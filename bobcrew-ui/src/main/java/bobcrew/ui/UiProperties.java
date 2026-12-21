package bobcrew.ui;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Settings under {@code bobcrew.ui.*}; see {@code application.yml}. */
@ConfigurationProperties("bobcrew.ui")
public record UiProperties(
        Map<String, ServerConfig> servers,
        String serverUrl,
        String token,
        String tokenFile,
        String caFile,
        String rolesDir,
        String secretsFile,
        String userProfileDir,
        Oidc oidc,
        Ci ci) {

    @ConstructorBinding
    public UiProperties {
    }

    public UiProperties(String serverUrl, String token, String tokenFile, String caFile) {
        this(null, serverUrl, token, tokenFile, caFile, null, null, null, null, null);
    }

    /**
     * Logging the user in with an OpenID Connect provider (Keycloak), for the servers that have no token of their
     * own ({@link OidcLogin}).
     *
     * @param issuerUri the realm's issuer, such as {@code https://keycloak.example:8543/realms/bobcrew}; empty for
     * no login
     * @param clientId the realm's client for UIs ({@code bobcrew-ui} by default)
     * @param caFile PEM certificates to trust for the provider's HTTPS instead of the JDK's (a private CA)
     */
    public record Oidc(String issuerUri, String clientId, String caFile) {

        boolean enabled() {
            return issuerUri != null && !issuerUri.isBlank();
        }
    }

    /**
     * CI mode ({@link CiMode}): the UI of one CI job's session, reachable from other machines over HTTPS by whoever
     * has the job's token. Set by {@code bobcrew-ci}, never in a user's own UI.
     *
     * @param enabled whether this UI runs in CI mode
     * @param tokenFile the file holding the job's UI token (at least 32 characters)
     * @param hosts host names (without port) the UI answers to besides the loopback ones
     * @param inputs the session's read-only inputs, each {@code name=/host/dir}; added by this app to the session it
     * creates, never taken from the browser
     */
    public record Ci(boolean enabled, String tokenFile, java.util.List<String> hosts, java.util.List<String> inputs) {
    }

    public record ServerConfig(
            String name,
            String url,
            String serverUrl,
            String token,
            String tokenFile,
            String caFile) {

        public ServerConfig(String url, String token, String tokenFile, String caFile) {
            this(null, url, null, token, tokenFile, caFile);
        }

        public String effectiveUrl() {
            return url != null && !url.isBlank() ? url : serverUrl;
        }

        @Override
        public String toString() {
            // never print the token
            return "ServerConfig[name=" + name + ", url=" + effectiveUrl() + ", caFile=" + caFile + "]";
        }
    }

    @Override
    public String toString() {
        // never print the token
        return "UiProperties[servers=" + (servers != null ? servers.keySet() : "none") + ", serverUrl=" + serverUrl + "]";
    }
}

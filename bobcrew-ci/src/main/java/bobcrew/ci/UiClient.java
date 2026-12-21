package bobcrew.ci;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The launcher's way to its session: the job's UI, with the job's token ({@code Authorization: Bearer}), which in CI
 * mode is what lets a request create the session. The UI forwards to the server with the server's token.
 */
final class UiClient {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** A call the UI or the server refused; the message is theirs. */
    static final class CallException extends IOException {

        final int status;

        CallException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final URI base;

    private final String token;

    private final HttpClient http;

    UiClient(URI base, SSLContext tls, String token) {
        this.base = base;
        this.token = token;
        this.http = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** Calls {@code /api + path}; returns the answer's JSON, or null for none. */
    JsonNode call(String method, String path, Object body, Duration timeout) throws IOException, InterruptedException {
        HttpRequest.Builder request = request(path).timeout(timeout)
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode answer = null;
        if (!response.body().isBlank()) {
            try {
                answer = JSON.readTree(response.body());
            } catch (JacksonException e) {
                answer = null;
            }
        }
        if (response.statusCode() / 100 != 2) {
            String message = answer != null && answer.hasNonNull("error") ? answer.get("error").asString()
                    : "HTTP " + response.statusCode();
            throw new CallException(response.statusCode(), message);
        }
        return answer;
    }

    /**
     * Follows the session's events after {@code after} until the stream ends (the session closed, or the connection
     * dropped) or {@code onEvent} throws.
     */
    void events(String sessionId, long after, Consumer<JsonNode> onEvent) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(request("/sessions/" + encode(sessionId) + "/events?after="
                + after).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            if (response.statusCode() != 200) {
                throw new CallException(response.statusCode(), "The event stream answered " + response.statusCode());
            }
            String line;
            while ((line = lines.readLine()) != null) {
                // "data: {}" is a keepalive
                if (line.startsWith("data: ") && !line.equals("data: {}")) {
                    onEvent.accept(JSON.readTree(line.substring("data: ".length())));
                }
            }
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve("/api" + path))
            .header("Authorization", "Bearer " + token)
            .header("X-BobCrew", "1");
    }

    static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

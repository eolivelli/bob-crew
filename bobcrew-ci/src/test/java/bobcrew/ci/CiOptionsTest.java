package bobcrew.ci;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;

class CiOptionsTest {

    @Test
    void readsTheOptionsWithTheirDefaults() throws Exception {
        CiOptions options = CiOptions.parse(new String[] {"--config-dir", "/srv/ci", "--prompt", "fix it",
                "--input", "data=/srv/data", "--input", "fixtures=/srv/fx", "--timeout", "90m",
                "--server-property", "bobcrew.docker.memory-limit=16GB", "--show-thoughts"},
                Map.of("BUILD_TAG", "jenkins-job-7"));
        assertThat(options.configDir()).isEqualTo(Path.of("/srv/ci"));
        assertThat(options.prompt()).isEqualTo("fix it");
        assertThat(options.title()).isEqualTo("jenkins-job-7");
        assertThat(options.inputs()).containsEntry("data", Path.of("/srv/data")).containsEntry("fixtures", Path.of("/srv/fx"));
        assertThat(options.timeout()).isEqualTo(Duration.ofMinutes(90));
        assertThat(options.linger()).isZero();
        assertThat(options.uiAddress()).isEqualTo("0.0.0.0");
        assertThat(options.uiPort()).isEqualTo(8642);
        assertThat(options.showThoughts()).isTrue();
        assertThat(options.showToolOutput()).isFalse();
        assertThat(options.serverProperties()).containsExactly("bobcrew.docker.memory-limit=16GB");
        assertThat(CiOptions.parse(new String[] {"--config-dir", "c", "--prompt", "p"}, Map.of()).title())
            .isEqualTo("CI job");
    }

    @Test
    void refusesWhatItCannotRun() {
        refused("--config-dir is required", "--prompt", "p");
        refused("Give one of --prompt and --prompt-file", "--config-dir", "c");
        refused("Give one of", "--config-dir", "c", "--prompt", "p", "--prompt-file", "f");
        refused("--role or --image", "--config-dir", "c", "--prompt", "p", "--role", "r", "--image", "i");
        refused("--input must be NAME=DIR", "--config-dir", "c", "--prompt", "p", "--input", "Bad=/x");
        refused("--input must be NAME=DIR", "--config-dir", "c", "--prompt", "p", "--input", "x=");
        refused("Two inputs", "--config-dir", "c", "--prompt", "p", "--input", "x=/a", "--input", "x=/b");
        refused("go together", "--config-dir", "c", "--prompt", "p", "--ui-tls-cert", "c.pem");
        refused("--timeout must be a duration", "--config-dir", "c", "--prompt", "p", "--timeout", "soon");
        refused("--ui-port", "--config-dir", "c", "--prompt", "p", "--ui-port", "70000");
        refused("Unknown option", "--config-dir", "c", "--prompt", "p", "--bogus", "x");
        refused("given twice", "--config-dir", "c", "--prompt", "p", "--prompt", "q");
        refused("The prompt is empty", "--config-dir", "c", "--prompt", " ");
        refused("name=value", "--config-dir", "c", "--prompt", "p", "--server-property", "nothing");
    }

    @Test
    void readsDurations() throws Exception {
        assertThat(CiOptions.duration("t", "45s")).isEqualTo(Duration.ofSeconds(45));
        assertThat(CiOptions.duration("t", "2h")).isEqualTo(Duration.ofHours(2));
        assertThat(CiOptions.duration("t", "1d")).isEqualTo(Duration.ofDays(1));
        assertThat(CiOptions.duration("t", "PT10M")).isEqualTo(Duration.ofMinutes(10));
    }

    private static void refused(String message, String... args) {
        assertThatThrownBy(() -> CiOptions.parse(args, Map.of())).isInstanceOf(CiOptions.UsageException.class)
            .hasMessageContaining(message);
    }
}

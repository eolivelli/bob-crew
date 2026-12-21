package bobcrew.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InputsTest {

    @TempDir
    Path directory;

    @Test
    void noAllowedDirectoriesMountsNothing() {
        Inputs none = Inputs.allowed(List.of(""));
        assertThat(none.enabled()).isFalse();
        assertThat(none.check(null, false)).isEmpty();
        assertThatThrownBy(() -> none.check(List.of(new Inputs.Request("a", directory.toString())), false))
            .isInstanceOf(ApiException.class).hasMessageContaining("mounts no host directories");
    }

    @Test
    void refusesSystemAndHomeDirectoriesAsAllowedOnes() {
        for (String path : List.of("/", "/home", "/usr", "/etc", "/var", "/tmp", System.getProperty("user.home"))) {
            assertThat(Inputs.protectedHostPath(Path.of(path))).as(path).isTrue();
        }
        assertThat(Inputs.protectedHostPath(Path.of("/usr/share/doc"))).isTrue();
        assertThat(Inputs.protectedHostPath(Path.of("/etc/ssl"))).isTrue();
        assertThat(Inputs.protectedHostPath(Path.of("/var/lib/jenkins/workspace/job"))).isFalse();
        assertThat(Inputs.protectedHostPath(Path.of(System.getProperty("user.home"), "ci", "inputs"))).isFalse();
        assertThatThrownBy(() -> Inputs.allowed(List.of("/etc"))).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("system or home directory");
        assertThatThrownBy(() -> Inputs.allowed(List.of("relative/dir"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> Inputs.allowed(List.of(directory.resolve("missing").toString())))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not exist");
    }

    @Test
    void acceptsDirectoriesInsideAnAllowedOneByTheirRealPath() throws Exception {
        Path allowed = Files.createDirectory(directory.resolve("allowed"));
        Path data = Files.createDirectory(allowed.resolve("data"));
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.createSymbolicLink(allowed.resolve("escape"), outside);
        Files.writeString(allowed.resolve("file.txt"), "x");
        Inputs inputs = Inputs.allowed(List.of(allowed.toString()));

        List<Inputs.Input> checked = inputs.check(List.of(new Inputs.Request("data", data.toString()),
                new Inputs.Request("all", allowed + "/data/..")), false);
        assertThat(checked).extracting(Inputs.Input::target).containsExactly("/opt/inputs/data", "/opt/inputs/all");
        assertThat(checked.get(1).source()).isEqualTo(allowed.toRealPath());
        assertThat(Inputs.views(checked)).containsExactly(new Inputs.View("data", "/opt/inputs/data"),
                new Inputs.View("all", "/opt/inputs/all"));

        assertStatus(inputs, new Inputs.Request("x", allowed.resolve("escape").toString()), 403);
        assertStatus(inputs, new Inputs.Request("x", outside.toString()), 403);
        assertStatus(inputs, new Inputs.Request("x", allowed.resolve("file.txt").toString()), 400);
        assertStatus(inputs, new Inputs.Request("x", allowed.resolve("missing").toString()), 400);
        assertStatus(inputs, new Inputs.Request("x", "data"), 400);
        assertStatus(inputs, new Inputs.Request("x", allowed + ":/etc"), 400);
        assertStatus(inputs, new Inputs.Request("../x", data.toString()), 400);
        assertStatus(inputs, new Inputs.Request("Data", data.toString()), 400);
        assertThatThrownBy(() -> inputs.check(List.of(new Inputs.Request("a", data.toString()),
                new Inputs.Request("a", data.toString())), false)).hasMessageContaining("Two inputs");
        assertThatThrownBy(() -> inputs.check(List.of(new Inputs.Request("a", data.toString())), true))
            .hasMessageContaining("capabilities");
    }

    private static void assertStatus(Inputs inputs, Inputs.Request request, int status) {
        assertThatThrownBy(() -> inputs.check(List.of(request), false)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.status().value()).as(request.toString()).isEqualTo(status));
    }
}

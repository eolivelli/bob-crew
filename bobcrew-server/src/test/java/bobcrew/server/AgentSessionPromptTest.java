package bobcrew.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import com.agentclientprotocol.sdk.spec.AcpSchema;

class AgentSessionPromptTest {

    private static final BobCrewProperties PROPERTIES = new BobCrewProperties(
            8, 4, Duration.ofSeconds(30), Duration.ZERO, Duration.ofMinutes(2), Duration.ofHours(12),
            5000, true, true, DataSize.ofMegabytes(200), 270_000, null, null, null,
            List.of(), List.of(), null, null, null, null, null);

    private static final DockerRuntime.ContainerSpec SPEC = new DockerRuntime.ContainerSpec(
            "00000000-0000-0000-0000-000000000001", "alice", "bobcrew/bob-base:latest",
            Map.of(), List.of(), null, null, List.of());

    @Test
    void environmentNoteIsConciseAndContainsRequiredGuidance() {
        AgentSession session = new AgentSession(SPEC, null, Map.of(), List.of(), "test", null, null, PROPERTIES);
        assertThat(session.environmentNote())
            .isEqualTo("[Environment: Running in a Bob Crew Docker container. Workspace is /opt/workspace (user uploads land here). "
                    + "Share workspace files using file:// links (clickable in UI). "
                    + "If authentication fails, ask the user to Refresh secrets or user profile.]");
    }

    @Test
    void environmentNoteTellsTheAgentHowToWaitWhenWakeupsAreAllowed() {
        BobCrewProperties withWakeups = new BobCrewProperties(
                8, 4, Duration.ofSeconds(30), Duration.ZERO, Duration.ofMinutes(2), Duration.ofHours(12),
                5000, true, true, DataSize.ofMegabytes(200), 270_000, null, null, null,
                List.of(), List.of(), null, null, null,
                new BobCrewProperties.Wakeups(true, 5, Duration.ofMinutes(1), Duration.ofHours(24), Duration.ofMinutes(2)),
                null);
        AgentSession session = new AgentSession(SPEC, null, Map.of(), List.of(), "test", null, null, withWakeups);
        assertThat(session.environmentNote())
            .endsWith(" " + AgentSession.WAKEUP_GUIDANCE + "]")
            .contains("`bobcrew-wakeup`", "Never say you are monitoring");
    }

    @Test
    void repositoryNoteMentionsAgentsMdAndSkills() {
        GitRepository repoWithBranch = GitRepository.of("https://github.com/datastax/cassandra.git", "trunk", List.of("https"));
        AgentSession session = new AgentSession(SPEC, repoWithBranch, Map.of(), List.of(), "test", null, null, PROPERTIES);
        assertThat(session.repositoryNote())
            .isEqualTo("[Repository: Cloned https://github.com/datastax/cassandra.git (branch trunk) into /opt/workspace/cassandra "
                    + "(shallow clone, run `git fetch --unshallow` for history). Check the repository for AGENTS.md and skills.]");

        GitRepository repoDefaultBranch = GitRepository.of("https://github.com/datastax/cassandra.git", null, List.of("https"));
        AgentSession sessionDefault = new AgentSession(SPEC, repoDefaultBranch, Map.of(), List.of(), "test", null, null, PROPERTIES);
        assertThat(sessionDefault.repositoryNote())
            .isEqualTo("[Repository: Cloned https://github.com/datastax/cassandra.git (default branch) into /opt/workspace/cassandra "
                    + "(shallow clone, run `git fetch --unshallow` for history). Check the repository for AGENTS.md and skills.]");
    }

    @Test
    void buildPromptContentsIncludesEnvironmentNoteOnFirstPromptOnly() {
        GitRepository repo = GitRepository.of("https://github.com/datastax/cassandra.git", "main", List.of("https"));
        AgentSession session = new AgentSession(SPEC, repo, Map.of("GH_TOKEN", "secret-token"), List.of(), "test", null, null, PROPERTIES);

        // First prompt without repo cloned yet
        List<AcpSchema.ContentBlock> firstBlocks = session.buildPromptContents("Hello agent", true);
        assertThat(firstBlocks).hasSize(1);
        String firstText = ((AcpSchema.TextContent) firstBlocks.get(0)).text();
        assertThat(firstText)
            .startsWith(session.environmentNote() + "\n\n" + session.secretsNote() + "\n\nHello agent");

        // Subsequent prompt
        List<AcpSchema.ContentBlock> secondBlocks = session.buildPromptContents("Next command", false);
        assertThat(secondBlocks).hasSize(1);
        String secondText = ((AcpSchema.TextContent) secondBlocks.get(0)).text();
        assertThat(secondText).isEqualTo("Next command");
    }

    @Test
    void theFirstPromptListsTheInputs() {
        DockerRuntime.ContainerSpec withInputs = new DockerRuntime.ContainerSpec(SPEC.sessionId(), "alice",
                SPEC.image(), Map.of(), List.of(), null, null,
                List.of(new Inputs.Input("data", java.nio.file.Path.of("/srv/ci/data")),
                        new Inputs.Input("fixtures", java.nio.file.Path.of("/srv/ci/fixtures"))));
        AgentSession session = new AgentSession(withInputs, null, Map.of(), List.of(), "test", null, null, PROPERTIES);
        String first = ((AcpSchema.TextContent) session.buildPromptContents("hello", true).get(0)).text();
        assertThat(first).contains("[Inputs: read-only directories given to this session: /opt/inputs/data, "
                + "/opt/inputs/fixtures.").contains("use shell commands (ls, cat)").doesNotContain("/srv/ci");
        String next = ((AcpSchema.TextContent) session.buildPromptContents("hello", false).get(0)).text();
        assertThat(next).isEqualTo("hello");
    }
}

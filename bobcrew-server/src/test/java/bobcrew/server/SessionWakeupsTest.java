package bobcrew.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class SessionWakeupsTest {

    private static final BobCrewProperties.Wakeups SETTINGS = new BobCrewProperties.Wakeups(true, 2,
            Duration.ofMinutes(1), Duration.ofHours(24), Duration.ofMinutes(2));

    private static final Instant T0 = Instant.parse("2026-12-17T10:00:00Z");

    private static SessionWakeups.Request request(String text) {
        return SessionWakeups.Request.parse(text);
    }

    @Test
    void parsesFieldsAndMessage() {
        SessionWakeups.Request parsed = request("action=add\nevery=600\nuntil=test -f a=b\n\nline one\nline two\n");
        assertThat(parsed.fields()).containsEntry("action", "add").containsEntry("every", "600")
            .containsEntry("until", "test -f a=b");
        assertThat(parsed.message()).isEqualTo("line one\nline two");
    }

    @Test
    void aOnceWakeupComesOnceAtItsTime() {
        SessionWakeups wakeups = new SessionWakeups(SETTINGS);
        assertThat(wakeups.apply(List.of(request("in=300\n\nreport")), T0).changed()).isTrue();

        assertThat(wakeups.checksToRun(T0.plusSeconds(299))).isEmpty();
        assertThat(wakeups.nextDue()).isNull();
        wakeups.checksToRun(T0.plusSeconds(300));
        SessionWakeups.Due due = wakeups.nextDue();
        assertThat(due.id()).isEqualTo("w1");
        assertThat(due.text()).startsWith("[Wake-up w1 from bob-crew").contains("not a message from the user")
            .endsWith("\n\nreport");
        wakeups.started("w1", T0.plusSeconds(301));
        assertThat(wakeups.isEmpty()).isTrue();
    }

    @Test
    void aRepeatingWakeupGoesOnUntilItsDeadline() {
        SessionWakeups wakeups = new SessionWakeups(SETTINGS);
        wakeups.apply(List.of(request("every=600\nfor=1500\n\ncheck")), T0);

        wakeups.checksToRun(T0.plusSeconds(600));
        assertThat(wakeups.nextDue().text()).contains("every 10m").contains("--cancel w1");
        wakeups.started("w1", T0.plusSeconds(600));
        assertThat(wakeups.list()).singleElement()
            .satisfies(w -> assertThat(w.nextAt()).isEqualTo(T0.plusSeconds(1200)));

        // the one after would be past the deadline: this is the last
        wakeups.checksToRun(T0.plusSeconds(1200));
        assertThat(wakeups.nextDue().text()).contains("this was its last time");
        wakeups.started("w1", T0.plusSeconds(1200));
        assertThat(wakeups.isEmpty()).isTrue();
    }

    @Test
    void anUntilWakeupComesWhenItsCheckSucceedsOrAtItsDeadline() {
        SessionWakeups wakeups = new SessionWakeups(SETTINGS);
        wakeups.apply(List.of(request("until=./done.sh\nevery=60\nfor=180\n\nresults"),
                request("until=./never.sh\nfor=120\n\ngive up")), T0);

        List<SessionWakeups.View> checks = wakeups.checksToRun(T0.plusSeconds(60));
        assertThat(checks).extracting(SessionWakeups.View::until).containsExactly("./done.sh", "./never.sh");
        // a check that is running is not started again
        assertThat(wakeups.checksToRun(T0.plusSeconds(61))).isEmpty();

        wakeups.checked("w1", 1, "not yet", T0.plusSeconds(61));
        wakeups.checked("w2", 1, "no", T0.plusSeconds(61));
        assertThat(wakeups.nextDue()).isNull();

        // w2's last check is at its deadline (120s), and its failure there makes it due
        assertThat(wakeups.list().get(1).nextAt()).isEqualTo(T0.plusSeconds(120));
        assertThat(wakeups.checksToRun(T0.plusSeconds(121))).hasSize(2);
        wakeups.checked("w1", 0, "finished", T0.plusSeconds(122));
        wakeups.checked("w2", 1, "still no", T0.plusSeconds(122));
        SessionWakeups.Due first = wakeups.nextDue();
        assertThat(first.reason()).isEqualTo("condition");
        assertThat(first.text()).contains("its condition succeeded").contains("exit code 0").endsWith("finished");
        wakeups.started("w1", T0.plusSeconds(123));
        SessionWakeups.Due second = wakeups.nextDue();
        assertThat(second.reason()).isEqualTo("deadline");
        assertThat(second.text()).contains("did not succeed before its deadline").endsWith("still no");
        wakeups.started("w2", T0.plusSeconds(124));
        assertThat(wakeups.isEmpty()).isTrue();
    }

    @Test
    void requestsOutsideTheLimitsAreRefusedWithAReason() {
        SessionWakeups wakeups = new SessionWakeups(SETTINGS);
        SessionWakeups.Applied applied = wakeups.apply(List.of(
                request("in=10\n\ntoo soon"),
                request("every=600\nfor=172800\n\ntoo long"),
                request("\n\nno time"),
                request("in=60\n\n"),
                request("action=cancel\nid=w7\n\n"),
                request("in=60\n\none"),
                request("in=60\n\ntwo"),
                request("in=60\n\nthree")), T0);
        assertThat(applied.changed()).isTrue();
        assertThat(applied.refused()).containsExactly(
                "--in must be at least 1m",
                "--for must be at most 1d",
                "say when: --in, --every or --until",
                "a wake-up needs a message: what to do when it comes",
                "there is no wake-up w7 to cancel",
                "this session already has 2 wake-ups, the most it may have; cancel one first");
        assertThat(wakeups.stateText(applied.refused())).contains("w1: once").contains("w2: once")
            .contains("Refused at the end of the last turn: there is no wake-up w7 to cancel");
    }

    @Test
    void cancellingByIdOrAll() {
        SessionWakeups wakeups = new SessionWakeups(SETTINGS);
        wakeups.apply(List.of(request("in=60\n\none"), request("in=60\n\ntwo")), T0);
        assertThat(wakeups.apply(List.of(request("action=cancel\nid=w1\n\n")), T0).changed()).isTrue();
        assertThat(wakeups.list()).extracting(SessionWakeups.View::id).containsExactly("w2");
        assertThat(wakeups.cancel("w1")).isFalse();
        wakeups.apply(List.of(request("action=cancel\nid=all\n\n")), T0);
        assertThat(wakeups.isEmpty()).isTrue();
        assertThat(wakeups.stateText(List.of())).isEqualTo("No wake-ups are scheduled.\n");
    }
}

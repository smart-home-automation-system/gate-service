package cloud.cholewa.gate.garage;

import cloud.cholewa.gate.config.DrivewayAlarmProperties;
import cloud.cholewa.gate.database.GarageGateAlertEntity;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Action;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Closed;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Raise;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Remind;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static cloud.cholewa.gate.garage.GarageAlarmEvaluator.LONG;
import static org.assertj.core.api.Assertions.assertThat;

//HAS-554 (owner 2026-11-28): one alarm of the driveway gate - open 10 min, whoever is at home; a repeat every 30 min, at
//most 10; closed ends it with one message; a gate not known does nothing
class DrivewayAlarmEvaluatorTest {

    private static final ZoneId HOUSE = ZoneId.of("Europe/Warsaw");
    private static final DrivewayAlarmProperties PROPERTIES =
        new DrivewayAlarmProperties(Duration.ofMinutes(10), Duration.ofMinutes(30));
    private static final LocalDateTime OPENED = LocalDateTime.of(2026, 12, 2, 18, 0);

    private static List<Action> decide(final GarageState state, final List<GarageGateAlertEntity> episodes,
                                       final int minutesOpen) {
        return DrivewayAlarmEvaluator.decide(new GarageSensors.GarageReading(state, OPENED, null), episodes,
            OPENED.plusMinutes(minutesOpen), HOUSE, PROPERTIES);
    }

    private static GarageGateAlertEntity episode(final int lastMessageMinutes, final int reminders) {
        return new GarageGateAlertEntity(1L, 147L, LONG, OPENED, OPENED.plusMinutes(10),
            OPENED.plusMinutes(lastMessageMinutes), reminders, null);
    }

    @Test
    void should_raise_the_alarm_after_10_minutes_open() {
        assertThat(decide(GarageState.OPEN, List.of(), 9)).isEmpty();
        assertThat(decide(GarageState.OPEN, List.of(), 10)).containsExactly(new Raise(LONG, OPENED));
    }

    @Test
    void should_repeat_every_30_minutes_at_most_10_times() {
        assertThat(decide(GarageState.OPEN, List.of(episode(10, 0)), 39)).isEmpty();
        assertThat(decide(GarageState.OPEN, List.of(episode(10, 0)), 40)).containsExactly(new Remind(episode(10, 0)));
        assertThat(decide(GarageState.OPEN, List.of(episode(310, 10)), 600)).isEmpty();
    }

    @Test
    void should_tell_the_gate_closed_once_for_the_open_episode() {
        assertThat(decide(GarageState.CLOSED, List.of(episode(10, 0)), 20))
            .containsExactly(new Closed(List.of(episode(10, 0))));
        assertThat(decide(GarageState.CLOSED, List.of(), 20)).isEmpty();
    }

    @Test
    void should_do_nothing_while_the_gate_is_not_known() {
        assertThat(decide(GarageState.UNKNOWN, List.of(episode(10, 0)), 120)).isEmpty();
        assertThat(decide(GarageState.UNKNOWN, List.of(), 120)).isEmpty();
    }

    //an open gate without a since is never judged - no time to count from
    @Test
    void should_do_nothing_with_an_open_gate_without_a_since() {
        assertThat(DrivewayAlarmEvaluator.decide(new GarageSensors.GarageReading(GarageState.OPEN, null, null),
            List.of(), OPENED.plusHours(1), HOUSE, PROPERTIES)).isEmpty();
    }

    //closed and opened again between two passes: the episode of the earlier opening is told closed, the new one counts
    //from its own opening
    @Test
    void should_close_the_episode_of_an_earlier_opening() {
        final GarageGateAlertEntity earlier = new GarageGateAlertEntity(1L, 147L, LONG, OPENED.minusHours(1),
            OPENED.minusMinutes(50), OPENED.minusMinutes(50), 0, null);

        assertThat(decide(GarageState.OPEN, List.of(earlier), 1)).containsExactly(new Closed(List.of(earlier)));
        assertThat(decide(GarageState.OPEN, List.of(earlier), 10))
            .containsExactly(new Closed(List.of(earlier)), new Raise(LONG, OPENED));
    }
}

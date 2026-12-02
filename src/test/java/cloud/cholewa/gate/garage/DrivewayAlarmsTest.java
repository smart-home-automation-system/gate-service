package cloud.cholewa.gate.garage;

import cloud.cholewa.gate.config.DrivewayAlarmProperties;
import cloud.cholewa.gate.database.GarageGateAlertEntity;
import cloud.cholewa.gate.database.GarageGateAlertRepository;
import cloud.cholewa.gate.gate.GateDevice;
import cloud.cholewa.gate.gate.GateRegistry;
import cloud.cholewa.gate.household.HouseholdNotifier;
import cloud.cholewa.home.model.HouseholdEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

//HAS-554: one pass of the alarm of the driveway gate - what the evaluator says, told and written once told
class DrivewayAlarmsTest {

    private static final ZoneId HOUSE = ZoneId.of("Europe/Warsaw");
    //19:15 of the house
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T18:15:00Z"), HOUSE);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 2, 19, 15);
    private static final LocalDateTime OPENED = NOW.minusMinutes(10);
    private static final GateDevice GATE = new GateDevice(147, "Gate", "192.0.2.85", 0, List.of(164L));

    private final GateRegistry gateRegistry = mock(GateRegistry.class);
    private final GarageSensors garageSensors = mock(GarageSensors.class);
    private final GarageGateAlertRepository repository = mock(GarageGateAlertRepository.class);
    private final HouseholdNotifier notifier = mock(HouseholdNotifier.class);
    private final DrivewayAlarms alarms = new DrivewayAlarms(gateRegistry, garageSensors, repository, notifier,
        new DrivewayAlarmProperties(Duration.ofMinutes(10), Duration.ofMinutes(30)), CLOCK);

    @BeforeEach
    void setUp() {
        when(gateRegistry.current()).thenReturn(Optional.of(new GateRegistry.GateState(GATE, 1.0, true, NOW)));
        when(garageSensors.stateOf(GATE, NOW)).thenReturn(new GarageSensors.GarageReading(GarageState.OPEN, OPENED, NOW));
        when(repository.save(any())).thenAnswer(saved -> Mono.just(saved.getArgument(0)));
        when(notifier.drivewayGate(any(), any(), any(), anyInt(), any())).thenReturn(Mono.just(true));
    }

    @Test
    void should_tell_the_alarm_and_write_the_episode() {
        alarms.judge(Map.of()).as(StepVerifier::create).verifyComplete();

        verify(notifier).drivewayGate(HouseholdEvent.DRIVEWAY_GATE_OPEN_LONG, GATE, OPENED, 0, NOW);
        verify(repository).save(GarageGateAlertEntity.raised(147L, GarageAlarmEvaluator.LONG, OPENED, NOW));
    }

    //a broker away: nothing written, so the next pass tells it again
    @Test
    void should_write_nothing_of_an_alarm_that_could_not_be_told() {
        when(notifier.drivewayGate(any(), any(), any(), anyInt(), any())).thenReturn(Mono.just(false));

        alarms.judge(Map.of()).as(StepVerifier::create).verifyComplete();

        verify(repository, never()).save(any());
    }

    @Test
    void should_repeat_and_count_the_repeat() {
        final GarageGateAlertEntity episode = new GarageGateAlertEntity(7L, 147L, GarageAlarmEvaluator.LONG,
            NOW.minusMinutes(40), NOW.minusMinutes(30), NOW.minusMinutes(30), 0, null);
        when(garageSensors.stateOf(GATE, NOW))
            .thenReturn(new GarageSensors.GarageReading(GarageState.OPEN, NOW.minusMinutes(40), NOW));

        alarms.judge(Map.of(147L, List.of(episode))).as(StepVerifier::create).verifyComplete();

        verify(notifier).drivewayGate(HouseholdEvent.DRIVEWAY_GATE_OPEN_LONG, GATE, NOW.minusMinutes(40), 1, NOW);
        verify(repository).save(episode.reminded(NOW));
    }

    //the episode ends whatever the closed message came to
    @Test
    void should_tell_the_gate_closed_and_end_its_episode() {
        final GarageGateAlertEntity episode = new GarageGateAlertEntity(7L, 147L, GarageAlarmEvaluator.LONG,
            NOW.minusMinutes(40), NOW.minusMinutes(30), NOW.minusMinutes(30), 0, null);
        when(garageSensors.stateOf(GATE, NOW)).thenReturn(new GarageSensors.GarageReading(GarageState.CLOSED, NOW, NOW));
        when(notifier.drivewayGate(any(), any(), any(), anyInt(), any())).thenReturn(Mono.just(false));

        alarms.judge(Map.of(147L, List.of(episode))).as(StepVerifier::create).verifyComplete();

        verify(notifier).drivewayGate(HouseholdEvent.DRIVEWAY_GATE_CLOSED, GATE, NOW.minusMinutes(40), 0, NOW);
        verify(repository).save(episode.closed(NOW));
    }

    //the episodes of a garage gate are not the driveway gate's
    @Test
    void should_judge_only_the_episodes_of_the_driveway_gate() {
        final GarageGateAlertEntity kate = new GarageGateAlertEntity(8L, 148L, GarageAlarmEvaluator.LONG,
            NOW.minusMinutes(40), NOW.minusMinutes(10), NOW.minusMinutes(10), 0, null);
        when(garageSensors.stateOf(GATE, NOW)).thenReturn(new GarageSensors.GarageReading(GarageState.CLOSED, NOW, NOW));

        alarms.judge(Map.of(148L, List.of(kate))).as(StepVerifier::create).verifyComplete();

        verifyNoInteractions(notifier, repository);
    }

    //without a sensor the state is not known: nothing to judge
    @Test
    void should_judge_nothing_without_a_sensor_or_before_the_registry_was_read() {
        when(gateRegistry.current()).thenReturn(Optional.of(new GateRegistry.GateState(
            new GateDevice(147, "Gate", "192.0.2.85", 0, List.of()), 1.0, true, NOW)));

        assertThat(alarms.nothingToJudge()).isTrue();
        alarms.judge(Map.of()).as(StepVerifier::create).verifyComplete();

        when(gateRegistry.current()).thenReturn(Optional.empty());
        assertThat(alarms.nothingToJudge()).isTrue();
        alarms.judge(Map.of()).as(StepVerifier::create).verifyComplete();

        verifyNoInteractions(garageSensors, notifier, repository);
    }
}

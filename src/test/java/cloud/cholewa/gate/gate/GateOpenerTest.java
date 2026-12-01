package cloud.cholewa.gate.gate;

import cloud.cholewa.gate.config.GateProperties;
import cloud.cholewa.gate.database.GateCommandEntity;
import cloud.cholewa.gate.database.GateCommandRepository;
import cloud.cholewa.gate.error.GateException;
import cloud.cholewa.gate.garage.GarageSensors;
import cloud.cholewa.gate.garage.GarageSensors.GarageReading;
import cloud.cholewa.gate.garage.GarageState;
import cloud.cholewa.gate.household.HouseholdNotifier;
import cloud.cholewa.home.model.GateOpenSource;
import cloud.cholewa.shelly.http.ShellyGen1Client;
import cloud.cholewa.shelly.model.Relay;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GateOpenerTest {

    private static final ZoneId HOUSE = ZoneId.of("Europe/Warsaw");
    private static final Instant START = Instant.parse("2026-11-18T08:00:00Z");
    private static final GateDevice GATE = new GateDevice(147L, "Gate", "192.0.2.85", 0, List.of());
    private static final GateRegistry.GateState SAFE =
        new GateRegistry.GateState(GATE, 1.0, true, LocalDateTime.of(2026, 11, 18, 8, 55));
    private static final GateProperties PROPERTIES = new GateProperties(List.of("10010110001"),
        new GateProperties.Open(Duration.ofSeconds(15)), new GateProperties.Screen(Duration.ofSeconds(60)));

    private final GateRegistry gateRegistry = mock(GateRegistry.class);
    private final ShellyGen1Client shelly = mock(ShellyGen1Client.class);
    private final GateCommandRepository repository = mock(GateCommandRepository.class);
    private final HouseholdNotifier notifier = mock(HouseholdNotifier.class);
    private final GarageSensors garageSensors = mock(GarageSensors.class);
    private final MovableClock clock = new MovableClock(START);
    private final GateOpener opener = new GateOpener(gateRegistry, shelly, repository, notifier, garageSensors, PROPERTIES,
        clock);

    @BeforeEach
    void setUp() {
        when(gateRegistry.current()).thenReturn(Optional.of(SAFE));
        when(shelly.relay(anyString(), anyInt(), anyBoolean())).thenReturn(Mono.just(mock(Relay.class)));
        when(repository.save(any())).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(notifier.gateOpened(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(garageSensors.stateOf(any(GateDevice.class), any())).thenReturn(CLOSED);
    }

    private static final GateDevice WITH_SENSOR = new GateDevice(147L, "Gate", "192.0.2.85", 0, List.of(164L));
    private static final GarageReading CLOSED =
        new GarageReading(GarageState.CLOSED, LocalDateTime.of(2026, 11, 18, 8, 30), LocalDateTime.of(2026, 11, 18, 8, 59));
    private static final GarageReading OPEN =
        new GarageReading(GarageState.OPEN, LocalDateTime.of(2026, 11, 18, 9, 0, 1), LocalDateTime.of(2026, 11, 18, 9, 0, 1));

    private void withSensor() {
        when(gateRegistry.current()).thenReturn(Optional.of(new GateRegistry.GateState(WITH_SENSOR, 1.0, true, null)));
    }

    //HAS-553: a pulse the sensor answered with a change is confirmed, whatever opened the gate
    @Test
    void should_confirm_a_pulse_its_sensor_answered() {
        withSensor();
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).isEmpty();

        when(garageSensors.stateOf(any(GateDevice.class), any())).thenReturn(OPEN);
        clock.moveBy(Duration.ofSeconds(2));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).contains(true);
        clock.moveBy(Duration.ofMinutes(5));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).contains(true);
    }

    //no change within 60 s is not confirmed - judged by the change, never by the clock of the gateway
    @Test
    void should_not_confirm_a_pulse_its_sensor_did_not_answer_within_a_minute() {
        withSensor();
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create).verifyComplete();

        clock.moveBy(Duration.ofSeconds(59));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).isEmpty();
        clock.moveBy(Duration.ofSeconds(1));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).contains(false);
    }

    //a sensor not known now is no answer either way - left out, never false; known again with a change - confirmed
    @Test
    void should_leave_out_the_confirmation_while_the_sensor_is_not_known() {
        final GarageReading unknown = new GarageReading(GarageState.UNKNOWN, null, null);
        when(garageSensors.stateOf(any(GateDevice.class), any())).thenReturn(unknown);
        withSensor();
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();

        clock.moveBy(Duration.ofMinutes(2));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).isEmpty();

        when(garageSensors.stateOf(any(GateDevice.class), any())).thenReturn(OPEN);
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).contains(true);
    }

    //a second pulse within 60 s cancels the check - a gate stopped half-way reports nothing new
    @Test
    void should_cancel_the_check_on_a_second_pulse_within_a_minute() {
        withSensor();
        opener.open(GateOpener.Source.PANEL, null).as(StepVerifier::create).verifyComplete();
        clock.moveBy(Duration.ofSeconds(20));
        opener.open(GateOpener.Source.PANEL, null).as(StepVerifier::create).verifyComplete();

        clock.moveBy(Duration.ofMinutes(2));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).isEmpty();

        opener.open(GateOpener.Source.PANEL, null).as(StepVerifier::create).verifyComplete();
        clock.moveBy(Duration.ofSeconds(60));
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).contains(false);
    }

    //left out for a gate without a sensor, before any pulse, and for a pulse the Shelly did not take
    @Test
    void should_leave_out_the_confirmation_without_a_sensor_or_a_pulse() {
        assertThat(opener.lastCommandConfirmed(WITH_SENSOR)).isEmpty();

        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();
        clock.moveBy(Duration.ofMinutes(2));
        assertThat(opener.lastCommandConfirmed(GATE)).isEmpty();

        withSensor();
        final GateOpener another = new GateOpener(gateRegistry, shelly, repository, notifier, garageSensors, PROPERTIES,
            clock);
        when(shelly.relay(anyString(), anyInt(), anyBoolean())).thenReturn(Mono.error(new IllegalStateException("down")));
        another.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyError(GateException.DeviceFailed.class);
        clock.moveBy(Duration.ofMinutes(2));
        assertThat(another.lastCommandConfirmed(WITH_SENSOR)).isEmpty();
    }

    //HAS-452: a pulse the Shelly took is told to the household, with where from and who
    @Test
    void should_tell_the_household_of_an_opening_the_shelly_took() {
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create).verifyComplete();
        clock.moveBy(Duration.ofSeconds(20));
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();

        verify(notifier).gateOpened(GATE, GateOpenSource.DASHBOARD, "Anna", LocalDateTime.of(2026, 11, 18, 9, 0));
        verify(notifier).gateOpened(GATE, GateOpenSource.SCREEN, null, LocalDateTime.of(2026, 11, 18, 9, 0, 20));
    }

    //HAS-483: the entrance panel - told and logged as the panel, without a member
    @Test
    void should_open_the_gate_for_the_panel_and_tell_it() {
        opener.open(GateOpener.Source.PANEL, null).as(StepVerifier::create).verifyComplete();

        verify(notifier).gateOpened(GATE, GateOpenSource.PANEL, null, LocalDateTime.of(2026, 11, 18, 9, 0));
        verify(repository).save(
            GateCommandEntity.of(LocalDateTime.of(2026, 11, 18, 9, 0), "PANEL", null, GateCommandEntity.OPENED));
    }

    //nothing is told of an opening refused or not taken
    @Test
    void should_tell_nothing_of_an_opening_that_did_not_happen() {
        when(shelly.relay(anyString(), anyInt(), anyBoolean())).thenReturn(Mono.error(new IllegalStateException("timeout")));

        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyError(GateException.DeviceFailed.class);
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyError(GateException.OpenTooSoon.class);

        verify(notifier, never()).gateOpened(any(), any(), any(), any());
    }

    //one "turn on" of the relay of its channel - the auto_off of the relay ends the pulse
    @Test
    void should_turn_the_relay_of_the_gate_on_once_and_log_the_opening() {
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create).verifyComplete();

        verify(shelly).relay("192.0.2.85", 0, true);
        assertThat(logged()).containsExactly(
            GateCommandEntity.of(LocalDateTime.of(2026, 11, 18, 9, 0), "DASHBOARD", "Anna", GateCommandEntity.OPENED));
    }

    //the gate is step-by-step: a second pulse within 15 s would stop or reverse it - refused, and logged
    @Test
    void should_refuse_a_second_opening_within_the_repeat_and_take_one_after_it() {
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();
        clock.moveBy(Duration.ofSeconds(14));
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create)
            .verifyError(GateException.OpenTooSoon.class);
        clock.moveBy(Duration.ofSeconds(1));
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create).verifyComplete();

        verify(shelly, times(2)).relay("192.0.2.85", 0, true);
        assertThat(logged()).extracting(GateCommandEntity::outcome)
            .containsExactly(GateCommandEntity.OPENED, GateCommandEntity.TOO_SOON, GateCommandEntity.OPENED);
    }

    //no answer means it may have moved: never retried, and the next opening still waits out the repeat
    @Test
    void should_send_a_failed_command_once_and_count_it_as_sent() {
        when(shelly.relay(anyString(), anyInt(), anyBoolean())).thenReturn(Mono.error(new IllegalStateException("timeout")));

        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create)
            .verifyError(GateException.DeviceFailed.class);
        opener.open(GateOpener.Source.DASHBOARD, "Anna").as(StepVerifier::create)
            .verifyError(GateException.OpenTooSoon.class);

        verify(shelly, times(1)).relay(anyString(), anyInt(), anyBoolean());
        assertThat(logged()).extracting(GateCommandEntity::outcome)
            .containsExactly(GateCommandEntity.FAILED, GateCommandEntity.TOO_SOON);
    }

    //a relay that does not switch itself off would give the drive a permanent signal; a gate never read is not known
    @Test
    void should_send_nothing_while_the_gate_is_not_known_or_not_safe() {
        when(gateRegistry.current()).thenReturn(Optional.empty());
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create)
            .verifyError(GateException.GateUnavailable.class);

        when(gateRegistry.current()).thenReturn(Optional.of(new GateRegistry.GateState(GATE, 0.0, true, null)));
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create)
            .verifyError(GateException.GateUnavailable.class);

        when(gateRegistry.current()).thenReturn(Optional.of(new GateRegistry.GateState(GATE, null, false, null)));
        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create)
            .verifyError(GateException.GateUnavailable.class);

        verify(shelly, never()).relay(anyString(), anyInt(), anyBoolean());
        assertThat(logged()).extracting(GateCommandEntity::outcome).containsOnly(GateCommandEntity.UNAVAILABLE);
    }

    //the log of the command never fails the opening - the gate has moved
    @Test
    void should_open_the_gate_when_its_log_cannot_be_written() {
        doReturn(Mono.error(new IllegalStateException("database down"))).when(repository).save(any());

        opener.open(GateOpener.Source.SCREEN, null).as(StepVerifier::create).verifyComplete();

        verify(shelly).relay("192.0.2.85", 0, true);
    }

    private List<GateCommandEntity> logged() {
        final ArgumentCaptor<GateCommandEntity> rows = ArgumentCaptor.forClass(GateCommandEntity.class);
        verify(repository, atLeastOnce()).save(rows.capture());
        return rows.getAllValues();
    }

    static final class MovableClock extends Clock {

        private Instant now;

        MovableClock(final Instant now) {
            this.now = now;
        }

        void moveBy(final Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return HOUSE;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

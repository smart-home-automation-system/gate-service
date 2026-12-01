package cloud.cholewa.gate.gate;

import cloud.cholewa.gate.registry.DeviceRegistryClient;
import cloud.cholewa.gate.registry.RegistryCallException;
import cloud.cholewa.home.model.DeviceKind;
import cloud.cholewa.home.model.RoomName;
import cloud.cholewa.home.model.ShellyBinding;
import cloud.cholewa.home.model.SmartDevice;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GateRegistryTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-18T08:00:00Z"), ZoneId.of("Europe/Warsaw"));
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 18, 9, 0);

    private final DeviceRegistryClient registryClient = mock(DeviceRegistryClient.class);
    private final GateSettingsClient settingsClient = mock(GateSettingsClient.class);
    private final GateRegistry registry = new GateRegistry(registryClient, settingsClient, CLOCK);

    private static SmartDevice gate(final long id, final String address, final Integer channel) {
        return SmartDevice.builder().id(id).name("Gate").room(RoomName.GARDEN).kind(DeviceKind.GATE).enabled(true)
            .shelly(ShellyBinding.builder().address(address).generation(1).channel(channel).build()).build();
    }

    private static SmartDevice garage(final long id, final String name, final String address, final long sensor,
                                      final boolean enabled) {
        return SmartDevice.builder().id(id).name(name).room(RoomName.GARAGE).kind(DeviceKind.GATE).enabled(enabled)
            .shelly(ShellyBinding.builder().address(address).generation(1).channel(0).build())
            .openingSensors(List.of(sensor)).build();
    }

    @Test
    void should_know_nothing_before_the_first_read() {
        assertThat(registry.current()).isEmpty();
        assertThat(registry.currentIntercom()).isEmpty();
    }

    private static SmartDevice station(final long id, final Boolean enabled) {
        return SmartDevice.builder().id(id).name("Intercom").kind(DeviceKind.INTERCOM).enabled(enabled).build();
    }

    //HAS-452: the door station of the registry, read in the same pass - the lowest id of the switched-on ones; a failed
    //read keeps it, and never keeps the gate from being read
    @Test
    void should_keep_the_door_station_of_the_registry() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));
        when(registryClient.getIntercoms()).thenReturn(Mono.just(List.of(station(150, true), station(146, true),
            station(140, false))));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.currentIntercom()).contains(new IntercomDevice(146L, "Intercom"));

        when(registryClient.getIntercoms()).thenReturn(Mono.error(new RegistryCallException("database-service answered 503")));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.currentIntercom()).contains(new IntercomDevice(146L, "Intercom"));
        assertThat(registry.current()).isPresent();
    }

    @Test
    void should_keep_the_gate_of_the_registry_with_the_auto_off_of_its_relay() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff("192.0.2.85", 0)).thenReturn(Mono.just(1.0));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).contains(
            new GateRegistry.GateState(new GateDevice(147, "Gate", "192.0.2.85", 0, List.of()), 1.0, true, NOW));
        assertThat(registry.current().orElseThrow().safe()).isTrue();
    }

    //a device that does not answer is not safe to command: its auto_off is not known
    @Test
    void should_make_a_silent_gate_unreachable_and_not_safe() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.error(new IllegalStateException("timeout")));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).hasValueSatisfying(state -> {
            assertThat(state.reachable()).isFalse();
            assertThat(state.autoOff()).isNull();
            assertThat(state.safe()).isFalse();
        });
    }

    @Test
    void should_never_take_a_relay_that_does_not_switch_itself_off_for_safe() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(0.0));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current().orElseThrow().safe()).isFalse();
    }

    //a failed read of the registry keeps the gate read before
    @Test
    void should_keep_the_gate_when_the_registry_cannot_be_read() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        when(registryClient.getGates()).thenReturn(Mono.error(new RegistryCallException("database-service answered 503")));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).map(state -> state.device().id()).contains(147L);
    }

    //a gate removed from the registry, or one the service cannot drive, is no gate
    @Test
    void should_forget_the_gate_the_registry_no_longer_has() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(148, "192.0.2.86", null))));
        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).isEmpty();
    }

    //HAS-552: the driveway gate with its sensor stays the driveway gate - the sensor ids carried, never a garage gate; a
    //gate of the garage without a sensor is neither
    @Test
    void should_keep_the_driveway_gate_with_its_sensor() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(
            gate(147, "192.0.2.85", 0).openingSensors(List.of(164L)),
            garage(148, "Kate", "192.0.2.79", 69L, true),
            garage(130, "Bare", "192.0.2.31", 71L, true).openingSensors(List.of()))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).map(GateRegistry.GateState::device)
            .contains(new GateDevice(147, "Gate", "192.0.2.85", 0, List.of(164L)));
        assertThat(registry.garages()).extracting(state -> state.gate().id()).containsExactly(148L);
    }

    //HAS-473: a gate of the garage with sensors is a garage gate - kept apart with the auto_off of its relay, never the driveway gate,
    //however low its id; a switched-off one is not kept
    @Test
    void should_keep_the_garage_gates_apart_from_the_driveway_gate() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(
            garage(149, "Kris", "192.0.2.29", 70L, true),
            gate(147, "192.0.2.85", 0),
            garage(120, "Off", "192.0.2.30", 71L, false),
            garage(140, "Kate", "192.0.2.78", 72L, true),
            garage(148, "Kate", "192.0.2.79", 69L, true))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));
        when(settingsClient.autoOff("192.0.2.29", 0)).thenReturn(Mono.error(new IllegalStateException("timeout")));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).map(state -> state.device().id()).contains(147L);
        assertThat(registry.garages()).extracting(state -> state.gate().id()).containsExactly(140L, 148L, 149L);
        assertThat(registry.garage(148)).map(GateRegistry.GarageGateState::gate)
            .contains(new GarageGate(148, "Kate", "192.0.2.79", 0, List.of(69L)));
        assertThat(registry.garage(148).orElseThrow().safe()).isTrue();
        assertThat(registry.garage(149).orElseThrow().reachable()).isFalse();
        assertThat(registry.garage(147)).isEmpty();
    }

    @Test
    void should_drive_the_gate_of_the_lowest_id_of_more() {
        when(registryClient.getGates()).thenReturn(Mono.just(List.of(gate(150, "192.0.2.90", 0), gate(147, "192.0.2.85", 0))));
        when(settingsClient.autoOff(anyString(), anyInt())).thenReturn(Mono.just(1.0));

        registry.refreshOnce().as(StepVerifier::create).verifyComplete();

        assertThat(registry.current()).map(state -> state.device().id()).contains(147L);
    }
}

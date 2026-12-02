package cloud.cholewa.gate.garage;

import cloud.cholewa.gate.config.DrivewayAlarmProperties;
import cloud.cholewa.gate.database.GarageGateAlertEntity;
import cloud.cholewa.gate.database.GarageGateAlertRepository;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Action;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Closed;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.EndSilently;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Raise;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Remind;
import cloud.cholewa.gate.gate.GateDevice;
import cloud.cholewa.gate.gate.GateRegistry;
import cloud.cholewa.gate.gate.GateRegistry.GateState;
import cloud.cholewa.gate.household.HouseholdNotifier;
import cloud.cholewa.home.model.HouseholdEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

//The alarm of the driveway gate left open (HAS-554), judged in the pass of the garage alarms (GarageAlarms) on the
//episodes that pass read, by DrivewayAlarmEvaluator - no temperature and no presence is read for it. Only a driveway
//gate with an opening sensor is judged: without one its state is not known. An episode (garage_gate_alert, kind LONG,
//the id of the gate) is written only once its message was told, so a broker away repeats it the next pass; a closed
//gate ends its episodes whatever the closed message came to. Nothing told ever fails the pass (HouseholdNotifier); a
//write that fails is a WARN
@Slf4j
@Component
@RequiredArgsConstructor
public class DrivewayAlarms {

    private final GateRegistry gateRegistry;
    private final GarageSensors garageSensors;
    private final GarageGateAlertRepository repository;
    private final HouseholdNotifier householdNotifier;
    private final DrivewayAlarmProperties properties;
    private final Clock clock;

    //no driveway gate to judge: the registry not read yet, or a gate without a sensor
    public boolean nothingToJudge() {
        return gate().isEmpty();
    }

    public Mono<Void> judge(final Map<Long, List<GarageGateAlertEntity>> episodes) {
        return Mono.defer(() -> gate()
            .map(gate -> judge(gate, episodes.getOrDefault(gate.id(), List.of())))
            .orElseGet(Mono::empty));
    }

    private Optional<GateDevice> gate() {
        return gateRegistry.current()
            .map(GateState::device)
            .filter(device -> !device.sensors().isEmpty());
    }

    private Mono<Void> judge(final GateDevice gate, final List<GarageGateAlertEntity> episodes) {
        final LocalDateTime now = LocalDateTime.now(clock);
        final List<Action> actions = DrivewayAlarmEvaluator.decide(garageSensors.stateOf(gate, now), episodes, now,
            clock.getZone(), properties);
        return Flux.fromIterable(actions)
            .concatMap(action -> act(gate, action, now))
            .then();
    }

    private Mono<Void> act(final GateDevice gate, final Action action, final LocalDateTime now) {
        return switch (action) {
            case Raise(String kind, LocalDateTime openSince) -> raise(gate, kind, openSince, now);
            case Remind(GarageGateAlertEntity episode) -> remind(gate, episode, now);
            case Closed(List<GarageGateAlertEntity> episodes) -> closed(gate, episodes, now);
            //never decided for the driveway gate - its one condition holds while it stands open
            case EndSilently(GarageGateAlertEntity episode) -> write(episode.closed(now));
        };
    }

    private Mono<Void> raise(final GateDevice gate, final String kind, final LocalDateTime openSince,
                             final LocalDateTime now) {
        return householdNotifier.drivewayGate(HouseholdEvent.DRIVEWAY_GATE_OPEN_LONG, gate, openSince, 0, now)
            .filter(Boolean::booleanValue)
            .doOnNext(told -> log.info("Driveway gate {} ({}): open since {}", gate.id(), gate.name(), openSince))
            .flatMap(told -> write(GarageGateAlertEntity.raised(gate.id(), kind, openSince, now)));
    }

    private Mono<Void> remind(final GateDevice gate, final GarageGateAlertEntity episode, final LocalDateTime now) {
        return householdNotifier.drivewayGate(HouseholdEvent.DRIVEWAY_GATE_OPEN_LONG, gate, episode.openSince(),
                episode.reminders() + 1, now)
            .filter(Boolean::booleanValue)
            .flatMap(told -> write(episode.reminded(now)));
    }

    private Mono<Void> closed(final GateDevice gate, final List<GarageGateAlertEntity> episodes,
                              final LocalDateTime now) {
        final LocalDateTime openSince = episodes.stream().map(GarageGateAlertEntity::openSince)
            .min(Comparator.naturalOrder()).orElse(null);
        return householdNotifier.drivewayGate(HouseholdEvent.DRIVEWAY_GATE_CLOSED, gate, openSince, 0, now)
            .thenMany(Flux.fromIterable(episodes))
            .concatMap(episode -> write(episode.closed(now)))
            .then();
    }

    private Mono<Void> write(final GarageGateAlertEntity episode) {
        return repository.save(episode)
            .then()
            .onErrorResume(failure -> {
                log.warn("The alarm episode of the driveway gate {} could not be written: {}", episode.gateId(),
                    failure.toString());
                return Mono.empty();
            });
    }
}

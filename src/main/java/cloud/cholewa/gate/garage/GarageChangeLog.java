package cloud.cholewa.gate.garage;

import cloud.cholewa.commons.scheduling.ScheduledPass;
import cloud.cholewa.gate.database.GarageGateChangeEntity;
import cloud.cholewa.gate.database.GarageGateChangeRepository;
import cloud.cholewa.gate.gate.GateRegistry;
import cloud.cholewa.gate.gate.GateRegistry.GarageGateState;
import cloud.cholewa.gate.gate.GateRegistry.GateState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

//The changes of the state of the garage gates in garage_gate_change (HAS-474), for the timeline of GET /events: a sensor
//that changed its value writes a row for every garage gate that names it, at the time its gateway heard it, a closing
//with since when the gate had stood open. Since HAS-553 also a row for the driveway gate when it names the sensor, marked
//driveway (V9) - the same settle rule, the openings by the remote controls included.
//A change is written only once it held for SETTLE: the sensor of a garage gate bounces where the gate leaves or reaches
//its end (checked on Kate on 2026-11-19 - open, closed, open within 2 s), so the flips that follow each other within
//SETTLE are one change, written with the last of them, and a bounce that ends where it began writes nothing. The flips
//waiting are in memory - one within SETTLE before a restart is not written.
//Never fails nor holds what calls it - the MQTT listener: a flip is only remembered there, the writes are a pass of their
//own, each bounded, a failure a WARN
@Slf4j
@Component
@RequiredArgsConstructor
public class GarageChangeLog {

    static final Duration SETTLE = Duration.ofSeconds(5);
    static final Duration LIMIT = Duration.ofSeconds(4);
    static final Duration WRITE_TIMEOUT = Duration.ofSeconds(3);

    private final GateRegistry gateRegistry;
    private final GarageGateChangeRepository repository;
    private final Clock clock;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();

    /**
     * The flips of one sensor within {@link #SETTLE} of each other: {@code before} - its value before the first of them
     * (the opposite of the first flip), {@code open} / {@code heard} - the last flip, {@code openedHeard} - for a chain
     * that began open, when that opening was heard; {@code at} - when the last flip arrived, on the clock of the cluster
     * (the clock of the gateway runs ahead of it).
     */
    record Pending(boolean before, boolean open, Instant heard, Instant openedHeard, Instant at) {
    }

    //heard - when the gateway heard the new value (now when it gave none); openedHeard - for a closing, when the opening
    //before it was heard (null when not known). Only remembered: the change is written once it settled
    Mono<Void> logChange(final long sensorId, final boolean open, final Instant heard, final Instant openedHeard) {
        return Mono.fromRunnable(() -> {
            final Instant now = clock.instant();
            final Instant when = heard == null ? now : heard;
            pending.compute(sensorId, (id, chain) -> chain == null
                ? new Pending(!open, open, when, openedHeard, now)
                : new Pending(chain.before(), open, when, chain.openedHeard(), now));
        });
    }

    @Scheduled(initialDelayString = "PT5S", fixedDelayString = "PT5S")
    public Mono<Void> writeSettled() {
        return ScheduledPass.bounded("garage changes", LIMIT, () -> Mono.defer(this::writeSettledOnce));
    }

    //a chain that took no flip for SETTLE is taken out - unless a flip replaced it meanwhile - and written when it ended
    //on another value than it began with. One chain after the other, each taken out only when its turn comes: a pass the
    //bound cuts off leaves the chains it did not reach where they were, and puts back the one it was writing
    Mono<Void> writeSettledOnce() {
        final Instant now = clock.instant();
        final List<Map.Entry<Long, Pending>> settled = pending.entrySet().stream()
            .filter(chain -> !now.isBefore(chain.getValue().at().plus(SETTLE)))
            .toList();
        return Flux.fromIterable(settled)
            .concatMap(chain -> settle(chain.getKey(), chain.getValue()))
            .then();
    }

    private Mono<Void> settle(final long sensorId, final Pending chain) {
        return Mono.defer(() -> pending.remove(sensorId, chain) && isChange(sensorId, chain)
            ? write(sensorId, chain).doOnCancel(() -> putBack(sensorId, chain))
            : Mono.empty());
    }

    //a write the bound of the pass cut off is no failure, so nothing else would tell of it: the next pass writes it,
    //unless a newer flip of the sensor took its place meanwhile
    private void putBack(final long sensorId, final Pending chain) {
        if (pending.putIfAbsent(sensorId, chain) == null) {
            log.warn("The change of opening sensor {} was cut off by the bound of the pass - written with the next one",
                sensorId);
        } else {
            log.warn("The change of opening sensor {} was cut off by the bound of the pass and a newer flip took its place"
                + " - not written", sensorId);
        }
    }

    private static boolean isChange(final long sensorId, final Pending chain) {
        if (chain.open() == chain.before()) {
            log.info("Opening sensor {} bounced back to {} - no change", sensorId, chain.open() ? "open" : "closed");
            return false;
        }
        return true;
    }

    private Mono<Void> write(final long sensorId, final Pending chain) {
        final LocalDateTime openSince = chain.open() || chain.openedHeard() == null ? null : house(chain.openedHeard());
        return Flux.fromIterable(rowsOf(sensorId, house(chain.heard()), chain.open(), openSince))
            .concatMap(row -> repository.save(row).timeout(WRITE_TIMEOUT))
            .then()
            .onErrorResume(failure -> Mono.fromRunnable(() -> log.warn(
                "The change of opening sensor {} could not be logged: {}", sensorId, failure.toString())));
    }

    //a row for every garage gate that names the sensor and one for the driveway gate when it names it (HAS-553)
    private List<GarageGateChangeEntity> rowsOf(final long sensorId, final LocalDateTime at, final boolean open,
                                                final LocalDateTime openSince) {
        final Stream<GarageGateChangeEntity> garages = gateRegistry.garages().stream()
            .map(GarageGateState::gate)
            .filter(gate -> gate.sensors().contains(sensorId))
            .map(gate -> GarageGateChangeEntity.of(gate.id(), at, open, openSince));
        final Stream<GarageGateChangeEntity> driveway = gateRegistry.current().stream()
            .map(GateState::device)
            .filter(gate -> gate.sensors().contains(sensorId))
            .map(gate -> GarageGateChangeEntity.ofDriveway(gate.id(), at, open, openSince));
        return Stream.concat(garages, driveway).toList();
    }

    private LocalDateTime house(final Instant instant) {
        return LocalDateTime.ofInstant(instant, clock.getZone());
    }
}

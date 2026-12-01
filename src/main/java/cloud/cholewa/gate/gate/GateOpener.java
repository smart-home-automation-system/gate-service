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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

//Opens the gate (HAS-449): one "turn on" of the relay of its Shelly 1 - the auto_off of the relay ends the pulse - sent
//once and never retried: no answer means the gate may have moved. The gate is step-by-step (a second pulse while it moves
//stops or reverses it), so an opening within gate.open.ignore-repeat-for of the last command sent is refused - the slot
//is taken before the command, so two requests at once send one pulse. Nothing is sent while the gate is not known or its
//relay does not switch itself off. Every opening is logged in gate_command; a failed write of that row never fails the
//opening. A pulse the Shelly took is told to the household (HAS-452) - never failing nor holding the opening for long.
//Since HAS-553 whether the gate moved is told by its opening sensor, the rule of GaragePulser: the since of the gate when
//the pulse went out is kept, a different one later confirms it, none within CONFIRM_WITHIN is not confirmed, and a second
//pulse within that time cancels the check - judged by a change the sensor reports, never by a clock (the clock of the
//gateway runs ahead of the cluster). Every source alike - the screen, the dashboard, the panels
@Slf4j
@Component
@RequiredArgsConstructor
public class GateOpener {

    //the entrance panel at the door since HAS-483
    public enum Source { SCREEN, DASHBOARD, PANEL }

    //the Shelly answers within its response timeout; this bounds a call that hangs below it
    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(10);
    static final Duration WRITE_TIMEOUT = Duration.ofSeconds(30);
    static final Duration CONFIRM_WITHIN = Duration.ofSeconds(60);

    private final GateRegistry gateRegistry;
    private final ShellyGen1Client shellyGen1Client;
    private final GateCommandRepository repository;
    private final HouseholdNotifier householdNotifier;
    private final GarageSensors garageSensors;
    private final GateProperties properties;
    private final Clock clock;

    //the instant the last command was sent to the Shelly, whatever it came to - an instant, so the repeat is judged the
    //same on the night the clocks go back
    private final AtomicReference<Instant> lastSent = new AtomicReference<>();

    //the last pulse the Shelly took, in memory
    private final AtomicReference<Pulse> lastPulse = new AtomicReference<>();

    //the gate it went to, when it was sent, what the sensor had last heard then, and whether a second pulse cancelled its
    //check
    record Pulse(long gate, Instant at, LocalDateTime sinceBefore, boolean cancelled) {
    }

    public Mono<Void> open(final Source source, final String member) {
        return Mono.defer(() -> {
            final Instant instant = clock.instant();
            final LocalDateTime now = LocalDateTime.ofInstant(instant, clock.getZone());
            final GateRegistry.GateState gate = gateRegistry.current().orElse(null);
            if (gate == null || !gate.safe()) {
                return logCommand(now, source, member, GateCommandEntity.UNAVAILABLE)
                    .then(Mono.error(new GateException.GateUnavailable(gate == null
                        ? "The registry knows no gate"
                        : "The relay of the gate does not switch itself off (auto_off " + gate.autoOff() + ")")));
            }
            if (!reserve(instant)) {
                return logCommand(now, source, member, GateCommandEntity.TOO_SOON)
                    .then(Mono.error(new GateException.OpenTooSoon(properties.open().ignoreRepeatFor().toSeconds())));
            }
            final GateDevice device = gate.device();
            final LocalDateTime sinceBefore = garageSensors.stateOf(device, now).since();
            return shellyGen1Client.relay(device.address(), device.channel(), true)
                .timeout(COMMAND_TIMEOUT)
                .then(Mono.defer(() -> {
                    remember(device, instant, sinceBefore);
                    log.info("The gate {} opened from {}{}", device.id(), source, member == null ? "" : " by " + member);
                    return logCommand(now, source, member, GateCommandEntity.OPENED)
                        .then(householdNotifier.gateOpened(device, sourceOf(source), member, now));
                }))
                .onErrorResume(failure -> !(failure instanceof GateException), failure -> {
                    log.warn("The Shelly of the gate {} did not take the opening from {} - it may have moved all the same: {}",
                        device.id(), source, failure.toString());
                    return logCommand(now, source, member, GateCommandEntity.FAILED)
                        .then(Mono.error(new GateException.DeviceFailed(failure.getClass().getSimpleName())));
                });
        });
    }

    //a pulse within CONFIRM_WITHIN of the one before to the same gate cancels the check of both
    private void remember(final GateDevice device, final Instant at, final LocalDateTime sinceBefore) {
        lastPulse.updateAndGet(before -> new Pulse(device.id(), at, sinceBefore,
            before != null && before.gate() == device.id() && at.isBefore(before.at().plus(CONFIRM_WITHIN))));
    }

    /**
     * Whether the last pulse to the gate was answered by its opening sensors: empty - a gate without a sensor, no pulse
     * since the start, its check cancelled by a second pulse, still within CONFIRM_WITHIN without an answer, or a state of
     * the sensors not known now (a silent gateway is no answer either way - missing is never read as not moved); true -
     * the sensors heard a change since; false - none within CONFIRM_WITHIN.
     */
    public Optional<Boolean> lastCommandConfirmed(final GateDevice device) {
        return Optional.ofNullable(lastPulse.get())
            .filter(pulse -> !device.sensors().isEmpty() && pulse.gate() == device.id() && !pulse.cancelled())
            .flatMap(pulse -> answerOf(pulse, garageSensors.stateOf(device, LocalDateTime.now(clock))));
    }

    private Optional<Boolean> answerOf(final Pulse pulse, final GarageReading reading) {
        if (!Objects.equals(reading.since(), pulse.sinceBefore())) {
            return Optional.of(true);
        }
        return reading.state() == GarageState.UNKNOWN ? Optional.empty() : answerAfter(pulse);
    }

    //false once CONFIRM_WITHIN passed without an answer, empty while it has not
    private Optional<Boolean> answerAfter(final Pulse pulse) {
        return clock.instant().isBefore(pulse.at().plus(CONFIRM_WITHIN)) ? Optional.empty() : Optional.of(false);
    }

    private static GateOpenSource sourceOf(final Source source) {
        return switch (source) {
            case SCREEN -> GateOpenSource.SCREEN;
            case DASHBOARD -> GateOpenSource.DASHBOARD;
            case PANEL -> GateOpenSource.PANEL;
        };
    }

    //the slot of a command: refused while the last command sent is younger than ignore-repeat-for
    private boolean reserve(final Instant now) {
        final Duration repeat = properties.open().ignoreRepeatFor();
        while (true) {
            final Instant last = lastSent.get();
            if (last != null && now.isBefore(last.plus(repeat))) {
                return false;
            }
            if (lastSent.compareAndSet(last, now)) {
                return true;
            }
        }
    }

    private Mono<Void> logCommand(final LocalDateTime at, final Source source, final String member, final String outcome) {
        return repository.save(GateCommandEntity.of(at, source.name(), member, outcome))
            .timeout(WRITE_TIMEOUT)
            .then()
            .onErrorResume(failure -> Mono.fromRunnable(() -> log.warn(
                "The command of the gate ({} from {}) could not be logged: {}", outcome, source, failure.toString())));
    }
}

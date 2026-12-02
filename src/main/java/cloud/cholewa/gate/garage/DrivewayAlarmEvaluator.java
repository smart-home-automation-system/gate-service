package cloud.cholewa.gate.garage;

import cloud.cholewa.gate.config.DrivewayAlarmProperties;
import cloud.cholewa.gate.database.GarageGateAlertEntity;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Action;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Closed;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Raise;
import cloud.cholewa.gate.garage.GarageAlarmEvaluator.Remind;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

//What one pass does about the driveway gate (HAS-554, owner 2026-11-28) - pure, so every rule is tested on a clock. One
//alarm, whoever is or is not at home and whatever the weather: the gate open for open-for raises it, it is repeated
//every every while the gate stays open, at most 10 times (the bound of reminder). The gate closed ends it with one
//closed message, and so does an episode of an earlier opening (the gate closed and opened again between two passes). A
//gate not known never alarms and keeps its episode as it is. Its episode is of the kind LONG, by the id of the gate
public final class DrivewayAlarmEvaluator {

    private DrivewayAlarmEvaluator() {
    }

    public static List<Action> decide(
        final GarageSensors.GarageReading reading,
        final List<GarageGateAlertEntity> episodes,
        final LocalDateTime now,
        final ZoneId zone,
        final DrivewayAlarmProperties properties
    ) {
        if (reading.state() == GarageState.UNKNOWN) {
            return List.of();
        }
        if (reading.state() == GarageState.CLOSED) {
            return episodes.isEmpty() ? List.of() : List.of(new Closed(episodes));
        }
        if (reading.since() == null) {
            return List.of();
        }

        final LocalDateTime openSince = reading.since();
        final List<Action> actions = new ArrayList<>();
        final List<GarageGateAlertEntity> earlier = episodes.stream()
            .filter(episode -> !openSince.equals(episode.openSince()))
            .toList();
        if (!earlier.isEmpty()) {
            actions.add(new Closed(earlier));
        }
        final Optional<GarageGateAlertEntity> current = episodes.stream()
            .filter(episode -> openSince.equals(episode.openSince()))
            .findFirst();
        if (current.isEmpty()) {
            if (!GarageAlarmEvaluator.between(openSince, now, zone).minus(properties.openFor()).isNegative()) {
                actions.add(new Raise(GarageAlarmEvaluator.LONG, openSince));
            }
            return actions;
        }
        final GarageGateAlertEntity held = current.get();
        if (held.reminders() < GarageAlarmEvaluator.MAX_REMINDERS
            && !GarageAlarmEvaluator.between(held.lastMessageAt(), now, zone).minus(properties.every()).isNegative()) {
            actions.add(new Remind(held));
        }
        return actions;
    }
}

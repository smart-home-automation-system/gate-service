package cloud.cholewa.gate.config;

import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

/**
 * The alarm of the driveway gate left open (HAS-554, owner 2026-11-28): one alarm, whoever is or is not at home and
 * whatever the weather. Both durations decide when the household is told, so each carries its unit - a bare number is
 * minutes - and its bounds, pinned by a test.
 *
 * @param openFor how long the gate stands open before the alarm (PT10M)
 * @param every   the repeat of the alarm while the gate stays open (PT30M)
 */
@Validated
@ConfigurationProperties(prefix = "gate.driveway.alarm")
public record DrivewayAlarmProperties(
    @NotNull @DurationMin(minutes = 1) @DurationMax(hours = 6) @DurationUnit(ChronoUnit.MINUTES)
    Duration openFor,
    @NotNull @DurationMin(minutes = 5) @DurationMax(hours = 24) @DurationUnit(ChronoUnit.MINUTES)
    Duration every
) {
}

package cloud.cholewa.gate.config;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

//HAS-554: the durations of the alarm of the driveway gate decide when the household is told - a bare number is minutes,
//never milliseconds, each within its bounds
class DrivewayAlarmPropertiesTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static DrivewayAlarmProperties bind(final Map<String, String> overrides) {
        final Map<String, String> values = new HashMap<>(Map.of(
            "gate.driveway.alarm.open-for", "10",
            "gate.driveway.alarm.every", "30"));
        values.putAll(overrides);
        return new Binder(new MapConfigurationPropertySource(values))
            .bind("gate.driveway.alarm", DrivewayAlarmProperties.class).get();
    }

    @Test
    void should_bind_bare_numbers_as_minutes() {
        final DrivewayAlarmProperties properties = bind(Map.of());

        assertThat(properties.openFor()).isEqualTo(Duration.ofMinutes(10));
        assertThat(properties.every()).isEqualTo(Duration.ofMinutes(30));
        assertThat(validator.validate(properties)).isEmpty();
    }

    @Test
    void should_refuse_values_outside_the_bounds() {
        assertThat(validator.validate(bind(Map.of("gate.driveway.alarm.open-for", "1000ms")))).isNotEmpty();
        assertThat(validator.validate(bind(Map.of("gate.driveway.alarm.open-for", "7h")))).isNotEmpty();
        assertThat(validator.validate(bind(Map.of("gate.driveway.alarm.every", "4")))).isNotEmpty();
        assertThat(validator.validate(bind(Map.of("gate.driveway.alarm.every", "25h")))).isNotEmpty();
    }
}

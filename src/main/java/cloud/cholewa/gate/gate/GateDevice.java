package cloud.cholewa.gate.gate;

import cloud.cholewa.home.model.ShellyBinding;
import cloud.cholewa.home.model.SmartDevice;

import java.util.List;
import java.util.Optional;

//The Shelly that pulses the drive of the gate, as the registry holds it (the kind gate, database-service >= 0.26.0): its
//id, its name (the subject of the household message of an opening, HAS-452), its address and the channel of its relay - 0, the one relay of the Shelly 1 (checkGate of the registry). A device
//without its id, its Shelly binding or its channel is not one the service can drive. Since HAS-552 the opening sensors on
//the gate, by their registry ids - none for a gate whose state is not known, the state then left out
public record GateDevice(long id, String name, String address, int channel, List<Long> sensors) {

    public GateDevice {
        sensors = List.copyOf(sensors);
    }

    public static Optional<GateDevice> of(final SmartDevice device) {
        final ShellyBinding shelly = device.getShelly();
        //the address is required in the SDK (@Nonnull); the id and the channel may be left out of an answer
        if (device.getId() == null || shelly == null || shelly.getChannel() == null) {
            return Optional.empty();
        }
        final List<Long> sensors = device.getOpeningSensors() == null ? List.of() : device.getOpeningSensors();
        return Optional.of(new GateDevice(device.getId(), device.getName(), shelly.getAddress(), shelly.getChannel(),
            sensors));
    }
}

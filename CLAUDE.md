# gate-service

The driveway gate and the intercom of the house (epic HAS-442): the events of the Hikvision door station at the
gate, the command of the Shelly that opens the gate, their log and the household told. The scaffold of HAS-446,
from the scaffold of aircon-service (itself from energy-service and water-service): Spring Boot 4.2.0,
cholewa-commons 2.0.0, smart-home-sdk 1.29.0 (HAS-552), shelly-client 2.7.0 with its beans on; port 6016 / 8016 locally,
6200 / 8200 in the cluster, base path `/home/gate`; own database `home-automation-gate`, pool 2, `V1` an empty
baseline; `database-password` mandatory; scheduling off under `test`; the Deployment `Recreate`, never scaled
(state in memory will follow). Org-wide rules: `organization-repository/claude/organization.md`.

Versions since HAS-552: Spring Boot 4.2.0, cholewa-commons 2.0.0, smart-home-sdk 1.29.0 (since 1.26.0
`MemberPermission.AMPLIFIER_UNLOCK` - `HouseholdProfile.permissions` is a list of the enum, so a permission the SDK does not
know fails the check of a member; since 1.27.0 `HouseholdNotification.devices` reads back as `[]`, built as null),
shelly-client 2.7.0. Boot 4.2 moved the classic RabbitMQ support to `spring-boot-starter-rabbitmq` and
`org.springframework.boot.rabbitmq.autoconfigure`; `NotificationRabbitConfig` takes the host and port of the broker from
`RabbitConnectionDetails` (`getFirstAddress()`), never `RabbitProperties.determineHost` / `determinePort` (deprecated for
removal). The plugins the Boot parent manages carry no version of their own.

## Role in the system

- Talks to: the intercom events on `device.prod.gate` of `/device` (HAS-448, the contract in
  `deployment-tools/scripts/hikvision/devices.md`), the Shelly 1 of the gate over HTTP (HAS-449), the household
  category of the notification exchange over a second connection to `/notification` (HAS-452, user `notification`,
  `notification-rabbitmq-password`; `NotificationRabbitConfig` - one more copy of the config kept per service), amx-service
  for the entrance panel woken by a ring (HAS-485, `internal.service.amx`); routed by the gateway under `/gate` (HAS-447).
- Uses libraries: cholewa-commons, smart-home-sdk, shelly-client.
- Database: own database `home-automation-gate`, 2 of the 47 connections of the managed PostgreSQL.
- Integrates with hardware: the Hikvision door station (through the bridge, never directly), the Shelly 1 Gen1 of
  the gate - the device registry holds both (146 `intercom`, 147 `gate` on the channel 0).

## Build & run

- Build + tests: `mvn verify` - **needs a running Docker** since HAS-448 (`IntercomEventRepositoryTest`: the partial
  unique index of V2 on Testcontainers PostgreSQL).
- Local run: `local` Spring profile, port `6016` (Actuator `8016`); in the cluster `6200`, Actuator `8200`.

## Specifics

- **The events of the door station** (HAS-448, `intercom/`): `DeviceEventConsumer` hands every message of
  `device.prod.gate` (every event of every device, about 130 a minute, manual acks, prefetch 3) to
  `IntercomEventRouter`, which drops all but the topics of the bridge for the station `intercom.device` (`gate` - the
  name in DOORBELLS of the bridge) without a word. `Call-state` attributes keep the button for the `ringing` right
  after them; `ringing` is a ring, `dismissed` the end of a call (not answered, rejected or hung up alike - an answer
  publishes nothing), `idle` nothing. **An unlock is read from the attributes of `Door-<n>-relay`** (the door from the
  topic) - one pulse of the relay; the relay states and `Door-unlocked` say it again and are not read. Its time is
  `last_unlocked`, the wall time of the container of the bridge (`intercom.bridge-zone`, UTC), moved into the time of
  the house; **`intercom_event_unlock_uq` (door, occurred_at)** keeps it one row when the bridge publishes it again,
  and `IntercomEventService` completes that refusal. A ring and a dismissed call carry no time: the moment they are
  heard - after a stop of the service, as late as the queue held them (10 min TTL). A call state the bridge publishes only
  with its polling of ISAPI on (`ring`, `onCall`, `error` - off in the manifest) is a WARN, never a row.
  The availability of the bridge (`<entity>.availability`) is `BridgeAvailability`, in memory.
- **The opening of the gate** (HAS-449, `gate/`): `GateRegistry` reads the gate of the registry (`?kind=gate&enabled=true`,
  database-service >= 0.26.0) at the start and every 5 min, and the `auto_off` of its relay from the device
  (`GateSettingsClient`, `GET /settings/relay/<channel>` - shelly-client has no read of Gen1 settings); a gate is
  **safe** only with `auto_off` above 0 - otherwise "turn on" would be a permanent signal to the drive (an ERROR, and an
  alert of the availability monitor). `GateOpener` sends one `relay(address, channel, true)` of `ShellyGen1Client`, never retried
  (no answer: it may have moved); **the slot is taken before the command** - an opening within
  `gate.open.ignore-repeat-for` (PT15S) of the last command sent is `OPEN_TOO_SOON`, so two requests at once send one
  pulse. Every opening, refused ones included, is a row of `gate_command` (V3); a failed write never fails the opening.
- **The screen** (`ScreenOpening`): the router hands every unlock to it while the event is written - **the gate does
  not wait for the database**. `HOUSEHOLDER` from a number of `gate.screens` (`10010110001`, the readable form of
  `control_source`) opens the gate, while younger than `gate.screen.max-age` (PT1M - an unlock that waited in the queue
  through a restart opens nothing) and newer than the last unlock that opened it (the bridge publishing it again). A
  card, a code or another source is stored and opens nothing.
- **The API**: `POST /open?source=dashboard&member=` (the member checked against the profiles, any case, stored as the
  registry spells it) and since HAS-483 `POST /open?source=panel` - the entrance panel at the door (epic HAS-479; amx-service
  calls it when the panel asks), without a member (one sent with it is not stored), `gate opened` told with `source:
  panel` (notification-service >= 0.15.0 words it), the repeat window shared with the screen and the dashboard; the check
  of the member moved from the controller into `GateService.open` (`400` without one for the dashboard). `gate_command`
  takes `PANEL` since **V8** (rehearsed on a throwaway PostgreSQL: 0.10.0 starts over V8), `GET /` and `GET /events?from=&to=` (HAS-450, `GateEventService`: `intercom_event` and
  `gate_command` read newest first and merged by `Flux.mergeComparing`, the commands first into a list so that the
  read holds one connection of the pool of 2 at a time; at most 31 days,
  `INVALID_RANGE`); the codes of `GateError` are wire contract for the dashboard (`GateErrorTest`).
  No question before an opening (owner, 2026-11-16). The first real opening is checked on the gate with the owner.
- **The retention** (HAS-450, `GateRetention`): every night at 03:40 the rows of `intercom_event` and `gate_command`
  older than `gate.retention` (90 days, in days, 31 - 3650, pinned by a test) are deleted, one table after the other,
  each with its own WARN; the bound read inside the chain, the pass bounded at 5 min. After 90 days without a ring
  `GET /` leaves `lastRing` out - no row is no knowledge.
- **The household told** (HAS-452, `household/HouseholdNotifier`, read by notification-service >= 0.12.0): `doorbell
  ringing` at every ring the router hears, once per call - none within `gate.doorbell.ignore-repeat-for` (60 s) of the
  last one told, judged on instants; its subject the door station of the registry (`?kind=intercom`, read by
  `GateRegistry` in the pass of the gate, on its own - a ring before the first read is a WARN and no message),
  `acknowledgePath` `/gate` (the gate page of HAS-454). `gate opened` after a pulse the Shelly took, `source` and
  `member`, the gate of the registry its subject (`GateDevice.name`). A publish is cut off after 30 s and every error is a
  WARN - nothing told ever fails or holds the opening (the dashboard waits for the confirm of the broker, ms, at most
  30 s); the ring is told while it is written (`Mono.when`).
- **The entrance panel woken by a ring** (HAS-485, epic HAS-479, `intercom/EntrancePanel`): at every `ringing` the
  router calls `POST /home/amx/panel/doorbell` of amx-service (>= 2.6.0, over k8s DNS, `internal.service.amx`, its own
  pool) at once, beside the write of the ring and the household message (`Mono.when`) - **on every ring, not behind
  the 60 s window of the household message**: a second press wakes a panel that went to sleep. Bounded at 5 s, every
  failure a WARN and swallowed - a 503 of amx-service (the Office master or its panel server away) is no alert, and
  amx-service down leaves the ring stored and told as before. The panel shows the doorbell page only - no sound, ever.
- **The garage gates** (HAS-473, `garage/`): a gate of the room `garage` with `openingSensors` (database-service >= 0.27.0)
  is a garage gate (`GarageGate`), the driveway gate is the lowest id of the gates of another room, with or without
  sensors (HAS-552; a gate of the garage without a sensor is neither) - `GateRegistry` keeps them apart in one read of
  `?kind=gate&enabled=true`, each garage gate with the `auto_off` of its relay
  (`GarageGateState`). **The registry holds 148 Kate and 149 Kris**, registered disabled in HAS-471 and switched on
  after the deploy of 0.6.0. **`GarageSensors` is the copy of `WindowSensors` of blinds-service** (HAS-290, HAS-420 -
  the third with heating-service, kept by the rule of three copies): the sensors the garage gates name and the BTHome
  gateways of the registry every 5 min (`GarageSensorsRefresh`, the first pass 20 s after the start - the gates are read
  in a pass of their own), which `bthomesensor` component of which gateway is the window object (0x2D) of which sensor
  read from `Shelly.GetComponents` (shelly-client `dynamicComponents`), between two reads the status topics of
  `device.prod.gate` (`GarageEventRouter`, next to the router of the intercom in `DeviceEventConsumer` - each drops
  what is not its own before reading a body). A BLU sensor has no beacon: a state holds while its gateway confirms
  it, `gate.garage.gateway-silent-after` (PT30M, in minutes, 10 min - 24 h); a gate is open when one sensor is,
  not known when one is not known, closed when all are; `since` the time its gateway first heard the deciding
  value - the same value heard again (the sensor of the driveway gate, outdoors, sends every few minutes) only confirms
  it and never moves `since` (HAS-554, 0.16.1).
  **`garage_sensor_reading` (V4)** - per sensor, not per gate as the task planned: the last reading, read back at the
  start as not confirmed (`GarageReadingLoader`, the rule of HAS-419/420), an older reading never replaces a newer
  one (the upsert). `GET /garage`, `/garage/{id}` (`NOT_FOUND_GATE`) - memory only, no query. `GET /garage/alerts`
  (HAS-454, `GarageAlertService`): the episodes of `garage_gate_alert` not closed, the newest first, `kind` in the words of
  the dashboard (cold, empty house, long), `level` alarm or warning (long), the name of the gate from the registry - wire
  contract for the gate page of the dashboard.
- **The state of the driveway gate** (HAS-552, epic HAS-548): `GateDevice` carries the `openingSensors` of the driveway gate
  (164 `Driveway gate`, the BLU sensor on the BTHome gateway 163 `Gate relay`, `bthomesensor:201`), and `GarageSensors`
  reads them with those of the garage gates - the same gateways, topics, `garage_sensor_reading` and silence bound;
  `GET /` adds `gate.state`, `since` and `sensors`, all left out for a gate without a sensor (missing is never closed). The
  availability monitor tells it not known after 5 min as a garage gate (item `driveway:<id>`).
- **The alarm of the driveway gate left open** (HAS-554, `garage/DrivewayAlarms`, owner 2026-11-28): one alarm, whoever is
  or is not at home and whatever the weather - no temperature and no presence is read for it. Judged in the pass of
  `GarageAlarms` (every minute, after the garage gates, on the same read of the episodes; the weather and the presence are
  read only when a garage gate is there) by `DrivewayAlarmEvaluator` - pure, tested on a clock: open for
  `gate.driveway.alarm.open-for` (10 min) raises `driveway gate open long`, repeated every `every` (30 min) while it stays
  open, at most 10 (the bound of `reminder`); the gate closed is one `driveway gate closed` for the open episode (and for
  one of an earlier opening, closed and opened again between two passes); a gate not known does nothing and keeps its
  episode; a driveway gate without a sensor is not judged. Episodes in `garage_gate_alert` (kind `LONG`, `gate_id` 147 -
  no migration), written only once the broker confirmed the message (`HouseholdNotifier.drivewayGate`, subject the gate of
  the registry, `deviceId`, `openSince`, `reminder`, `acknowledgePath` `/gate`; worded by notification-service >= 0.18.0).
  `GET /garage/alerts` serves its open episode with those of the garage gates: `kind` long, **`level` alarm** - told from a
  garage warning by the registry (the driveway gate of `GateRegistry.current()`), so before the first read of the registry
  it reads as a warning without a name. Durations in minutes with bounds, pinned by a test.
- **The history of the driveway gate and its opening confirmed** (HAS-553): `GarageChangeLog` writes its changes beside
  those of the garage gates - the same 5 s settle rule, `garage_gate_change` with `gate_id` 147 and **`driveway` true
  (V9, default false - every older row a garage gate)**, so the kind of a row never depends on whether the registry was
  read; the openings by the remote controls are in it too (no command), and the nightly retention deletes them with the
  rest. `GET /events` serves them as the kind `driveway` (`state`, `openForSeconds` on a closing; `gate` left out as in
  the commands of the driveway gate), read into the same list as the garage changes. `GateOpener` keeps the `since` of
  the gate read before the pulse went out (every source - screen, dashboard, panels) and remembers it once the Shelly
  took it: a different `since` later is `lastCommandConfirmed: true` in `GET /`, none within 60 s `false`, a second pulse
  within 60 s cancels the check, and a state not known now leaves it out (a silent gateway is no answer - never `false`);
  left out without a sensor or without a pulse since the start - in memory, the rule of `GaragePulser`.
- **The pulse of a garage gate and its history** (HAS-474, `garage/GaragePulser`, `GarageChangeLog`): `POST
  /garage/{id}/pulse?source=dashboard&member=` - the member checked by `HouseholdMembers` (shared with `POST /open` since),
  one `relay(address, channel, true)`, never retried, **no repeat window** (owner, 2026-11-18: a second press stops the
  gate half-way); a relay without `auto_off` is `GATE_UNAVAILABLE`. Whether the drive reacted is told by its sensor, not
  by a clock - the clock of the gateway GRID POWER runs a few seconds ahead of the cluster: the `since` of the gate when the
  pulse went out is kept, a different one later confirms it, none within 60 s is `lastCommandConfirmed: false`, a second
  pulse within 60 s cancels the check (null). `gate_command` gains `gate_id` (V6; null for the driveway gate - every row
  before and every opening of it) and the outcome `PULSED` (only with a gate - `gate_command_pulse_of_a_garage_gate`).
  `garage_gate_change` (V6): a row for every garage gate that names a sensor whose **value** changed (`GarageSensors`
  hands `Change.flipped` - the same value heard again is never a change), at the time its gateway heard it, a closing
  with since when it stood open. **A change is written once it held for 5 s** (`GarageChangeLog.SETTLE`, the pass
  `writeSettled` every 5 s): the sensor bounces at both ends of the travel (Kate, 2026-11-19 - open, closed, open within
  2 s), so flips within 5 s of each other are one change at the last of them, a closing keeps since the opening before
  the bounce, and a bounce back to where it began writes nothing; the flips waiting are in memory - one within 5 s of a
  restart is lost; a pass the bound (4 s) cuts off puts back the change it was writing (a WARN) and leaves the rest; `GET /events` adds them as the kind `garage` (`gate`, `state`, `openForSeconds`) and the
  pulses among the commands (`gate`); both read into lists before the stream of the station (the pool of 2); the nightly
  retention deletes them with the other tables.
- **The alarms of a garage gate left open** (HAS-475, `garage/GarageAlarms`, replacing the Shelly cloud scene GARAGE
  NOTIFICATION - its midnight check is not moved, owner 2026-11-18): every minute (bounded at 50 s) the open episodes
  of `garage_gate_alert` (V5, one open per gate and kind - `garage_gate_alert_open_uq`), the temperature outside
  (`WeatherClient`, `GET /home/weather/current` of weather-service over k8s DNS - a stale, missing or failed reading
  is no cold) and who is at home (`PresenceClient` / `HouseOccupancy` - **the fifth copy** of the presence client,
  after light, appliance, water and aircon - kept by the owner's choice, 2026-11-18; unknown is never empty), then `GarageAlarmEvaluator` decides per gate -
  pure, tested on a clock: cold (open `cold-open-for` 15 min, below `cold-below` 15 C), empty house (open while empty
  for `empty-for` 5 min, from the later of the opening and the last to go), long (open `long-after` 30 min, never while
  an alarm holds); a repeat every `alarm-every` 30 min / `warning-every` 1 h, at most 10 (the bound of `reminder` of
  the SDK, owner); a condition gone while the gate stays open ends its episode without a word; closed - one `garage
  gate closed` for every open episode; a gate not known does nothing. **An episode is written only once its message
  was told** (`HouseholdNotifier.garageGate` answers whether the broker confirmed it), so a broker away repeats it the
  next pass. Durations in minutes with bounds, pinned by a test; two times of the house compared in its zone.
- **The availability monitor** (HAS-453, `monitor/`): every minute (`AvailabilityMonitor`, bounded at 55 s, from 2 min after
  the start, nothing before the gates are read) `ShellyReachability` reads the `/status` of the Shelly of every gate at once
  (each bounded at 5 s, its own failure; unreachable since the first pass it did not answer - a WARN, an INFO when back;
  a `/status` without `wifi_sta` is a failed call), then `AvailabilityEvaluator` (pure) judges: the bridge by its
  `availability` topic alone (`BridgeAvailability`, offline - its word or the last will of the broker; **no silence of the
  bridge is judged** - owner 2026-11-19: it publishes nothing while nothing happens at the gate since the motion
  detection of the station is off; a bridge down before a start is not known until it says something), a Shelly not
  answering, a relay with `auto_off` 0 (no bound - at once), a garage gate `UNKNOWN`, the driveway gate with a sensor
  `UNKNOWN` (HAS-552); each but the relay after `gate.monitor.offline-after` (5 min). `gate_availability_alert` (V7, by
  `item` - `bridge`, `shelly:<id>`, `auto-off:<id>`, `garage:<id>`, `driveway:<id>`): a row is written when the alert is due and marked `told` once the broker took it, so
  an alert that never got through is tried again every pass and still announced with the return; one alert, one
  reminder (`reminder-every`, 1 h) and one return a pass on the technical channel, naming everything, no SMS (the
  shape of the monitor of aircon-service). The relay and the garage gate are out since this monitor first saw them so
  (in memory).
- **The write is bounded** (30 s) and tried twice more with a backoff, never for a refusal of the schema; a body that
  is not what its topic carries is a WARN and the message is acknowledged.
- **No picture of the station** (owner, 2026-11-17, HAS-444): the station gives no snapshot over ISAPI or the SDK,
  so nothing here stores or serves one.
- **Every unlock is an opening of the gate** (owner, 2026-11-17): one unlock is one pulse of the relay of the
  station (`ON`, then `OFF`) - react to it once, never to `OFF`.

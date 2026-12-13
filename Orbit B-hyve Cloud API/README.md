# Orbit B-hyve Cloud API

A Hubitat parent/child driver pair that controls Orbit b-hyve irrigation timers through
Orbit's cloud API, with live state over a websocket rather than polling.

## Why the cloud, on purpose

B-hyve battery hose timers (the `HT-` models) are **Bluetooth LE devices**. They do not
join WiFi. A separate mains-powered hub (the `BH-1`) bridges them to Orbit's cloud, and
the phone app reaches a timer by one of two paths: directly over BLE when the phone is
near it, or cloud to hub to timer when it is not.

The direct BLE path is the unreliable one. A common complaint, and the one that prompted
this, is an app that works perfectly from the other side of the country and drops out
standing next to the tap. Driving the cloud API removes that path entirely, so an
integration built this way is more reliable than the vendor app, not less.

Two consequences worth knowing before you build on this:

- **Everything needs internet.** There is no local control. If that is unacceptable,
  this is the wrong product, not the wrong integration.
- **The hub-to-timer link is still BLE and still measurable.** Each timer's status
  carries `rssi` and `phy` (for example `le_1m_1000`). That RSSI is the timer's link to
  the bridge, nothing to do with WiFi. Weak values there explain dropped commands and
  timers that look dead but aren't.

## Contents

| File | Status | Purpose |
| --- | --- | --- |
| `bhyve-connector.groovy` | Working, tested on a C-8 | Parent. Login, device discovery, the websocket, reconnect/backoff, child creation, and all command sending. |
| `bhyve-zone.groovy` | Working, tested on a C-8 | Child. One device per station, Valve + Switch + Battery, with a `runFor(minutes)` command. |

## The API

Not documented by Orbit, and not endorsed by them. Endpoints below were read from the
community `pybhyve` and `bhyve-home-assistant` projects and then confirmed against a live
account. They can change without notice.

### Authenticate

```
POST https://api.orbitbhyve.com/v1/session
Content-Type: application/json

{"session": {"email": "user@example.com", "password": "..."}}
```

The reply carries `orbit_session_token` and `user_id`. Every later REST call sends the
token in an **`Orbit-Session-Token`** header. It is not a bearer token and it is not
`orbit-api-key`, which is the first thing most people get wrong.

Send browser-shaped headers with it:

```
Accept: application/json, text/plain, */*
Referer: https://api.orbitbhyve.com
User-Agent: Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 ...
```

A request made without them once returned `{"message": "not authorized"}` against
credentials that were valid. That observation was not isolated against other causes, so
treat the headers as cheap insurance rather than a proven requirement.

### Discover

```
GET https://api.orbitbhyve.com/v1/devices
Orbit-Session-Token: <token>
```

Returns a list. Two `type` values matter:

- `bridge` — the WiFi hub. Has no zones and nothing to water.
- `sprinkler_timer` — a timer. Carries `num_stations`, a `zones` array of
  `{station, name, sprinkler_type, soil_type, ...}`, `battery` as
  `{percent, mv}`, `is_connected`, and a `status` object holding `run_mode`,
  `rain_delay`, `rssi`, `phy` and `watering_status`.

Station numbers are 1-based and are the identity you command against.

### Live state

```
wss://api.orbitbhyve.com/v1/events
```

First frame after connect:

```json
{"event": "app_connection", "orbit_session_token": "<token>"}
```

Then send `{"event": "ping"}` every 25 seconds. The server does not keep an idle socket
open for you, and a missed ping is the usual cause of a connection that goes quiet
without ever reporting an error.

Inbound events worth handling: `watering_in_progress_notification` (carries
`current_station` and `run_time`), `device_idle`, `change_mode`, `rain_delay`,
`battery_status`, `device_connected` and `device_disconnected`.

### Commands

Commands go **out over the same websocket**, not over REST. Start a station:

```json
{
  "event": "change_mode",
  "mode": "manual",
  "device_id": "<timer id>",
  "timestamp": "2026-12-13T10:55:00Z",
  "stations": [{"station": 1, "run_time": 5}]
}
```

`run_time` is minutes. `timestamp` is UTC in `yyyy-MM-dd'T'HH:mm:ss'Z'`.

Stop by sending the same frame with an **empty** `stations` array. There is no per-station
stop: the command is device level, so stopping any zone stops whatever that timer is
running.

Two hardware behaviours fall out of this and will shape any rule you write on top:

- A timer runs **one station at a time**. Starting station 2 while station 1 is running
  stops station 1.
- Separate timers are independent and run concurrently.

## Hubitat specifics

**The parent must be a driver, not an app.** `interfaces.webSocket` is exposed to drivers
only. Since the whole design hangs off one websocket, the parent that owns it is a virtual
device, and the zones are its children. That is the single constraint that determines the
shape of this integration.

**One session for all zones.** Eight zone devices logging in separately would be eight
sessions and eight sockets. The parent holds one of each and relays.

**Reconnect deliberately.** `webSocketStatus()` reports `status: open`, `status: closing`
and `failure: ...`. On failure this backs off 5, 10, 30, 60 then 300 seconds rather than
retrying tightly, re-authenticates rather than reusing a token the cloud may have expired,
and runs a 15-minute watchdog that forces a reconnect if no frame has arrived in ten
minutes. A tight reconnect loop against a cloud API is how an account gets rate limited.

**Don't poll.** State arrives on the socket. The only REST read after startup is the
watchdog's, every 15 minutes, as a backstop.

## Installing

1. Add both drivers under **Drivers Code**.
2. Create a virtual device using **B-hyve Connector**.
3. Enter the b-hyve email and password in its preferences and save.
4. Press **createZoneDevices**.

One child appears per station, labelled `<timer> - <zone>`, with a network id of
`bhyve-<timer id>-<station>` so children survive relabelling. Each exposes Valve,
Switch, Battery and `runFor(minutes)`, plus `runTime`, `rssi`, `rainDelay` and
`timerOnline` attributes.

`dumpDeviceJson` logs the raw discovery payload, which is the fastest way to see what your
own account returns if a model behaves differently.

## What is not here

- **Programs and schedules.** The vendor's schedule keeps running and is left alone. It
  is also the safety net: if the hub is down, the garden still gets watered. Moving
  scheduling onto Hubitat is a deliberate later step, not a default.
- **Rain delay as a command.** The attribute is read and reported; setting it is not
  implemented, because the payload shape was not confirmed against a live account and
  guessing at a write is how you break someone's irrigation.
- **Flow sensors.** Not present on the hardware this was built against.

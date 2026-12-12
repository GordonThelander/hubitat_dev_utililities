# Findings: Hubitat undocumented internal endpoints

**Date:** 2026-08-22
**Hub:** Gordon Thelander's live C-8 hub 

## Background

An external assessment (`hubitat_undocumented_endpoints_assessment.md`) surveyed the HPM ecosystem for undocumented Hubitat internal HTTP endpoints - the ones under `/hub`, `/hub2`, `/device`, `/installedapp`, `/app`, `/driver`, `/library` that back the Hubitat admin UI but have no published Developer API. Its top recommendation was to wrap these in a dedicated abstraction rather than let ad hoc internal calls leak through application code, and to capability-test each endpoint rather than assume availability from firmware version alone.

This document records what was built from that assessment and what was actually confirmed live, as opposed to what the assessment only inferred from other people's code.

## What was built

Both live in `hubitat-internal-api/` (new standalone folder, local git only, no remote, not published):

- **`HubitatInternalApiLib.groovy`** - a Hubitat native Library (`#include`-able) wrapping 17 read-only endpoints, reusing the `[ok, data, error]` response contract already audited in `hubitat-automation-map`'s `httpFetch()`. Deliberately excludes every write/mutation/admin endpoint (code save/update/delete, reboot, radio/network, factory reset). Includes firmware/hub-identity accessors and two secret-redaction helpers, since `/installedapp/statusJson/{id}` can return other apps' raw settings including OAuth tokens.
- **`InternalEndpointTester.groovy`** - a throwaway Hubitat app that exercises every endpoint in the library and reports PASS/FAIL/CHECK per endpoint, without ever logging or storing a response body.

## Bugs found and fixed before anything ran

1. **`AsyncResponse.getData()` returns raw text, not parsed JSON.** The first draft of the tester read `response.data` and expected an already-parsed `Map`/`List`. On Hubitat's `asynchttpGet`, only `.getJson()` parses the body - `.getData()` always returns the raw string, unlike the synchronous `httpGet` closure's `resp.data`, which Hubitat auto-parses by content type. Left unfixed, every JSON-returning endpoint would have reported a false type mismatch instead of PASS. Fixed with a `readResponseData()` helper that tries `.json` first and falls back to `.data` for the four endpoints that return plain text, not JSON. This exact distinction is why `hubitat-automation-map`'s own async scan code already uses `resp.json`, never `resp.data` - independent confirmation the fix was right before it was ever tested live.
2. **Hubitat's app definition rejects a blank `iconUrl`/`iconX2Url`.** The `definition()` block wouldn't save without them. Fixed with inline base64 data-URI placeholders (a 1x1 transparent PNG) rather than pointing at an external image host that could later 404.

## Live verification results

Run twice against the real hub (2026-08-22, 08:19 and 08:24 - confirmed via the hub's own event log, identical results both times, so not a one-off fluke). All 17 endpoints in the library's catalogue: **17/17 PASS**.

### Fixed, no-argument endpoints (12)

| Endpoint | Result |
|---|---|
| `/hub/details/json` | PASS - Map |
| `/hub/cpuInfo` | PASS - String |
| `/hub/advanced/freeOSMemory` | PASS - Number |
| `/hub/advanced/databaseSize` | PASS - Number |
| `/hub/advanced/internalTempCelsius` | PASS - Number |
| `/device/list/data` | PASS - List |
| `/device/drivers` | PASS - Map |
| `/installedapp/list/data` | PASS - List |
| `/hub2/devicesList` | PASS - Map |
| `/hub2/appsList` | PASS - Map |
| `/hub2/userAppTypes` | PASS - List |
| `/hub2/roomsList` | PASS - Map |

Note: `/device/drivers`, `/hub2/devicesList`, `/hub2/appsList`, and `/hub2/roomsList` returned **Map**, not List, on this firmware - a documentation correction from the original assessment's assumed shape, not a functional problem (the tester accepted either).

### ID-based endpoints (5)

Tested using Automation Map's own live App Code ID (1188) and Installed App ID (3047):

| Endpoint | Result |
|---|---|
| `/device/fullJson/{id}` | PASS - Map |
| `/installedapp/statusJson/{id}` | PASS - Map |
| `/app/ajax/code?id={id}` | PASS - Map |
| `/driver/ajax/code?id={id}` | PASS - Map |
| `/library/ajax/code?id={id}` | PASS - Map |

### In-process device/app/hub properties (8)

A second-pass community scan surfaced eight documentation-gap properties/methods that need no HTTP call at all - added to the library and to the tester (a device picker plus a synchronous check that runs before the HTTP queue). Tested against CoCoHue Motion Sensor, a virtual/LAN-integration device:

| Property | Result |
|---|---|
| `location.hub.uptime` | PASS - `10453` |
| `app.getInstallationState()` | PASS - `INCOMPLETE` |
| `device.controllerType` | CHECK - not available |
| `device.disabled` | PASS - `false` |
| `device.getData()` | PASS - `[:]` (empty on this device) |
| `device.getTypeName()` | PASS - `CoCoHue Motion Sensor` |
| `device.driverType` | PASS - `usr` |
| `device.lastActivity` | PASS - `2026-08-22 01:52:04+0000` |
| `device.status` | PASS - `ACTIVE` |

The one `CHECK` is expected, not a bug: `controllerType` looks to be populated for native radio devices (the scan's own examples were `ZGB`/`ZWV`/`LNK`/`MAT`), and a virtual child device created by an integration has no radio protocol of its own to report. Worth re-testing against a native Zigbee or Z-Wave device to confirm it populates there. `INCOMPLETE` on the tester's own installation state is plausible but unconfirmed - Hubitat likely marks an app COMPLETE only once its config page is submitted through the normal install flow, which this test pass may not have triggered.

## What is confirmed vs. still open

**Confirmed on real hardware:** every HTTP endpoint path in the library is reachable, returns HTTP 200, and returns a usable type on Gordon's C-8 hub, reproducibly. 7 of 8 in-process properties also confirmed against a real device; `controllerType` is unconfirmed pending a test against a native radio device.

**Not yet confirmed:** the library file itself (`HubitatInternalApiLib.groovy`) has never been `#include`d into a real app. Only the raw endpoint paths and properties were tested, via the standalone tester app's own duplicated logic, not through the library's own functions (`hiaFetch`, `hiaAsyncFetch`, `hiaProbeCompatibility`, `hiaRedactUrl`, `hiaRedactIfSecretLike`, or the new `hiaDevice*`/`hiaApp*`/`hiaHubUptime` accessors). That is the next real test, whenever the library gets wired into a project.

**Two gaps noticed in `hubitat-automation-map` while researching the existing `httpFetch()` pattern, not acted on (out of scope for this work, flagged here only):**
- It never records `location.hub.firmwareVersionString`, despite the source assessment recommending this for compatibility diagnostics.
- `extractRuleEndpoints()` (`apps/automation_map.groovy:3396`) renders raw `httper.*` webhook URLs unredacted in the graph/flowchart - if a rule's HTTP action embeds an API key in its URL, it would currently render verbatim.

## Reference

- `hubitat_undocumented_endpoints_assessment.md` - the source assessment this work is based on.
- `HubitatInternalApiLib.groovy` / `README.md` - the library and its endpoint catalogue.
- `InternalEndpointTester.groovy` - the app used to produce the results above; installed instance id **3052** on Gordon's hub.

/**
 *  Samsung TV (IR)
 *
 *  Drives a Samsung television through a Tuya IR blaster over the LAN. No cloud.
 *
 *  The codes are SYNTHESISED, not learned. Samsung's remote protocol is public: a
 *  32-bit frame carrying the address byte twice, then the data byte and its
 *  complement. Every code below was validated against that structure and decoded
 *  back to the value it was built from before it was ever transmitted
 *  (samsung_codes.py). Tuya's cloud cannot supply raw codes for a library remote,
 *  so generating them is the only route to local control.
 *
 *  on() and off() use Samsung's DISCRETE power codes, confirmed on this television
 *  on 2026-12-11, rather than the power toggle. A toggle would leave the hub acting
 *  on a state it cannot observe. Note that "off" on a Frame means Art Mode, which is
 *  how that television rests - it is not mains-off.
 *
 *  The protocol-3.3 wire code below is identical to the Tuya IR Blaster driver's.
 */

import groovy.json.JsonOutput
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

metadata {
    definition(name: 'Samsung TV (IR)', namespace: 'tuyalan', author: 'Gordon Thelander') {
        capability 'Actuator'
        capability 'Switch'

        command 'artMode'
        command 'chromecast'
        command 'screenOff'
        command 'artWake'
        command 'powerToggle'
        command 'releaseBlaster'
        attribute 'mode', 'string'
        // art = artwork showing, dark = panel off, tv = on an input. The hub cannot read
        // this back from the television (its PowerState says "standby" for both art and
        // dark, and has been seen saying "on" while the artwork was up), so it is tracked
        // from the commands sent. A rule that must not interrupt viewing reads this.
        attribute 'screen', 'string'
        attribute 'volume', 'number'
        capability 'AudioVolume'
        capability 'Refresh'
        command 'setVolume', [[name: 'Level*', type: 'NUMBER', description: '0-100']]
        command 'volumeUp'
        command 'volumeDown'
        command 'mute'
        command 'source'
        command 'hdmi'
        command 'press', [
            [name: 'Key*', type: 'STRING', description: 'Any key name from the table']
        ]
    }

    preferences {
        input name: 'deviceIp', type: 'string', title: 'Blaster IP address', required: true
        input name: 'deviceId', type: 'string', title: 'Blaster Tuya device ID', required: true
        input name: 'localKey', type: 'password', title: 'Blaster local key', required: true
        input name: 'tvIp', type: 'string', title: 'Television IP address (reads the real state and volume)', required: false
        input name: 'pollMinutes', type: 'enum', title: 'How often to read the television state',
              options: ['0': 'never', '1': 'every minute', '5': 'every 5 minutes', '15': 'every 15 minutes'],
              defaultValue: '5', required: false
        input name: 'tvClientName', type: 'string', title: 'Name this hub shows on the television',
              defaultValue: 'Hubitat Frame TV', required: false
        input name: 'logEnable', type: 'bool', title: 'Enable debug logging', defaultValue: true
    }
}

@groovy.transform.Field
static final Map<String, String> KEYS = [
    'back': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCMwIzApgGMwIzAjMCmAYzApgGMwKYBjMCMwIzAjMCMwKYBjMCMwIzApgGMwIwdQ==',
    'channelDown': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzAjMCMwIzAjMCmAYzApgGMwKYBjMCmAYzAjMCMwKYBjMCmAYzApgGMwIwdQ==',
    'channelUp': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzAjMCMwKYBjMCMwIzAjMCMwIzAjMCmAYzAjMCMwKYBjMCmAYzAjMCMwKYBjMCmAYzApgGMwIwdQ==',
    'down': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzAjMCMwIzAjMCmAYzApgGMwIzAjMCMwIzApgGMwKYBjMCmAYzApgGMwIzAjMCMwIzApgGMwIwdQ==',
    'exit': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCmAYzApgGMwIzAjMCmAYzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzApgGMwIzAjMCmAYzApgGMwIwdQ==',
    'hdmi': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCMwIzApgGMwIzAjMCMwIzAjMCMwKYBjMCMwIzAjMCMwKYBjMCMwIzApgGMwKYBjMCmAYzAjMCMwIwdQ==',
    'hdmi1': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzApgGMwIzAjMCmAYzApgGMwKYBjMCMwIzApgGMwKYBjMCMwIzApgGMwIzAjMCMwIzAjMCMwIwdQ==',
    'hdmi2': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwKYBjMCmAYzAjMCMwKYBjMCmAYzAjMCMwIzAjMCMwIzAjMCMwIzAjMCmAYzAjMCMwIwdQ==',
    'home': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzApgGMwKYBjMCmAYzApgGMwIzAjMCMwIzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzApgGMwIwdQ==',
    'left': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCmAYzAjMCMwIzAjMCmAYzApgGMwIzAjMCMwIzApgGMwIzAjMCmAYzApgGMwIzAjMCMwIzApgGMwIwdQ==',
    'menu': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzApgGMwKYBjMCMwIzAjMCMwIzAjMCmAYzAjMCMwKYBjMCMwIzAjMCMwKYBjMCmAYzApgGMwIwdQ==',
    'mute': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCmAYzApgGMwIwdQ==',
    'ok': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCmAYzApgGMwIzAjMCmAYzApgGMwKYBjMCMwIzApgGMwIzAjMCMwIzApgGMwIwdQ==',
    'pause': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzApgGMwIzAjMCMwIzApgGMwIzAjMCmAYzAjMCMwKYBjMCMwIzApgGMwKYBjMCMwIzApgGMwIwdQ==',
    'play': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCmAYzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzAjMCMwIzAjMCmAYzApgGMwKYBjMCMwIzApgGMwIwdQ==',
    'powerOff': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCMwIzAjMCMwKYBjMCmAYzApgGMwKYBjMCMwIzAjMCMwKYBjMCmAYzAjMCMwIwdQ==',
    'powerOn': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzApgGMwKYBjMCMwIzAjMCMwKYBjMCMwIzApgGMwKYBjMCMwIzAjMCMwKYBjMCmAYzAjMCMwIwdQ==',
    'powerToggle': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCmAYzAjMCMwKYBjMCmAYzApgGMwKYBjMCmAYzApgGMwIwdQ==',
    'right': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzAjMCMwIzAjMCmAYzApgGMwIzAjMCmAYzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzApgGMwIwdQ==',
    'source': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCmAYzApgGMwKYBjMCmAYzApgGMwIwdQ==',
    'stop': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzAjMCMwIzAjMCMwIzApgGMwIzAjMCmAYzAjMCMwIzAjMCmAYzApgGMwKYBjMCMwIzApgGMwIwdQ==',
    'up': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCmAYzApgGMwIzAjMCmAYzApgGMwKYBjMCmAYzApgGMwIzAjMCMwIzApgGMwIwdQ==',
    'volumeDown': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCMwIzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCMwIzApgGMwKYBjMCmAYzApgGMwIwdQ==',
    'volumeUp': 'lBGUETMCmAYzApgGMwKYBjMCMwIzAjMCMwIzAjMCMwIzAjMCMwKYBjMCmAYzApgGMwIzAjMCMwIzAjMCMwIzAjMCMwIzApgGMwKYBjMCmAYzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCMwIzAjMCmAYzApgGMwKYBjMCmAYzApgGMwIwdQ==',
]

// ===================== lifecycle =====================

void installed() { initialize() }

void updated() { initialize() }

void initialize() {
    state.seqno = 0
    state.pending = null
    state.socketOpen = false
    schedulePolling()
    runIn(2, 'refresh')
}

// ===================== commands =====================

void on() { chromecast() }

void off() { screenOff() }

// The Frame's "off" is Art Mode, not a dark screen. A truly dark screen comes from
// HOLDING power on the handset, and infrared cannot wake it from there - so that state
// is deliberately not exposed. A button that cannot be undone is worse than no button.
// Entering art mode depends on where the screen is now, and getting this wrong is what
// makes a rule interrupt someone's programme:
//   from an input  - the discrete infrared power-off code, which on a Frame means art;
//   from dark      - ONE power press over the network, because infrared cannot wake a
//                    dark panel at all (measured 12 Dec: a power toggle sent by infrared
//                    while the panel was dark did nothing whatsoever).
void artMode() {
    if (device.currentValue('screen') == 'dark') {
        sendEvent(name: 'screen', value: 'art')
        sendEvent(name: 'mode', value: 'art')
        tvPowerPress()
        runIn(8, 'refresh')
        return
    }
    press('powerOff')
    sendEvent(name: 'switch', value: 'off')
    sendEvent(name: 'mode', value: 'art')
    sendEvent(name: 'screen', value: 'art')
    runIn(8, 'refresh')
}

// Discrete power-on always wakes this set on to the aerial tuner, never the HDMI input,
// so the input has to follow once the panel is up. Both codes are discrete, so this
// lands on the Chromecast whether the TV was in Art Mode, on another input, or already
// where it should be - which is what a motion rule needs.
// NEVER leave the set on the aerial tuner: with no aerial connected it shows a dead
// "Aerial Cable: Disconnected" screen that no other code recovers from cleanly.
// Discrete powerOn always wakes this Frame onto that tuner, so the input key follows it,
// and a second one follows that in case the first arrives before the panel is ready.
// The discrete hdmi1 code is documented and acknowledged by the blaster, but this 2022
// set ignores it; the generic hdmi key is what actually moves the input.
void chromecast() {
    press('powerOn')
    runIn(6, 'selectChromecast')
}

// ---- real state, read from the television itself ----
// Infrared is one-way, so this driver used to report whatever it last COMMANDED, which
// went wrong the moment anything else touched the TV - a handset, the Chromecast, a
// person. The television answers an unauthenticated info request, so the state can just
// be read instead of assumed. PowerState reads 'standby' in Art Mode and 'on' in TV mode;
// it cannot tell art-showing from a dark panel, and nothing exposed by this TV can.
void refresh() {
    if (!tvIp) { return }
    try {
        httpGet([uri: "http://${tvIp}:8001/api/v2/", timeout: 8,
                 contentType: 'application/json']) { resp ->
            String power = resp?.data?.device?.PowerState?.toString()
            // MEASURED 12 Dec 2026, and it is the whole reason this method stays this
            // small: with the artwork up and the art API itself answering artmode=on,
            // PowerState read "on" three times in a row. So "on" does NOT mean someone
            // is watching, and "standby" does not separate artwork from a dark panel.
            // PowerState tells us one thing only - the set is reachable and awake - so
            // that is the only thing recorded here.
            //
            // mode and screen are therefore left to the commands that caused them.
            // That makes them accurate whenever the hub drove the change and stale if
            // somebody uses the handset, which is the honest state of affairs: an
            // automation reading them is told what the hub last did, not a guess
            // dressed up as a reading. An earlier version of this method set
            // screen = 'tv' here to try to catch manual viewing, which looked helpful
            // and would in fact have overwritten a perfectly good 'art' every five
            // minutes and stopped any rule gated on it from ever firing.
            if (power == 'on') {
                sendEvent(name: 'switch', value: 'on')
            } else if (power == 'standby') {
                sendEvent(name: 'switch', value: 'off')
            }
        }
    } catch (Exception e) {
        if (logEnable) { log.debug "Samsung TV: no answer from ${tvIp} (${e.message})" }
    }
}

void schedulePolling() {
    unschedule('refresh')
    int mins = (pollMinutes ?: '5') as int
    if (mins > 0) { schedule("0 */${mins} * * * ?", 'refresh') }
}

// ---- volume ----
// The TV answers a volume READ over UPnP but refuses a write with a 501, and infrared
// reports nothing at all. So an absolute level is reached by reading the real volume
// first and sending only the difference as steps - no flooring, no guessing, and it
// lands on the number whatever the TV was on.
void setVolume(BigDecimal level) {
    if (!tvIp) {
        log.warn 'Samsung TV: set the television IP preference before using setVolume'
        return
    }
    state.volumeTarget = Math.max(0, Math.min(100, level.intValue()))
    String soap = '<?xml version="1.0" encoding="utf-8"?>' +
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"' +
        ' s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>' +
        '<u:GetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">' +
        '<InstanceID>0</InstanceID><Channel>Master</Channel>' +
        '</u:GetVolume></s:Body></s:Envelope>'
    try {
        httpPost([
            uri              : "http://${tvIp}:9197",
            path             : '/upnp/control/RenderingControl1',
            headers          : ['SOAPAction':
                '"urn:schemas-upnp-org:service:RenderingControl:1#GetVolume"'],
            requestContentType: 'text/xml',
            contentType      : 'text/xml',
            body             : soap,
            timeout          : 10,
        ]) { resp -> onVolumeRead(resp) }
    } catch (Exception e) {
        log.warn "Samsung TV: could not read the volume from ${tvIp} (${e.message})"
    }
}

void onVolumeRead(resp) {
    String text = resp?.data?.toString() ?: ''
    java.util.regex.Matcher m = (text =~ /<CurrentVolume>(\d+)<\/CurrentVolume>/)
    if (!m.find()) {
        log.warn 'Samsung TV: the television did not report a volume'
        return
    }
    int current = m.group(1) as int
    int target = (state.volumeTarget ?: current) as int
    sendEvent(name: 'volume', value: current)
    int delta = target - current
    if (delta == 0) { return }
    state.volumeKey = (delta > 0) ? 'volumeUp' : 'volumeDown'
    state.volumeSteps = Math.abs(delta)
    sendVolumeStep()
}

// One step per send, chained rather than looped: each infrared frame is its own socket
// write, and firing them in a tight loop loses all but the last.
void sendVolumeStep() {
    int left = (state.volumeSteps ?: 0) as int
    if (left <= 0) {
        sendEvent(name: 'volume', value: state.volumeTarget)
        return
    }
    press(state.volumeKey as String)
    state.volumeSteps = left - 1
    runInMillis(900, 'sendVolumeStep')
}

void selectChromecast() {
    press('hdmi')
    runIn(4, 'confirmChromecast')
}

void confirmChromecast() {
    press('hdmi')
    sendEvent(name: 'switch', value: 'on')
    sendEvent(name: 'mode', value: 'tv')
    sendEvent(name: 'screen', value: 'tv')
    runIn(8, 'refresh')
}

// A DARK SCREEN, which is what "off" means here. Infrared cannot produce it: the
// discrete powerOff code only reaches Art Mode, and a power toggle sent by infrared while
// the artwork is showing does nothing at all (both measured on the hub, 12 Dec).
// One power press over the television's own network channel does produce it, but only
// from Art Mode - sent from a live input it merely returns to Art Mode. So this goes
// through Art Mode first when it has to, and the panel is dark about nine seconds later.
// MEASURED 12 Dec 2026, and it is what makes the guard below possible: the television's
// own art channel answers get_artmode_status with "on" while the artwork is up AND while
// the panel is dark, and with "off" the moment a real input is showing. PowerState cannot
// do this - it reads "on" for all three. So this one reading answers the only question
// that matters before darkening a screen: is somebody watching it?
//
// Hence screenOff asks first and does nothing at all if an input is live. A rule, a
// dashboard button and an assistant all go through here, so none of them can black out
// somebody's programme. If the question cannot be asked (the set is unreachable, the
// channel refuses), it goes ahead: the nightly darkening has to keep working, and the
// alternative is a lit panel all night.
void screenOff() {
    askArtStatus('screenOff')
}

// For automations: bring the artwork back ONLY if the set is in art mode with the panel
// dark. Unlike artMode, which is the manual button and always obeys, this stands down
// when an input is live, so motion in the room cannot pull somebody off their programme.
void artWake() {
    askArtStatus('artWake')
}

void askArtStatus(String intent) {
    if (!tvIp) {
        log.warn 'Samsung TV: no television IP set, so art mode cannot be read'
        if (intent == 'screenOff') { screenOffUnchecked() }
        return
    }
    state.artIntent = intent
    String shown = (tvClientName ?: 'Hubitat Frame TV').bytes.encodeBase64().toString()
    String url = "wss://${tvIp}:8002/api/v2/channels/com.samsung.art-app?name=${shown}"
    if (state.tvToken) { url = url + "&token=" + state.tvToken }
    try {
        interfaces.webSocket.connect(url, ignoreSSLIssues: true)
        // If the television never answers, do not leave the job half done.
        runIn(12, 'artStatusTimedOut')
    } catch (e) {
        state.remove('artIntent')
        log.warn "Samsung TV: could not ask the television about art mode: ${e.message}"
        if (intent == 'screenOff') { screenOffUnchecked() }
    }
}

void artStatusTimedOut() {
    String intent = state.artIntent
    if (!intent) { return }
    state.remove('artIntent')
    log.warn 'Samsung TV: the television did not say whether art mode is on'
    closeTvSocket()
    if (intent == 'screenOff') { runIn(2, 'screenOffUnchecked') }
}

// What screenOff used to do on its own, kept for when the television will not answer.
void screenOffUnchecked() {
    if (device.currentValue('mode') == 'tv') {
        artMode()
        runIn(9, 'tvPowerPress')
        runIn(11, 'markDark')
    } else {
        tvPowerPress()
        runIn(2, 'markDark')
    }
}

// The answer arrives here, and it decides the job.
void artStatusAnswer(String value) {
    String intent = state.artIntent
    state.remove('artIntent')
    unschedule('artStatusTimedOut')
    closeTvSocket()
    boolean artModeOn = (value == 'on')
    if (!artModeOn) {
        // An input is live. Record it, which also corrects a screen left stale by
        // somebody using the handset, and leave the television alone.
        sendEvent(name: 'screen', value: 'tv')
        sendEvent(name: 'mode', value: 'tv')
        sendEvent(name: 'switch', value: 'on')
        if (intent) { log.info "Samsung TV: an input is showing, so ${intent} was left undone" }
        return
    }
    if (device.currentValue('screen') == 'tv') { sendEvent(name: 'screen', value: 'art') }
    String screen = device.currentValue('screen')
    if (intent == 'screenOff') {
        if (screen == 'dark') { if (logEnable) { log.debug 'Samsung TV: already dark' }; return }
        runIn(2, 'tvPowerPress')
        runIn(4, 'markDark')
    } else if (intent == 'artWake') {
        if (screen != 'dark') { if (logEnable) { log.debug 'Samsung TV: artwork already showing' }; return }
        sendEvent(name: 'screen', value: 'art')
        sendEvent(name: 'mode', value: 'art')
        runIn(2, 'tvPowerPress')
    }
}

// The television authorises ONE client at a time, by the name below, with an on-screen
// Allow box that times out in seconds. Until somebody presses Allow every key is accepted
// here and silently discarded there. The token it hands back is kept so it is asked once.
// Nothing else may hold this channel at the same time: a second client connecting
// invalidates this one, which is exactly how a whole evening was lost on 11 December.
void markDark() { sendEvent(name: 'screen', value: 'dark') }

void tvPowerPress() {
    if (!tvIp) { log.warn 'Samsung TV: no television IP set, cannot reach the screen-off'; return }
    String shown = (tvClientName ?: 'Hubitat Frame TV').bytes.encodeBase64().toString()
    String url = "wss://${tvIp}:8002/api/v2/channels/samsung.remote.control?name=${shown}"
    if (state.tvToken) { url = url + "&token=" + state.tvToken }
    state.tvKeyPending = 'KEY_POWER'
    try {
        interfaces.webSocket.connect(url, ignoreSSLIssues: true)
    } catch (e) {
        state.tvKeyPending = null
        log.warn "Samsung TV: could not reach the television: ${e.message}"
    }
}

// Sent once the television has accepted us, never before: a key sent ahead of the
// handshake is dropped without a word.
void sendTvKey(String key) {
    String frame = JsonOutput.toJson([
        method: 'ms.remote.control',
        params: [Cmd: 'Click', DataOfCmd: key, Option: 'false', TypeOfRemote: 'SendRemoteKey']
    ])
    interfaces.webSocket.sendMessage(frame)
    state.remove('tvKeyPending')
    runIn(3, 'closeTvSocket')
}

void closeTvSocket() {
    try { interfaces.webSocket.close() } catch (ignored) { }
    state.tvKeyPending = null
}

void webSocketStatus(String message) {
    if (logEnable) { log.debug "Samsung TV: television socket ${message}" }
    if (message?.toLowerCase()?.contains('failure')) {
        state.tvKeyPending = null
        log.warn 'Samsung TV: the television refused the connection. If this is the first ' +
                 'time, press Allow on the television when the box appears, then try again.'
    }
}

void powerToggle() { press('powerToggle') }

void volumeUp() { press('volumeUp') }

void volumeDown() { press('volumeDown') }

void mute() { press('mute') }

void source() { press('source') }

void hdmi() { press('hdmi') }

void press(String key) {
    String code = KEYS[key]
    if (!code) {
        log.warn "Samsung TV: no such key '${key}'. Known keys: ${KEYS.keySet().sort().join(', ')}"
        return
    }
    sendCode(code)
}

void sendCode(String base64Code) {
    // The blaster wants the pulse data prefixed with a literal '1', and acknowledges
    // the frame but never reports whether the infrared actually went out.
    Map payload = [
        control: 'send_ir',
        type   : 0,
        head   : '',
        key1   : '1' + base64Code
    ]
    Map body = [
        devId: deviceId,
        uid  : deviceId,
        t    : String.valueOf((long) (now() / 1000)),
        dps  : ['201': JsonOutput.toJson(payload)]
    ]
    transmit(JsonOutput.toJson(body))
}

/**
 *  Hubitat's rawSocket connect() and sendMessage() are asynchronous, so the socket
 *  must not be closed in the same call - that aborts the write and logs a success.
 *  It is released shortly afterwards instead, because a Tuya device accepts only ONE
 *  local connection and holding it locks the owner out of the Tuya app.
 */
void transmit(String json) {
    byte[] frame = packFrame33(keyBytes(), nextSeqno(), 0x07, json.getBytes('UTF-8'))
    state.pending = toHex(frame)
    if (state.socketOpen) {
        sendPending()
    } else {
        openSocket()
        runInMillis(1200, 'sendPending')
    }
}

void openSocket() {
    try {
        interfaces.rawSocket.connect(deviceIp, 6668, byteInterface: true)
        state.socketOpen = true
    } catch (e) {
        state.socketOpen = false
        log.warn "Samsung TV: connect to ${deviceIp} failed: ${e.message}"
    }
}

void sendPending() {
    String hex = state.pending
    if (!hex) { return }
    try {
        interfaces.rawSocket.sendMessage(hex)
        if (logEnable) { log.debug "Samsung TV: sent ${(int) (hex.length() / 2)} bytes" }
    } catch (e) {
        state.socketOpen = false
        log.warn "Samsung TV: send failed: ${e.message}"
    }
    state.pending = null
    runInMillis(1500, 'releaseBlaster')
}

// The blaster accepts ONE connection at a time: hold it open and the owner is locked out
// of the Tuya app, and the cloud reports the device offline. Every send schedules this
// 1.5 s later, so the release is automatic; the device-page button is the escape hatch
// for when a send has gone wrong and left the socket held.
void releaseBlaster() {
    try { interfaces.rawSocket.close() } catch (ignored) { }
    state.socketOpen = false
}

// Hubitat hands BOTH sockets to the same parse(). The blaster answers in hex, the
// television in JSON, so the first character tells them apart.
void parse(String message) {
    if (message?.startsWith('{')) { parseTelevision(message); return }
    if (logEnable) { log.debug "Samsung TV: blaster reply ${message.take(40)}" }
}

void parseTelevision(String message) {
    Map reply = null
    try { reply = new groovy.json.JsonSlurper().parseText(message) } catch (ignored) { return }
    String event = reply?.event?.toString()
    if (logEnable) { log.debug "Samsung TV: television says ${event}" }
    if (event == 'd2d_service_message') {
        Map inner = null
        try { inner = new groovy.json.JsonSlurper().parseText(reply?.data?.toString()) }
        catch (ignored) { return }
        String value = inner?.value?.toString()
        if (value) {
            if (logEnable) { log.debug "Samsung TV: art mode is ${value}" }
            artStatusAnswer(value)
        }
        return
    }
    // The channel chatters: ready follows connect, and clientConnect / clientDisconnect
    // report other clients coming and going. None of these is a refusal, and warning
    // about them would be exactly the misleading log this logging was added to remove.
    if (event in ['ms.channel.ready', 'ms.channel.clientConnect', 'ms.channel.clientDisconnect']) {
        return
    }
    if (event != 'ms.channel.connect') {
        // Everything that is not a successful connect used to be dropped in silence,
        // which is why a lost authorisation looked exactly like a working command: the
        // socket opened, the socket closed, and the television ignored the key. The set
        // authorises ONE remote client at a time, by name, so anything else that
        // connects - another driver, a script on a laptop - takes the slot and leaves
        // this one being politely ignored. Say so out loud instead.
        log.warn "Samsung TV: the television did not accept this remote connection (${event}). " +
                 "It allows one remote client at a time, so another client has probably taken over; " +
                 "the next command may need Allow pressed on the screen."
        state.remove('tvKeyPending')
        return
    }
    String token = reply?.data?.token?.toString()
    if (token) { state.tvToken = token }
    if (state.artIntent) {
        // The art channel carries its own little request-and-answer protocol: the
        // request goes inside the frame as a JSON string, not as fields.
        String inner = JsonOutput.toJson([request: 'get_artmode_status', id: "hai-${now()}".toString()])
        interfaces.webSocket.sendMessage(JsonOutput.toJson([
            method: 'ms.channel.emit',
            params: [event: 'art_app_request', to: 'host', data: inner]
        ]))
        return
    }
    String key = state.tvKeyPending
    if (key) {
        if (logEnable) { log.debug "Samsung TV: accepted, sending ${key}" }
        sendTvKey(key)
    }
}

void socketStatus(String message) {
    if (logEnable) { log.debug "Samsung TV: socket ${message}" }
    if (message?.toLowerCase()?.contains('error')) { state.socketOpen = false }
}

// ===================== protocol 3.3 =====================

/**
 *  00 00 55 AA | seqno | command | length | "3.3" + 12 nulls + ciphertext | crc32 | 00 00 AA 55
 *
 *  length counts the payload plus the 4-byte CRC and the 4-byte suffix. The CRC is
 *  taken over the header and payload, not over itself or the suffix.
 */
byte[] packFrame33(byte[] key, long seqno, int cmd, byte[] json) {
    byte[] cipherText = aesEcbEncrypt(key, json)
    byte[] versioned = concat([versionHeader(), cipherText])

    byte[] header = new byte[16]
    writeInt(header, 0, 0x000055AA)
    writeInt(header, 4, seqno)
    writeInt(header, 8, cmd)
    writeInt(header, 12, versioned.length + 8)

    byte[] crcInput = concat([header, versioned])
    byte[] tail = new byte[8]
    writeInt(tail, 0, crc32(crcInput))
    writeInt(tail, 4, 0x0000AA55)

    return concat([header, versioned, tail])
}

byte[] versionHeader() {
    byte[] v = new byte[15]
    v[0] = (byte) 0x33  // '3'
    v[1] = (byte) 0x2E  // '.'
    v[2] = (byte) 0x33  // '3'
    return v
}

byte[] aesEcbEncrypt(byte[] key, byte[] data) {
    Cipher cipher = Cipher.getInstance('AES/ECB/PKCS5Padding')
    cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, 'AES'))
    return cipher.doFinal(data)
}

/** Bitwise CRC32; java.util.zip is not available in the sandbox. */
long crc32(byte[] data) {
    long crc = 0xFFFFFFFFL
    for (byte b : data) {
        crc ^= (long) (b & 0xFF)
        for (int i = 0; i < 8; i++) {
            crc = ((crc & 1L) != 0L) ? ((crc >>> 1) ^ 0xEDB88320L) : (crc >>> 1)
        }
    }
    return (crc ^ 0xFFFFFFFFL) & 0xFFFFFFFFL
}

// ===================== helpers =====================

byte[] keyBytes() { return (localKey ?: '').getBytes('ISO-8859-1') }

long nextSeqno() {
    long n = ((state.seqno ?: 0) as long) + 1
    state.seqno = n
    return n
}

void writeInt(byte[] target, int offset, long value) {
    target[offset]     = (byte) ((value >>> 24) & 0xFF)
    target[offset + 1] = (byte) ((value >>> 16) & 0xFF)
    target[offset + 2] = (byte) ((value >>> 8) & 0xFF)
    target[offset + 3] = (byte) (value & 0xFF)
}

byte[] concat(List parts) {
    int total = 0
    for (byte[] p : parts) { total += p.length }
    byte[] out = new byte[total]
    int at = 0
    for (byte[] p : parts) {
        for (int i = 0; i < p.length; i++) { out[at++] = p[i] }
    }
    return out
}

String toHex(byte[] b) {
    StringBuilder sb = new StringBuilder()
    for (byte x : b) { sb.append(String.format('%02x', x)) }
    return sb.toString()
}

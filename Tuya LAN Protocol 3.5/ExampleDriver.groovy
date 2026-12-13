/*
 * A SKELETON, not a finished driver. It shows the one thing the libraries cannot: how a
 * Hubitat driver actually gets from "I have a local key" to "I have a reading", over an
 * asynchronous socket, without lying about the device when things go wrong.
 *
 * What it does: opens a socket, runs the three-frame handshake, asks for status (cmd 10),
 * reports the raw data points, and closes. What it does not do: map data points to
 * Hubitat capabilities, or send commands. Those are yours, and they differ per device.
 *
 * You need the device's id and local key. Both come from a Tuya IoT developer account -
 * there is no way around that, and no, the key is not in the app.
 */

metadata {
    definition(name: 'Tuya 3.5 Example', namespace: 'tuyalan', author: 'Gordon Thelander') {
        capability 'Refresh'
        capability 'Sensor'
        attribute 'dps', 'string'
        attribute 'status', 'string'
    }
    preferences {
        input name: 'deviceIp', type: 'string', title: 'Device IP address', required: true
        input name: 'localKey', type: 'password', title: 'Device local key', required: true
        input name: 'logEnable', type: 'bool', title: 'Debug logging', defaultValue: true
    }
}

#include tuyalan.tuyaGcm
#include tuyalan.tuyaProtocol35

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

// Tuya listens on 6668. One connection at a time - see the note in tuyaProtocol35.
private static final int TUYA_PORT = 6668

void installed() { initialize() }
void updated() { initialize() }

void initialize() {
    state.seqno = 0
    clearSession()
}

// Everything about the live connection lives in one place, so that dropping it is one
// call and cannot half-happen. A session that outlives its socket is the single most
// expensive bug in this protocol: the driver keeps reporting the last reading for ever
// while writing into a socket the device closed.
private void clearSession() {
    state.stage = null
    state.sessionKey = null
    state.localNonce = null
    state.rxBuffer = ''
}

void refresh() {
    if (!deviceIp || !localKey) {
        log.warn 'Tuya: set the device IP and local key first'
        return
    }
    clearSession()
    try {
        interfaces.rawSocket.connect(deviceIp, TUYA_PORT, byteInterface: true)
    } catch (e) {
        log.warn "Tuya: cannot reach ${deviceIp}: ${e.message}"
        return
    }
    // The socket is asynchronous: connect() returning does not mean it is open, so the
    // first frame goes out on a short delay rather than immediately.
    runInMillis(400, 'startHandshake')
    // And nothing guarantees a reply, so the connection is given a deadline.
    runIn(12, 'handshakeTimedOut')
}

void startHandshake() {
    byte[] nonce = tuyaRandomBytes(16)   // secure random, never java.util.Random
    state.localNonce = toHex(nonce)
    state.stage = 'awaitStepTwo'
    sendFrame(localKeyBytes(), 3, nonce)
}

void handshakeTimedOut() {
    if (state.stage != null) {
        log.warn 'Tuya: the device did not answer the handshake'
        closeSocket()
    }
}

private void sendFrame(byte[] key, int cmd, byte[] payload) {
    long seqno = (state.seqno ?: 0) + 1
    state.seqno = seqno
    byte[] frame = packFrame(key, seqno, cmd, payload)   // generates a fresh secure IV
    if (logEnable) { log.debug "Tuya: sending cmd ${cmd}, ${frame.length} bytes" }
    interfaces.rawSocket.sendMessage(toHex(frame))
}

// Hubitat hands every inbound chunk here, as hex. TCP keeps no message boundaries, so a
// chunk can hold part of a frame or several: splitFrames cuts off the whole ones and the
// rest waits, never more than one frame's worth, for the next chunk.
void parse(String hexMessage) {
    String hex = (state.rxBuffer ?: '') + (hexMessage ?: '')
    List split = (hex ==~ /(?:[0-9a-fA-F]{2})*/) ? splitFrames(hexToBytes(hex)) : null
    if (split == null) {
        log.warn 'Tuya: the device sent something that is not a protocol 3.5 frame'
        closeSocket()
        return
    }
    state.rxBuffer = toHex((byte[]) split[1])
    for (Object frame : (List) split[0]) {
        if (state.stage == null) { return }   // an earlier frame in this chunk closed the socket
        handleFrame((byte[]) frame)
    }
}

private void handleFrame(byte[] frame) {
    byte[] key = state.stage == 'awaitStepTwo' ? localKeyBytes() : hexToBytes(state.sessionKey)

    List got = unpackFrame(key, frame)
    if (got == null) {
        // Not a decryption hiccup to shrug at: either the key is wrong or these bytes did
        // not come from the device. Never carry on as though the reading were empty.
        log.warn 'Tuya: a frame did not authenticate - wrong local key, or not the device'
        closeSocket()
        return
    }

    long cmd = (long) got[1]
    byte[] payload = (byte[]) got[3]

    if (state.stage == 'awaitStepTwo') {
        byte[] lk = localKeyBytes()
        byte[] localNonce = hexToBytes(state.localNonce)
        byte[] remoteNonce = sessionStepTwoRemoteNonce(lk, localNonce, payload)
        if (remoteNonce == null) {
            log.warn 'Tuya: the device failed its own HMAC check - wrong local key'
            closeSocket()
            return
        }
        state.sessionKey = toHex(deriveSessionKey(lk, localNonce, remoteNonce))
        sendFrame(lk, 5, sessionStepThreePayload(lk, remoteNonce))
        state.stage = 'ready'
        // From here every frame uses the session key.
        sendFrame(hexToBytes(state.sessionKey), 10, new byte[0])
        return
    }

    if (payload.length > 0) {
        String text = new String(payload, 'UTF-8')
        if (logEnable) { log.debug "Tuya: cmd ${cmd} said ${text}" }
        try {
            Map data = (Map) new JsonSlurper().parseText(text)
            Map dps = (Map) (data.dps ?: data.data?.dps)
            if (dps != null) {
                sendEvent(name: 'dps', value: JsonOutput.toJson(dps))
                sendEvent(name: 'status', value: 'ok')
                // Map the data points to real attributes here. Which number means what
                // is specific to the device, and is read from its Tuya instruction set.
            }
        } catch (ignored) {
            log.warn 'Tuya: the reply was not the JSON expected'
        }
    }
    closeSocket()
}

// Any socket trouble drops the session with it. The two must never get out of step.
void socketStatus(String message) {
    if (logEnable) { log.debug "Tuya: socket ${message}" }
    if (message?.toLowerCase()?.contains('error')) {
        sendEvent(name: 'status', value: 'socket error')
        clearSession()
    }
}

void closeSocket() {
    unschedule('handshakeTimedOut')
    try { interfaces.rawSocket.close() } catch (ignored) { }
    clearSession()
}

// The local key is a 16-CHARACTER STRING, not hex. Its raw bytes are the AES key.
// Running it through a hex decoder gives a wrong key silently, and every frame then
// fails to authenticate with nothing to say why.
private byte[] localKeyBytes() {
    return localKey.getBytes('UTF-8')
}

// ---------- hex helpers ----------

private String toHex(byte[] b) {
    StringBuilder sb = new StringBuilder()
    for (byte x : b) { sb.append(String.format('%02x', x)) }
    return sb.toString()
}

private byte[] hexToBytes(String s) {
    String clean = s?.replaceAll('[^0-9a-fA-F]', '') ?: ''
    byte[] out = new byte[(int) (clean.length() / 2)]
    for (int i = 0; i < out.length; i++) {
        out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16)
    }
    return out
}

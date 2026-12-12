/**
 *  Tuya IR Blaster (protocol 3.3)
 *
 *  Fires stored infrared codes at an appliance through a Tuya IR blaster, over the
 *  LAN, with no cloud and no internet.
 *
 *  Protocol 3.3 is simpler than 3.5: AES-ECB instead of GCM, a CRC32 instead of a
 *  GCM tag. ECB is permitted in the Hubitat sandbox; CRC32 is built here because
 *  java.util.zip is not.
 *
 *  The blaster NEVER acknowledges a send - not for a good code, not for a bad one.
 *  So this driver cannot confirm delivery and does not pretend to. The switch state
 *  reflects what was last commanded, not what the appliance actually did.
 */

import groovy.json.JsonOutput
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

metadata {
    definition(name: 'Tuya IR Blaster', namespace: 'tuyalan', author: 'Gordon Thelander') {
        capability 'Actuator'
        capability 'Switch'

        command 'releaseBlaster'
        command 'onFor', [
            [name: 'Seconds', type: 'NUMBER',
             description: 'Turn on, then off again after this many seconds (default 5)']
        ]
        command 'sendCode', [
            [name: 'Base64 IR code*', type: 'STRING', description: 'A captured IR code']
        ]
    }

    preferences {
        input name: 'deviceIp', type: 'string', title: 'Blaster IP address', required: true
        input name: 'deviceId', type: 'string', title: 'Blaster Tuya device ID', required: true
        input name: 'localKey', type: 'password', title: 'Blaster local key', required: true
        input name: 'onCode', type: 'text', title: 'Base64 IR code for ON (blank uses the built-in heater code)'
        input name: 'offCode', type: 'text', title: 'Base64 IR code for OFF (blank uses the built-in heater code)'
        input name: 'logEnable', type: 'bool', title: 'Enable debug logging', defaultValue: true
    }
}

// ===================== lifecycle =====================

void installed() { initialize() }

void updated() { initialize() }

void initialize() {
    state.seqno = 0
    state.pending = null
    state.socketOpen = false
}

// ===================== commands =====================

void on() {
    sendCode(onCode ?: builtInOnCode())
    sendEvent(name: 'switch', value: 'on')
}

void off() {
    unschedule('off')
    sendCode(offCode ?: builtInOffCode())
    sendEvent(name: 'switch', value: 'off')
}

/**
 *  On, then off again after a set time, timed by the hub. Driving this from outside
 *  cannot hold an accurate interval: each command is a round trip of several seconds,
 *  so an intended 5 s gap measured 11 s.
 */
void onFor(BigDecimal seconds) {
    int wait = (seconds == null) ? 5 : Math.max(1, seconds.intValue())
    on()
    runIn(wait, 'off')
    if (logEnable) { log.debug "Tuya IR: on, off again in ${wait} s" }
}

/**
 *  Codes captured from this blaster's own stored remote on 2026-12-11 and proven
 *  on the appliance. They are defaults only: a preference overrides them, so the
 *  same driver serves another appliance without editing code.
 */
String builtInOnCode() {
    return 'VQKyAfQB9QH0AfQBEwLVAfQB9AH0AdwF1QEzAvQBEwK2ARMC1QHcBRMC1QH0ARQC9AHcBdUBEwLVAfQB9AETAtwF1QH0AfwF9AETApcBOQa2AVIC1QG9BfQBEwLVARMC1QETAtUB1QH0ATIC1QEzArUB9QH0AdQBFAITAvQBtgETAjMC1AH0AdUBFALUARQC9AG1ARQCEwL0AdUB9AH7BdUBFALUARQC9AH7BbYBMgK2AVICtQH0AfQB/AXUAZUR9AH0AfUBEwL0AfQBtgFxApYBEwLVAdwF9AH0AfQBFALUAdUBFAL7BdUBMgK2ARMC9QG9BfQBEwLVATICtgEyAp4FMgLVAb0FEwIUAtUB3AUTAvQBtgEbBrUBMwLVAfQB9AEyAtUB1QH0AfQBEwLVAfQBMwK1AfUB9AETAtUBMwLUAfQB1QEUAtQBFALVARMC9AETArYBEwLVATIC1QHcBfQB9AH0ARQCtQH8BfQBEwLVAfQB9AETAtUBGwaWAbQR1QFRArYBEwK2ATIC1QEUAtQBMwK2ARoGtgETAtUBMgK2ATMCtQH0ARMC9AHVARQC1AH8BdQBMwK2ATICtgEyAp4FEwL1ARoGtgETApcBeAa1ARQClgH8BdQBUgK2AfQB1QFSArUBcQJ3ATMCtQEUAtUBUgK1ATMClgFxAlgBMwLUARQC1QE6BpYBUgKWARMC1QEyArYBMwKdBVICtgH7BbYBkAJ3ARMCtgFwApYBMwK1AfsF1AHREbUBUgJ2AVgGlgFSAncBcAKWAToGlgFRApYBUQKWAXECdwFxAnYBcQKWAV8KOAFSAtQBcQI4AXECfgUTAvMBWQZXAXECOAGrEhkBdwZ3AVgGlgF3BpYBcQIZATkGdwF3BncBtgYZAVIClgEyApYBBwnPAkYOWAHtAhkBeAY4AeshGgGPAncBrwJ3AekNdwGvAncBpA6WAZ0FlgEIDrUBfwoZAe0CGQHREbUBcAJ3Ae4C+gA7GjkBV4uWATkGdgHWCywDMHU='
}

String builtInOffCode() {
    return '8wHYAHcBTAMZAaUeWAExEpYBtgF3AXECtQHPAlgBsAI4AfwFtQFoDjkBUgKWAWEKQAVxAtUBvQX0AVoGGQESEjgBzwKWAToGlwFRAncBOga2AXECdwETArYBMgL1AfsFdwFSArYBUQKXAa8CdwEbBrUB9QHUARQCtQHJA0YE9AG1AXkGdwFSArUB/AXVAfQB9AH7BdUBUgJ3ATMC1AH0AfQBFAL0ARMCtgFSApYBMwLUARQCtQETAvUB9AG1AVICtQEUAtQBMwIzArUBtgEyAtUB9AH0AfQB1QH0ATMC1QHcBXECWAHcBRMC9AH1ARMClgHDGdQBFALUAVICtgEyApcBEwLVAfsF1QEUAtQB9QH0AfQBEwLVAfQBEwLVAfQBEwIzApYB3AX0ATMC9AG2ARMC9AH8BdQB1QHdBRMC9AETAp4FFAL0AfQB9AH0ARMC1QH0AdUBEwL0AfQB9AEUArUBMwL0AbUB9AEzAtQBFALVAVECtgHVAfQBEwL0AfQB9AHVAfQB9AH0ATMCtQEUAr0FMgLVAd0F1QETAtwF9AHVATMC1AEUArUBtBH0AfQB9AEUAtUBEwLVARMC1QH8BdQBFAITArYB9AH0AfQBEwLVAfQB9AEzAtUB9AHUAd0F9AH0AfQB9AH0ARQCvQX0ARMCvQUUAvQB1AHdBRMC1QETAtUBEwL0AfQB9AH0AdUBFAL0AfQB1QETAvQBEwK2ATMCtQEzAtUBEwK1ARQC9AETArYBEwL0ARMCtgETAvQBFALVAfQB9AH7BfQB9AG9BfQB9AH8BdUBEwLVARMC1QEyAvcgFALVARMC9AH0AdUBEwL0ARQCvQUTAtUB9AETAvQB1QETAtUB9AH0ARQC1AH0ARQC9AG9BRMC1QETAvQB9AH0Ad0F9AH0Ab0FEwL0AfQB3AUUAtQB9QH0AfQB9AH0AfQB9AH0AfQB9AH0ARMC9QHUAdUBEwL1AfQB9AETAtUB9AH0AfQB9AETAvUB1AH1ARMC1QH0AfQBEwL0AfQBvQUTAtUB/AXVARMCvQUTAvQB9AHVATMCtQG0ERQC9AG1ATMC1QETAtUBEwLVAdwF9AETAtUB9AH0ATMCtQEUAtQBFALUARQC1AEzArYBGga2ATICtgEzArUBMwK9BRMCtgE6BpYBMwK1ARsGtgFRArYBMgKXAVECtgEzApYBcQKXAVECdwEzArUBUgK2AVICdwFSArUBUgJ3AXEClgFSAncBcQKXAVEClwFSApYBcQJ3AXECdwGQAkAFzwIZAZgGOQHOAuIE9gYZAbAC+gAwdQ=='
}


void sendCode(String base64Code) {
    // The blaster wants the pulse data prefixed with a literal '1', and sends
    // nothing back whether the payload is right or wrong. This shape is copied
    // from the tinytuya call that was proven against the appliance on
    // 2026-12-11; a missing prefix is silently ignored, which is why an earlier
    // version of this driver appeared to work and did nothing.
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
 *  Hubitat's rawSocket connect() and sendMessage() are both asynchronous. An earlier
 *  version of this driver connected, sent and closed in one call; the close aborted
 *  the transfer before the bytes left the hub, and the send was logged as fine. So
 *  the socket is opened once and held, and a send that needs a fresh connection waits
 *  for it before writing.
 */
void transmit(String json) {
    byte[] frame = packFrame33(keyBytes(), nextSeqno(), 0x07, json.getBytes('UTF-8'))
    state.pending = toHex(frame)
    if (logEnable) { log.debug "Tuya IR: queued ${frame.length} bytes for ${deviceIp}" }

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
        log.warn "Tuya IR: connect to ${deviceIp} failed: ${e.message}"
    }
}

void sendPending() {
    String hex = state.pending
    if (!hex) { return }
    try {
        interfaces.rawSocket.sendMessage(hex)
        if (logEnable) { log.debug "Tuya IR: sent ${(int) (hex.length() / 2)} bytes" }
    } catch (e) {
        state.socketOpen = false
        log.warn "Tuya IR: send failed: ${e.message}"
    }
    state.pending = null
    // A Tuya device accepts ONE local connection at a time. Holding it open locks
    // the owner out of the Tuya app and the device reads as offline in the cloud.
    // So the socket is released as soon as the bytes are away - late enough not to
    // abort the asynchronous write, which was the original bug.
    runInMillis(1500, 'releaseBlaster')
}

// The blaster accepts ONE connection at a time: hold it and the owner is locked out of
// the Tuya app, and the cloud reports the device offline. Each send releases it 1.5 s
// later on its own; this is the escape hatch for when something has gone wrong, and it
// is what the device page's button calls.
// The blaster accepts ONE connection at a time: hold it open and the owner is locked out
// of the Tuya app, and the cloud reports the device offline. Every send schedules this
// 1.5 s later, so the release is automatic; the device-page button is the escape hatch
// for when a send has gone wrong and left the socket held.
void releaseBlaster() { closeSocket() }

void closeSocket() {
    try { interfaces.rawSocket.close() } catch (ignored) { }
    state.socketOpen = false
    if (logEnable) { log.debug 'Tuya IR: socket released' }
}

void parse(String hex) {
    if (logEnable) { log.debug "Tuya IR: unexpected reply ${hex.take(60)}" }
}

void socketStatus(String message) {
    if (logEnable) { log.debug "Tuya IR: socket ${message}" }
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

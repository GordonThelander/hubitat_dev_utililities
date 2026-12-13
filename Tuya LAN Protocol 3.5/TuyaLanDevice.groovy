/**
 *  Tuya LAN Device (protocol 3.5)
 *
 *  Talks to a Tuya device directly over the LAN, with no cloud and no internet.
 *  Protocol 3.5 uses AES-GCM, which the Hubitat sandbox refuses to instantiate
 *  (GCMParameterSpec is blocked), so GCM is built here from AES/ECB.
 *
 *  Verified against byte-for-byte captures of a real device exchange.
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

metadata {
    definition(name: 'Tuya LAN Device', namespace: 'tuyalan', author: 'Gordon Thelander') {
        capability 'Actuator'
        capability 'Switch'
        capability 'Refresh'
        capability 'Initialize'
        capability 'TemperatureMeasurement'

        attribute 'connection', 'string'
        attribute 'dps', 'string'
        attribute 'waterInlet', 'number'
        attribute 'waterOutlet', 'number'
        attribute 'ambientTemperature', 'number'
        attribute 'heatingSetpoint', 'number'
        attribute 'mode', 'string'

        command 'setHeatingSetpoint', [
            [name: 'Temperature*', type: 'NUMBER', description: 'Target water temperature in degrees C']
        ]

        command 'setDataPoint', [
            [name: 'Data point*', type: 'STRING', description: 'The dp number, e.g. 1'],
            [name: 'Value*', type: 'STRING', description: 'true, false, a number, or text']
        ]
    }

    preferences {
        input name: 'deviceIp', type: 'string', title: 'Device IP address', required: true
        input name: 'deviceId', type: 'string', title: 'Tuya device ID', required: true
        input name: 'localKey', type: 'password', title: 'Local key', required: true
        input name: 'deviceProfile', type: 'enum', title: 'Device profile',
              options: ['Generic', 'Pool heat pump'], defaultValue: 'Generic'
        input name: 'switchDp', type: 'string', title: 'Data point for on/off', defaultValue: '1'
        input name: 'temperatureDp', type: 'string', title: 'Data point for temperature (blank for none)'
        input name: 'pollMinutes', type: 'number', title: 'Refresh every N minutes (0 to disable)', defaultValue: 5
        input name: 'logEnable', type: 'bool', title: 'Enable debug logging', defaultValue: true
    }
}

// ===================== lifecycle =====================

void installed() { initialize() }

void updated() {
    unschedule()
    initialize()
}

void initialize() {
    state.seqno = 0
    state.stage = 'idle'
    state.rxBuffer = ''
    state.sessionKey = null
    sendEvent(name: 'connection', value: 'connecting')
    connect()
    Integer mins = (pollMinutes == null) ? 5 : pollMinutes as Integer
    if (mins > 0) { schedule("0 */${mins} * ? * *", 'refresh') }
}

void releaseSocket() {
    try { interfaces.rawSocket.close() } catch (ignored) { }
    state.stage = 'idle'
    state.sessionKey = null
    state.rxBuffer = ''
    if (logEnable) { log.debug 'Tuya LAN: socket released' }
}

void connect() {
    try {
        interfaces.rawSocket.close()
    } catch (ignored) { }
    // A new connection starts a new byte stream: a half frame left from the last one
    // would make the first reply on this one look corrupt.
    state.rxBuffer = ''
    try {
        interfaces.rawSocket.connect(deviceIp, 6668, byteInterface: true)
        startSession()
    } catch (e) {
        log.warn "Tuya LAN: could not connect to ${deviceIp}: ${e.message}"
        sendEvent(name: 'connection', value: 'offline')
    }
}

void socketStatus(String message) {
    if (logEnable) { log.debug "Tuya LAN socket: ${message}" }
    if (message?.toLowerCase()?.contains('error')) {
        sendEvent(name: 'connection', value: 'offline')
        state.stage = 'idle'
        // Without this the session looked valid forever and every poll wrote into
        // a closed socket.
        state.sessionKey = null
        state.rxBuffer = ''
    }
}

// ===================== commands =====================

/**
 *  Always reconnect to poll. The device closes an idle connection without telling
 *  us, so a write on the kept socket fails with "Broken pipe" and the readings
 *  silently freeze at their last good values - which is exactly what happened here:
 *  every 5-minute poll failed from the first drop onwards and the state went stale
 *  for hours while still looking plausible.
 *
 *  Reconnecting costs a three-frame handshake per poll. That is cheap, and it also
 *  frees the device's ONE local connection between polls, so the owner's Tuya app
 *  is never locked out by us.
 */
void refresh() {
    connect()
}

void on()  { setDataPoint(switchDp ?: '1', 'true') }
void off() { setDataPoint(switchDp ?: '1', 'false') }

void setDataPoint(String dp, String value) {
    Object v = value
    if (value == 'true')  { v = true }
    else if (value == 'false') { v = false }
    else if (value ==~ /-?\d+/) { v = value as Integer }

    Map body = [
        protocol: 5,
        t: (now() / 1000L) as Long,
        data: [dps: [(dp): v]]
    ]
    if (!state.sessionKey) {
        state.pending = JsonOutput.toJson(body)
        connect()
        return
    }
    send(0x0d, JsonOutput.toJson(body))
}

// ===================== session =====================

void startSession() {
    state.seqno = 0
    state.sessionKey = null
    state.localNonce = toHex(tuyaRandomBytes(16))
    state.stage = 'negotiating'
    // step 1: our nonce, under the device's own local key
    sendRaw(keyBytes(), 0x03, fromHex(state.localNonce))
}

void handleSessionStep2(byte[] payload) {
    byte[] remoteNonce = sessionStepTwoRemoteNonce(keyBytes(), fromHex(state.localNonce), payload)
    if (remoteNonce == null) {
        log.warn 'Tuya LAN: session handshake rejected - check the local key'
        sendEvent(name: 'connection', value: 'bad key')
        state.stage = 'idle'
        return
    }
    // step 3: prove we hold the key
    sendRaw(keyBytes(), 0x05, hmacSha256(keyBytes(), remoteNonce))
    state.sessionKey = toHex(deriveSessionKey(keyBytes(), fromHex(state.localNonce), remoteNonce))
    state.stage = 'ready'
    sendEvent(name: 'connection', value: 'online')
    if (state.pending) {
        String body = state.pending
        state.pending = null
        send(0x0d, body)
    } else {
        send(0x10, '{}')
    }
}

// ===================== wire =====================

// Commands other than the queries and the handshake carry a version header
// ("3.5" followed by twelve zero bytes) ahead of the JSON.  The device rejects
// a control frame sent without it.
boolean needsVersionHeader(int cmd) {
    return !(cmd in [0x03, 0x04, 0x05, 0x09, 0x0a, 0x10, 0x12, 0x40])
}

void send(int cmd, String json) {
    byte[] body = json.getBytes('UTF-8')
    if (needsVersionHeader(cmd)) {
        byte[] prefix = new byte[15]
        prefix[0] = (byte) 0x33  // '3'
        prefix[1] = (byte) 0x2E  // '.'
        prefix[2] = (byte) 0x35  // '5'
        body = concat([prefix, body])
    }
    sendRaw(fromHex(state.sessionKey), cmd, body)
}

void sendRaw(byte[] key, int cmd, byte[] payload) {
    state.seqno = (state.seqno ?: 0) + 1
    byte[] frame = packFrame(key, state.seqno as long, cmd, payload)   // fresh secure IV
    if (logEnable) { log.debug "Tuya LAN tx cmd=${cmd} seq=${state.seqno} ${frame.length} bytes" }
    interfaces.rawSocket.sendMessage(toHex(frame))
}

// Frames may arrive split or joined together. splitFrames takes the whole ones off the
// front and keeps the rest, which can never grow past one frame's worth. Anything that
// is not a valid frame stream drops the connection; the next refresh starts clean.
void parse(String hexMessage) {
    String hex = (state.rxBuffer ?: '') + (hexMessage ?: '')
    if (!(hex ==~ /(?:[0-9a-fA-F]{2})*/)) {
        dropStream('the socket delivered data that is not hex')
        return
    }
    List split = splitFrames(fromHex(hex))
    if (split == null) {
        dropStream('the device sent data that is not a valid protocol 3.5 frame')
        return
    }
    state.rxBuffer = toHex((byte[]) split[1])
    for (Object frame : (List) split[0]) { handleFrame((byte[]) frame) }
}

void dropStream(String why) {
    log.warn "Tuya LAN: ${why}, so the connection was dropped"
    releaseSocket()
    sendEvent(name: 'connection', value: 'protocol error')
}

void handleFrame(byte[] frame) {
    long cmd = readBe32(frame, 10)
    byte[] key = (cmd == 4L || state.sessionKey == null) ? keyBytes() : fromHex(state.sessionKey)
    List out = unpackFrame(key, frame)
    if (out == null) {
        log.warn "Tuya LAN: could not decrypt a cmd=${cmd} frame"
        return
    }
    byte[] payload = (byte[]) out[3]
    if (logEnable) { log.debug "Tuya LAN rx cmd=${cmd} rc=${out[2]} ${payload.length} bytes" }

    if (cmd == 4L) {
        handleSessionStep2(payload)
        return
    }
    // Pushed status frames may carry the same version header as control frames,
    // so start reading at the JSON rather than assuming it is at byte zero.
    String text = new String(payload, 'UTF-8')
    int brace = text.indexOf('{')
    if (brace >= 0) { handleStatus(text.substring(brace)) }
}

void handleStatus(String text) {
    Map parsed
    try {
        parsed = (Map) new JsonSlurper().parseText(text)
    } catch (e) {
        log.warn "Tuya LAN: unreadable status: ${text.take(80)}"
        return
    }
    Map points = (Map) (parsed.dps ?: parsed.data?.dps)
    if (!points) { return }

    sendEvent(name: 'dps', value: JsonOutput.toJson(points))

    String sw = switchDp ?: '1'
    if (points.containsKey(sw)) {
        sendEvent(name: 'switch', value: (points[sw] ? 'on' : 'off'))
    }
    if (temperatureDp && points.containsKey(temperatureDp)) {
        sendEvent(name: 'temperature', value: points[temperatureDp], unit: '\u00B0C')
    }

    if (deviceProfile == 'Pool heat pump') { poolHeatPumpStatus(points) }
    // Reading done: let the device's single local connection go, so the owner's
    // Tuya app and the cloud can reach it between our polls.
    runInMillis(1500, 'releaseSocket')
}

/**
 *  Data point map for the Genesis pool heat pump.
 *
 *  dp 108 and 109 were confirmed on 2026-12-11 by reading the wire controller's
 *  parameter browse (codes c08 and c09) against a live hub read taken at the same
 *  time. c01/c02/c04/c07 matched dp 102/103/105/107 in the same pass. See
 *  DATAPOINTS.md for the full table and its caveats.
 */
void poolHeatPumpStatus(Map points) {
    publishNumber(points, '108', 'waterInlet')
    publishNumber(points, '109', 'waterOutlet')
    publishNumber(points, '102', 'ambientTemperature')
    publishNumber(points, '2', 'heatingSetpoint')
    publishNumber(points, '3', 'temperature')
    if (points.containsKey('4')) {
        sendEvent(name: 'mode', value: points['4'] as String)
    }
}

void publishNumber(Map points, String dp, String attribute) {
    if (!points.containsKey(dp)) { return }
    sendEvent(name: attribute, value: points[dp], unit: '\u00B0C')
}

void setHeatingSetpoint(BigDecimal temperature) {
    setDataPoint('2', String.valueOf(temperature.intValue()))
}

// ===================== helpers =====================

byte[] keyBytes() { return (localKey ?: '').getBytes('ISO-8859-1') }

String toHex(byte[] b) {
    StringBuilder sb = new StringBuilder()
    for (byte x : b) { sb.append(String.format('%02x', x)) }
    return sb.toString()
}

byte[] fromHex(String s) {
    byte[] o = new byte[(int) (s.length() / 2)]
    for (int i = 0; i < o.length; i++) {
        o[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16)
    }
    return o
}

// ===================== tuyaGcm library, copied unchanged =====================
// The two libraries are copied in below so the driver installs as one file. Do not edit
// them here: change tuyaGcm.groovy or tuyaProtocol35.groovy and copy the result in.
// test/RunProtocol.groovy fails when this copy and the libraries differ.

// AES-GCM for the Hubitat Groovy sandbox, built from AES/ECB alone.
//
// WHY THIS EXISTS
// The sandbox allows javax.crypto.Cipher with "AES/ECB/NoPadding" and
// javax.crypto.spec.SecretKeySpec, but refuses javax.crypto.spec.GCMParameterSpec and
// Class.forName, so "AES/GCM/NoPadding" cannot be constructed however it is reached.
// It refuses System.arraycopy as well, which is why every copy below is a written-out
// loop. Measured on a C-8, platform 2.5.3.149, December 2026.
//
// So counter mode and the GHASH authenticator are done here by hand. GCM is not a
// mysterious primitive: it is AES in counter mode for secrecy, plus a polynomial MAC
// over GF(2^128) for integrity, and both are reachable from a raw AES block.
//
// WHAT IT IS FOR
// Tuya LAN protocol 3.5 wraps every frame in AES-GCM, so without this a Hubitat driver
// cannot speak to a current-generation Tuya device at all on the local network. It is
// not Tuya-specific in itself: anything needing GCM in a driver can use it.
//
// CORRECTNESS
// Checked against 13 hand-picked vectors (the published spec cases and the awkward
// lengths) and 300 random vectors generated by Python's AESGCM, covering 128- and
// 256-bit keys, part blocks, empty plaintext and empty AAD, plus 40 AES-192 vectors.
// Malformed keys, IVs and tags are tested to be refused. The table-driven GHASH is
// also checked block for block against the plain bit-by-bit implementation kept below.
// It is hand-rolled cryptography that has not been independently reviewed. Use it to
// talk to devices on your own network. Do not use it to protect anything that matters.


// ---------------------------------------------------------------- AES block

// One Cipher per call is created by the callers below and passed down. Building a fresh
// Cipher for every 16-byte block costs about 12.8 us against 0.46 us for a reused one,
// measured on Groovy 2.4 / Java 8 - a 28-fold difference, and a frame is many blocks.
Cipher aesCipher(byte[] key) {
    Cipher c = Cipher.getInstance('AES/ECB/NoPadding')
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, 'AES'))
    return c
}

byte[] aesBlock(byte[] key, byte[] block) {
    return aesCipher(key).doFinal(block)
}

// ------------------------------------------------------- GF(2^128) values

// A 128-bit value is carried as long[2]: [0] is bytes 0..7, [1] is bytes 8..15, both
// big-endian. Bit i of the GCM bit string is bit (63 - i) of word 0 for i < 64, and
// bit (127 - i) of word 1 for i >= 64 -- GCM numbers bits from the most significant.
long[] bytesToBlock(byte[] b, int off) {
    long hi = 0L
    long lo = 0L
    for (int i = 0; i < 8; i++) {
        hi = (hi << 8) | (long) (b[off + i] & 0xFF)
        lo = (lo << 8) | (long) (b[off + 8 + i] & 0xFF)
    }
    return [hi, lo] as long[]
}

byte[] blockToBytes(long[] v) {
    byte[] out = new byte[16]
    for (int i = 0; i < 8; i++) {
        out[i] = (byte) ((v[0] >>> (56 - 8 * i)) & 0xFF)
        out[8 + i] = (byte) ((v[1] >>> (56 - 8 * i)) & 0xFF)
    }
    return out
}

// The plain definition: Z = X * Y in GF(2^128), one bit of Y at a time, with the GCM
// reduction polynomial R = 0xE1 || 0^120. Kept because it is the readable statement of
// what the table below computes, and the tests check the two against each other.
// Roughly 54 us per call on Groovy 2.4, which is why it is no longer on the hot path.
long[] gfMultiply(long[] x, long[] y) {
    long zHi = 0L, zLo = 0L
    long vHi = x[0], vLo = x[1]
    for (int i = 0; i < 128; i++) {
        long bit = (i < 64) ? ((y[0] >>> (63 - i)) & 1L) : ((y[1] >>> (127 - i)) & 1L)
        if (bit != 0L) {
            zHi ^= vHi
            zLo ^= vLo
        }
        boolean lsb = (vLo & 1L) != 0L
        vLo = (vLo >>> 1) | (vHi << 63)
        vHi = vHi >>> 1
        if (lsb) {
            vHi ^= 0xE100000000000000L
        }
    }
    return [zHi, zLo] as long[]
}

// ------------------------------------------------- GHASH, four bits at a time

// Reduction contributions for the four bits shifted off the bottom, placed at the top of
// the 128-bit string. The standard GCM "last 4" table.
@groovy.transform.Field
static final int[] LAST4 = [
    0x0000, 0x1c20, 0x3840, 0x2460, 0x7080, 0x6ca0, 0x48c0, 0x54e0,
    0xe100, 0xfd20, 0xd940, 0xc560, 0x9180, 0x8da0, 0xa9c0, 0xb5e0
] as int[]

// Sixteen multiples of H, indexed by a four-bit group: entry i holds i * H. Built once
// per frame and then reused for every block, which is the whole point - the bit-by-bit
// multiply above repeats the same work 128 times for every 16 bytes.
// Returns [HH, HL], each 16 longs.
List buildGhashTable(byte[] hBytes) {
    long[] hh = new long[16]
    long[] hl = new long[16]
    long[] h = bytesToBlock(hBytes, 0)
    hh[8] = h[0]
    hl[8] = h[1]
    for (int i = 4; i > 0; i = i >> 1) {
        long carry = (hl[i << 1] & 1L) != 0L ? 0xE100000000000000L : 0L
        hl[i] = (hl[i << 1] >>> 1) | (hh[i << 1] << 63)
        hh[i] = (hh[i << 1] >>> 1) ^ carry
    }
    for (int i = 2; i <= 8; i = i * 2) {
        for (int j = 1; j < i; j++) {
            hh[i + j] = hh[i] ^ hh[j]
            hl[i + j] = hl[i] ^ hl[j]
        }
    }
    return [hh, hl]
}

// Z = (Z ^ block) * H, reading the sixteen input bytes as thirty-two four-bit groups.
long[] ghashMultiply(long[] hh, long[] hl, long zHi, long zLo) {
    long xHi = zHi
    long xLo = zLo
    long rHi = 0L
    long rLo = 0L
    for (int i = 15; i >= 0; i--) {
        int b = (int) (((i < 8 ? (xHi >>> (56 - 8 * i)) : (xLo >>> (56 - 8 * (i - 8))))) & 0xFFL)
        int lowNibble = b & 0x0F
        int highNibble = (b >> 4) & 0x0F
        if (i != 15) {
            int rem = (int) (rLo & 0x0FL)
            rLo = (rHi << 60) | (rLo >>> 4)
            rHi = (rHi >>> 4) ^ (((long) LAST4[rem]) << 48)
            rHi ^= hh[lowNibble]
            rLo ^= hl[lowNibble]
        } else {
            rHi = hh[lowNibble]
            rLo = hl[lowNibble]
        }
        int rem = (int) (rLo & 0x0FL)
        rLo = (rHi << 60) | (rLo >>> 4)
        rHi = (rHi >>> 4) ^ (((long) LAST4[rem]) << 48)
        rHi ^= hh[highNibble]
        rLo ^= hl[highNibble]
    }
    return [rHi, rLo] as long[]
}

// Absorbs whole 16-byte blocks; a short final block is zero-padded, as GCM requires.
long[] ghashBlocks(List table, long[] acc, byte[] data) {
    if (data == null || data.length == 0) { return acc }
    long[] hh = (long[]) table[0]
    long[] hl = (long[]) table[1]
    long[] y = acc
    int full = (int) (data.length / 16)
    for (int b = 0; b < full; b++) {
        long[] blk = bytesToBlock(data, b * 16)
        y = ghashMultiply(hh, hl, y[0] ^ blk[0], y[1] ^ blk[1])
    }
    int rest = data.length % 16
    if (rest != 0) {
        byte[] pad = new byte[16]
        for (int i = 0; i < rest; i++) { pad[i] = data[full * 16 + i] }
        long[] blk = bytesToBlock(pad, 0)
        y = ghashMultiply(hh, hl, y[0] ^ blk[0], y[1] ^ blk[1])
    }
    return y
}

// ------------------------------------------------------------ counter mode

byte[] incr32(byte[] ctr) {
    byte[] out = new byte[16]
    for (int i = 0; i < 16; i++) { out[i] = ctr[i] }
    for (int i = 15; i >= 12; i--) {
        int v = (out[i] & 0xFF) + 1
        out[i] = (byte) (v & 0xFF)
        if (v <= 0xFF) { break }
    }
    return out
}

byte[] gctr(Cipher cipher, byte[] startCtr, byte[] data) {
    if (data == null || data.length == 0) { return new byte[0] }
    byte[] out = new byte[data.length]
    byte[] ctr = startCtr
    int done = 0
    while (done < data.length) {
        byte[] ks = cipher.doFinal(ctr)
        int n = Math.min(16, data.length - done)
        for (int i = 0; i < n; i++) {
            out[done + i] = (byte) (data[done + i] ^ ks[i])
        }
        done += n
        ctr = incr32(ctr)
    }
    return out
}

// --------------------------------------------------------------- GCM proper

// The length block: AAD bit count then ciphertext bit count, both 64-bit big-endian.
byte[] lengthBlock(int aadLen, int ctLen) {
    byte[] lengths = new byte[16]
    long aadBits = ((long) aadLen) * 8L
    long ctBits = ((long) ctLen) * 8L
    for (int i = 0; i < 8; i++) {
        lengths[i] = (byte) ((aadBits >>> (56 - 8 * i)) & 0xFF)
        lengths[8 + i] = (byte) ((ctBits >>> (56 - 8 * i)) & 0xFF)
    }
    return lengths
}

byte[] ghashTag(Cipher cipher, List table, byte[] j0, byte[] aad, byte[] cipherText) {
    long[] s = ghashBlocks(table, [0L, 0L] as long[], aad)
    s = ghashBlocks(table, s, cipherText)
    s = ghashBlocks(table, s, lengthBlock(aad == null ? 0 : aad.length, cipherText.length))
    return gctr(cipher, j0, blockToBytes(s))
}

byte[] counterZero(byte[] iv) {
    if (iv == null || iv.length != 12) {
        throw new IllegalArgumentException('GCM IV must be exactly 12 bytes')
    }
    byte[] j0 = new byte[16]
    for (int i = 0; i < 12; i++) { j0[i] = iv[i] }
    j0[15] = (byte) 1
    return j0
}

// THE CONTRACT, enforced rather than assumed
//   key         exactly 16, 24 or 32 bytes (AES-128, -192, -256)
//   iv          exactly 12 bytes; other IV lengths are deliberately unsupported
//   tag         exactly 16 bytes; truncated tags are not supported
//   plain/ct    non-null; empty is fine
//   aad         null and empty both mean "no additional data"
// gcmEncrypt throws IllegalArgumentException on any breach: that is a programming error.
// gcmDecrypt throws for a bad key (the caller's own), but returns null for an IV,
// ciphertext or tag of the wrong shape, because those come off the wire and a malformed
// frame is a rejected frame, not a crash.
void checkGcmKey(byte[] key) {
    if (key == null || !(key.length in [16, 24, 32])) {
        throw new IllegalArgumentException('AES key must be 16, 24 or 32 bytes')
    }
}

// Returns [cipherText, 16-byte tag].
List gcmEncrypt(byte[] key, byte[] iv, byte[] plain, byte[] aad) {
    checkGcmKey(key)
    if (plain == null) { throw new IllegalArgumentException('plaintext must not be null') }
    byte[] j0 = counterZero(iv)
    Cipher cipher = aesCipher(key)
    List table = buildGhashTable(cipher.doFinal(new byte[16]))
    byte[] cipherText = gctr(cipher, incr32(j0), plain)
    return [cipherText, ghashTag(cipher, table, j0, aad, cipherText)]
}

// Returns the plaintext, or null when the input is malformed or the tag does not verify.
// No plaintext is produced at all until the tag has verified. Every tag byte is examined
// whatever the first one says, so the comparison does not stop early; that is not a proof
// of constant-time execution in the Groovy interpreter.
byte[] gcmDecrypt(byte[] key, byte[] iv, byte[] cipherText, byte[] aad, byte[] tag) {
    checkGcmKey(key)
    if (iv == null || iv.length != 12 || cipherText == null || tag == null || tag.length != 16) {
        return null
    }
    byte[] j0 = counterZero(iv)
    Cipher cipher = aesCipher(key)
    List table = buildGhashTable(cipher.doFinal(new byte[16]))
    byte[] want = ghashTag(cipher, table, j0, aad, cipherText)

    int diff = 0
    for (int i = 0; i < 16; i++) { diff |= (want[i] ^ tag[i]) }
    if (diff != 0) { return null }

    return gctr(cipher, incr32(j0), cipherText)
}

// ===================== tuyaProtocol35 library, copied unchanged =====================

// Tuya LAN protocol 3.5 framing and session handshake, for the Hubitat Groovy sandbox.
// Requires the tuyaGcm library: #include tuyalan.tuyaGcm
//
// WHAT CHANGED IN 3.5
// Up to 3.4 a frame was AES-ECB with a plain checksum, which several Hubitat drivers
// already speak. 3.5 replaced that with AES-GCM and added a three-frame handshake that
// derives a per-connection session key, so every earlier driver stops at the door.
//
// FRAME LAYOUT (the "6699" format)
//   prefix(4) = 00 00 66 99
//   unknown(2) | seqno(4) | cmd(4) | length(4)      <- these 14 bytes are the GCM AAD
//   iv(12) | ciphertext | tag(16)
//   suffix(4) = 00 00 99 66
// length counts the ciphertext plus 28 (the 12-byte IV and the 16-byte tag).
// A received frame carries a 4-byte return code at the front of its plaintext.
//
// THE HANDSHAKE, in three frames
//   1. Send cmd 3 holding a 16-byte local nonce, encrypted under the device's local key.
//   2. The device answers with its own 16-byte nonce followed by
//      HMAC-SHA256(local key, your nonce). Check that HMAC before going on: it is what
//      proves you are talking to a device that holds the key, and not to something
//      pretending.
//   3. Send cmd 5 holding HMAC-SHA256(local key, the device's nonce).
// From then on every frame uses the SESSION key from deriveSessionKey(), not the local
// key. Sequence numbers continue upward across the handshake.
//
// A NOTE ON CONNECTIONS, learned the hard way
// A Tuya device accepts ONE local connection. Hold it open between polls and the owner
// is locked out of the Tuya app and the device reports offline in the cloud. Worse, a
// driver that keeps a session across a socket error will cheerfully write into a dead
// socket for ever, and the attributes simply freeze at their last plausible values while
// the hub logs "Broken pipe". Reconnect per poll, drop the session on any socket error,
// and release the socket when the reading is in. A fresh handshake costs about 1.9
// seconds end to end, which is the price of not lying about the state of the device.


// The largest whole frame, in bytes, accepted in either direction. 64 KB is a cautious
// engineering limit, not a figure from Tuya: real status frames are a few hundred bytes.
// It exists so that a corrupt or hostile length field can never make the driver allocate,
// or wait for, more than this.
@groovy.transform.Field
static final int TUYA_MAX_FRAME = 65536

// ---------- helpers ----------

byte[] be32(long v) {
    byte[] o = new byte[4]
    o[0] = (byte) ((v >>> 24) & 0xFF)
    o[1] = (byte) ((v >>> 16) & 0xFF)
    o[2] = (byte) ((v >>> 8) & 0xFF)
    o[3] = (byte) (v & 0xFF)
    return o
}

long readBe32(byte[] b, int off) {
    return (((long) (b[off] & 0xFF)) << 24) |
           (((long) (b[off + 1] & 0xFF)) << 16) |
           (((long) (b[off + 2] & 0xFF)) << 8) |
           ((long) (b[off + 3] & 0xFF))
}

byte[] slice(byte[] src, int off, int len) {
    byte[] o = new byte[len]
    for (int i = 0; i < len; i++) { o[i] = src[off + i] }
    return o
}

byte[] concat(List parts) {
    int total = 0
    for (byte[] p : parts) { total += p.length }
    byte[] o = new byte[total]
    int k = 0
    for (byte[] p : parts) {
        for (int i = 0; i < p.length; i++) { o[k++] = p[i] }
    }
    return o
}

byte[] xorBytes(byte[] a, byte[] b) {
    if (a == null || b == null || a.length != b.length) {
        throw new IllegalArgumentException('xorBytes needs two arrays of the same length')
    }
    byte[] o = new byte[a.length]
    for (int i = 0; i < a.length; i++) { o[i] = (byte) (a[i] ^ b[i]) }
    return o
}

byte[] sha256(byte[] data) {
    return MessageDigest.getInstance('SHA-256').digest(data)
}

// HMAC-SHA256 written out on MessageDigest, because javax.crypto.Mac is not relied on
// in the sandbox while SHA-256 is available.
byte[] hmacSha256(byte[] key, byte[] message) {
    int blockSize = 64
    byte[] k = key
    if (k.length > blockSize) { k = sha256(k) }
    byte[] padded = new byte[blockSize]
    for (int i = 0; i < k.length; i++) { padded[i] = k[i] }
    byte[] ipad = new byte[blockSize]
    byte[] opad = new byte[blockSize]
    for (int i = 0; i < blockSize; i++) {
        ipad[i] = (byte) (padded[i] ^ 0x36)
        opad[i] = (byte) (padded[i] ^ 0x5C)
    }
    byte[] inner = sha256(concat([ipad, message]))
    return sha256(concat([opad, inner]))
}

// Cryptographically secure random bytes, for frame IVs and the handshake nonce. There is
// deliberately no fallback: if the secure generator fails, this throws and nothing is
// sent. java.util.Random, a timestamp or a counter would each make the IVs predictable.
byte[] tuyaRandomBytes(int n) {
    if (n <= 0) { throw new IllegalArgumentException('tuyaRandomBytes needs a positive size') }
    byte[] out = new byte[n]
    new SecureRandom().nextBytes(out)
    return out
}

void checkTuyaKey(byte[] key, String what) {
    if (key == null || key.length != 16) {
        throw new IllegalArgumentException("${what} must be exactly 16 bytes")
    }
}

void checkTuyaNonce(byte[] nonce, String what) {
    if (nonce == null || nonce.length != 16) {
        throw new IllegalArgumentException("${what} must be exactly 16 bytes")
    }
}

boolean hasTuyaPrefix(byte[] b, int off) {
    return b[off] == (byte) 0x00 && b[off + 1] == (byte) 0x00 &&
           b[off + 2] == (byte) 0x66 && b[off + 3] == (byte) 0x99
}

boolean hasTuyaSuffix(byte[] b, int end) {
    return b[end - 4] == (byte) 0x00 && b[end - 3] == (byte) 0x00 &&
           b[end - 2] == (byte) 0x99 && b[end - 1] == (byte) 0x66
}

// ---------- framing ----------

// Builds a frame with a fresh secure random IV. This is the one a driver should call.
byte[] packFrame(byte[] key, long seqno, int cmd, byte[] payload) {
    return packFrame(key, seqno, cmd, payload, tuyaRandomBytes(12))
}

// The same, with the IV supplied, so that tests can pin it. A caller using this directly
// owns the IV policy: a repeated IV under one key breaks GCM outright.
byte[] packFrame(byte[] key, long seqno, int cmd, byte[] payload, byte[] iv) {
    if (payload == null) { throw new IllegalArgumentException('payload must not be null') }
    if (seqno < 0L || seqno > 0xFFFFFFFFL) {
        throw new IllegalArgumentException('seqno must fit in an unsigned 32-bit field')
    }
    if (cmd < 0) { throw new IllegalArgumentException('cmd must not be negative') }
    long length = payload.length + 28L
    if (22L + length > (long) TUYA_MAX_FRAME) {
        throw new IllegalArgumentException("frame would exceed ${TUYA_MAX_FRAME} bytes")
    }
    byte[] header = concat([
        [0x00, 0x00, 0x66, 0x99] as byte[],
        [0x00, 0x00] as byte[],
        be32(seqno),
        be32(cmd),
        be32(length)
    ])
    byte[] aad = slice(header, 4, 14)
    List enc = gcmEncrypt(key, iv, payload, aad)
    byte[] cipherText = (byte[]) enc[0]
    byte[] tag = (byte[]) enc[1]
    return concat([header, iv, cipherText, tag, [0x00, 0x00, 0x99, 0x66] as byte[]])
}

// Reads exactly one frame: the array must hold that frame and nothing else (a stream is
// cut into frames by splitFrames first). Returns [seqno, cmd, retcode, payload], or null
// when the frame is malformed or the tag does not verify. A null here means the bytes are
// not from something holding the key: treat it as a failure, never as an empty reading.
// Every length is checked in 64-bit arithmetic before anything is allocated.
// A device's reply carries a 4-byte return code ahead of its payload. When the
// plaintext is too short to hold one, retcode is null: no success is invented.
List unpackFrame(byte[] key, byte[] frame) {
    if (frame == null || frame.length < 50 || frame.length > TUYA_MAX_FRAME) { return null }
    if (!hasTuyaPrefix(frame, 0)) { return null }
    long length = readBe32(frame, 14)
    if (length < 28L || 22L + length != (long) frame.length) { return null }
    if (!hasTuyaSuffix(frame, frame.length)) { return null }

    long seqno = readBe32(frame, 6)
    long cmd = readBe32(frame, 10)
    int cipherLen = (int) (length - 28L)

    byte[] aad = slice(frame, 4, 14)
    byte[] iv = slice(frame, 18, 12)
    byte[] cipherText = slice(frame, 30, cipherLen)
    byte[] tag = slice(frame, 30 + cipherLen, 16)

    byte[] plain = gcmDecrypt(key, iv, cipherText, aad, tag)
    if (plain == null) { return null }
    if (plain.length < 4) { return [seqno, cmd, null, plain] }
    long retcode = readBe32(plain, 0)
    return [seqno, cmd, retcode, slice(plain, 4, plain.length - 4)]
}

// TCP keeps no message boundaries: one callback can hold half a frame, or three. This
// cuts the whole frames off the front of a receive buffer and returns
// [List of frames, the incomplete tail], or null when the buffer cannot be the start of a
// valid stream (a wrong prefix, an impossible length or a wrong suffix). On null, drop
// the connection and the buffer: no attempt is made to resynchronise on garbage.
// The tail is always shorter than TUYA_MAX_FRAME, so a buffer kept between callbacks
// stays bounded however the data arrives.
List splitFrames(byte[] buf) {
    List frames = []
    if (buf == null) { return [frames, new byte[0]] }
    int off = 0
    while (true) {
        int avail = buf.length - off
        int check = Math.min(4, avail)
        byte[] prefix = [0x00, 0x00, 0x66, 0x99] as byte[]
        for (int i = 0; i < check; i++) {
            if (buf[off + i] != prefix[i]) { return null }
        }
        if (avail < 18) { break }
        long length = readBe32(buf, off + 14)
        if (length < 28L || 22L + length > (long) TUYA_MAX_FRAME) { return null }
        int total = (int) (22L + length)
        if (avail < total) { break }
        if (!hasTuyaSuffix(buf, off + total)) { return null }
        frames << slice(buf, off, total)
        off += total
    }
    return [frames, slice(buf, off, buf.length - off)]
}

// ---------- session ----------

// The session key: GCM-encrypt (localNonce XOR remoteNonce) under the device's local key
// with the first 12 bytes of the local nonce as the IV and no AAD. The 16-byte
// ciphertext IS the key; the tag is discarded.
byte[] deriveSessionKey(byte[] realLocalKey, byte[] localNonce, byte[] remoteNonce) {
    checkTuyaKey(realLocalKey, 'the local key')
    checkTuyaNonce(localNonce, 'the local nonce')
    checkTuyaNonce(remoteNonce, 'the remote nonce')
    byte[] iv = slice(localNonce, 0, 12)
    List enc = gcmEncrypt(realLocalKey, iv, xorBytes(localNonce, remoteNonce), null)
    return (byte[]) enc[0]
}

// Step 3's payload, sent as cmd 5 under the device's local key.
byte[] sessionStepThreePayload(byte[] realLocalKey, byte[] remoteNonce) {
    checkTuyaKey(realLocalKey, 'the local key')
    checkTuyaNonce(remoteNonce, 'the remote nonce')
    return hmacSha256(realLocalKey, remoteNonce)
}

// Checks the device's step 2 reply and returns its nonce, or null if it is not exactly
// 48 bytes (a 16-byte nonce and a 32-byte HMAC) or the HMAC is wrong. Do not continue on
// null. That check is the only thing standing between your driver and a device that does
// not hold the key. Exactly 48 is what a kettle and a pool heat pump sent on every one
// of 153 handshakes logged on 13 Dec 2026.
byte[] sessionStepTwoRemoteNonce(byte[] realLocalKey, byte[] localNonce, byte[] stepTwoPayload) {
    checkTuyaKey(realLocalKey, 'the local key')
    checkTuyaNonce(localNonce, 'the local nonce')
    if (stepTwoPayload == null || stepTwoPayload.length != 48) { return null }
    byte[] remoteNonce = slice(stepTwoPayload, 0, 16)
    byte[] expect = hmacSha256(realLocalKey, localNonce)
    int diff = 0
    for (int i = 0; i < 32; i++) { diff |= (expect[i] ^ stepTwoPayload[16 + i]) }
    if (diff != 0) { return null }
    return remoteNonce
}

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
    if (logEnable) { log.debug 'Tuya LAN: socket released' }
}

void connect() {
    try {
        interfaces.rawSocket.close()
    } catch (ignored) { }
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
    state.localNonce = toHex(randomBytes(16))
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
    byte[] frame = packFrame(key, state.seqno as long, cmd, payload, randomBytes(12))
    if (logEnable) { log.debug "Tuya LAN tx cmd=${cmd} seq=${state.seqno} ${frame.length} bytes" }
    interfaces.rawSocket.sendMessage(toHex(frame))
}

void parse(String hexMessage) {
    String buf = (state.rxBuffer ?: '') + hexMessage
    // frames may arrive split or coalesced; take whole ones from the front
    while (true) {
        int start = buf.indexOf('00006699')
        if (start < 0 || buf.length() - start < 44) { break }
        byte[] head = fromHex(buf.substring(start, start + 36))
        long length = readBe32(head, 14)
        int frameChars = (18 + (int) length + 4) * 2
        if (buf.length() - start < frameChars) { break }
        byte[] frame = fromHex(buf.substring(start, start + frameChars))
        buf = buf.substring(start + frameChars)
        handleFrame(frame)
    }
    state.rxBuffer = buf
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

byte[] randomBytes(int n) {
    byte[] o = new byte[n]
    int filled = 0
    while (filled < n) {
        String u = UUID.randomUUID().toString().replace('-', '')
        for (int i = 0; i < 16 && filled < n; i++) {
            o[filled++] = (byte) Integer.parseInt(u.substring(i * 2, i * 2 + 2), 16)
        }
    }
    return o
}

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

// ===================== AES-GCM, built from AES/ECB =====================

// AES-GCM built from AES/ECB only, for the Hubitat Groovy sandbox.
// The sandbox refuses javax.crypto.spec.GCMParameterSpec and Class.forName, but allows
// javax.crypto.Cipher with "AES/ECB/NoPadding" and javax.crypto.spec.SecretKeySpec
// (measured on a C-8, platform 2.5.3.149, 11 Dec 2026). So the counter mode and the
// GHASH authenticator are done here by hand. System.arraycopy is refused by the sandbox
// as well, so every copy below is an explicit loop.
//
// Needed for Tuya LAN protocol 3.5, which wraps every frame in AES-GCM.


// ---------------------------------------------------------------- AES block

byte[] aesBlock(byte[] key, byte[] block) {
    Cipher c = Cipher.getInstance('AES/ECB/NoPadding')
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, 'AES'))
    return c.doFinal(block)
}

// ------------------------------------------------------- GF(2^128) multiply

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

// Z = X * Y in GF(2^128) with the GCM reduction polynomial, R = 0xE1 || 0^120.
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

// ------------------------------------------------------------------- GHASH

// Absorbs whole 16-byte blocks; a short final block is zero-padded, as GCM requires.
long[] ghashBlocks(long[] h, long[] acc, byte[] data) {
    if (data == null || data.length == 0) return acc
    long[] y = acc
    int full = data.length / 16
    for (int b = 0; b < full; b++) {
        long[] blk = bytesToBlock(data, b * 16)
        y = gfMultiply([y[0] ^ blk[0], y[1] ^ blk[1]] as long[], h)
    }
    int rest = data.length % 16
    if (rest != 0) {
        byte[] pad = new byte[16]
        for (int i = 0; i < rest; i++) pad[i] = data[full * 16 + i]
        long[] blk = bytesToBlock(pad, 0)
        y = gfMultiply([y[0] ^ blk[0], y[1] ^ blk[1]] as long[], h)
    }
    return y
}

// ------------------------------------------------------------ counter mode

byte[] incr32(byte[] ctr) {
    byte[] out = new byte[16]
    for (int i = 0; i < 16; i++) out[i] = ctr[i]
    for (int i = 15; i >= 12; i--) {
        int v = (out[i] & 0xFF) + 1
        out[i] = (byte) (v & 0xFF)
        if (v <= 0xFF) break
    }
    return out
}

byte[] gctr(byte[] key, byte[] startCtr, byte[] data) {
    if (data == null || data.length == 0) return new byte[0]
    byte[] out = new byte[data.length]
    byte[] ctr = startCtr
    int done = 0
    while (done < data.length) {
        byte[] ks = aesBlock(key, ctr)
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

// 96-bit IV only, which is what Tuya 3.5 uses. Returns [cipherText, 16-byte tag].
List gcmEncrypt(byte[] key, byte[] iv, byte[] plain, byte[] aad) {
    byte[] hBytes = aesBlock(key, new byte[16])
    long[] h = bytesToBlock(hBytes, 0)

    byte[] j0 = new byte[16]
    for (int i = 0; i < 12; i++) j0[i] = iv[i]
    j0[15] = (byte) 1

    byte[] cipherText = gctr(key, incr32(j0), plain)

    long[] s = ghashBlocks(h, [0L, 0L] as long[], aad)
    s = ghashBlocks(h, s, cipherText)

    byte[] lengths = new byte[16]
    long aadBits = ((long) (aad == null ? 0 : aad.length)) * 8L
    long ctBits = ((long) cipherText.length) * 8L
    for (int i = 0; i < 8; i++) {
        lengths[i] = (byte) ((aadBits >>> (56 - 8 * i)) & 0xFF)
        lengths[8 + i] = (byte) ((ctBits >>> (56 - 8 * i)) & 0xFF)
    }
    s = ghashBlocks(h, s, lengths)

    byte[] tag = gctr(key, j0, blockToBytes(s))
    return [cipherText, tag]
}

// Returns the plaintext, or null when the tag does not verify.
byte[] gcmDecrypt(byte[] key, byte[] iv, byte[] cipherText, byte[] aad, byte[] tag) {
    byte[] hBytes = aesBlock(key, new byte[16])
    long[] h = bytesToBlock(hBytes, 0)
    byte[] j0 = new byte[16]
    for (int i = 0; i < 12; i++) j0[i] = iv[i]
    j0[15] = (byte) 1
    long[] s = ghashBlocks(h, [0L, 0L] as long[], aad)
    s = ghashBlocks(h, s, cipherText)
    byte[] lengths = new byte[16]
    long aadBits = ((long) (aad == null ? 0 : aad.length)) * 8L
    long ctBits = ((long) cipherText.length) * 8L
    for (int i = 0; i < 8; i++) {
        lengths[i] = (byte) ((aadBits >>> (56 - 8 * i)) & 0xFF)
        lengths[8 + i] = (byte) ((ctBits >>> (56 - 8 * i)) & 0xFF)
    }
    s = ghashBlocks(h, s, lengths)
    byte[] want = gctr(key, j0, blockToBytes(s))

    int diff = 0
    for (int i = 0; i < 16; i++) diff |= (want[i] ^ tag[i])
    if (diff != 0) return null

    return gctr(key, incr32(j0), cipherText)
}

// ===================== Tuya 3.5 framing =====================

// Tuya LAN protocol 3.5 framing, for the Hubitat Groovy sandbox.
// Builds on TuyaGcm.groovy (hand-rolled AES-GCM; the sandbox blocks GCMParameterSpec).
//
// Frame layout (the "6699" format):
//   prefix(4)=00 00 66 99 | unknown(2) | seqno(4) | cmd(4) | length(4)
//   | iv(12) | ciphertext | tag(16) | suffix(4)=00 00 99 66
// length = ciphertext + 28 (iv 12 + tag 16)
// GCM additional authenticated data = the 14 header bytes after the prefix.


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
    int n = Math.min(a.length, b.length)
    byte[] o = new byte[n]
    for (int i = 0; i < n; i++) { o[i] = (byte) (a[i] ^ b[i]) }
    return o
}

byte[] sha256(byte[] data) {
    return MessageDigest.getInstance('SHA-256').digest(data)
}

// HMAC-SHA256 built on MessageDigest: javax.crypto.Mac is not relied on here,
// and SHA-256 is available in the sandbox.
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

// ---------- framing ----------

byte[] packFrame(byte[] key, long seqno, int cmd, byte[] payload, byte[] iv) {
    long length = payload.length + 28L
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

// Returns [seqno, cmd, retcode, payload] or null when the tag does not verify.
// Received 6699 frames carry a 4-byte return code ahead of the payload.
List unpackFrame(byte[] key, byte[] frame) {
    if (frame.length < 22) { return null }
    if (frame[0] != (byte) 0x00 || frame[1] != (byte) 0x00 ||
        frame[2] != (byte) 0x66 || frame[3] != (byte) 0x99) { return null }

    long seqno = readBe32(frame, 6)
    long cmd = readBe32(frame, 10)
    long length = readBe32(frame, 14)

    int cipherLen = (int) (length - 28L)
    if (cipherLen < 0 || 18 + (int) length + 4 > frame.length) { return null }

    byte[] aad = slice(frame, 4, 14)
    byte[] iv = slice(frame, 18, 12)
    byte[] cipherText = slice(frame, 30, cipherLen)
    byte[] tag = slice(frame, 30 + cipherLen, 16)

    byte[] plain = gcmDecrypt(key, iv, cipherText, aad, tag)
    if (plain == null) { return null }
    if (plain.length < 4) { return [seqno, cmd, 0L, plain] }
    long retcode = readBe32(plain, 0)
    return [seqno, cmd, retcode, slice(plain, 4, plain.length - 4)]
}

// ---------- session key ----------

// 3.5 session key: AES-GCM encrypt (localNonce XOR remoteNonce) under the
// device's local key, with iv = the first 12 bytes of the local nonce and no
// AAD.  The 16-byte ciphertext is the session key; the tag is discarded.
byte[] deriveSessionKey(byte[] realLocalKey, byte[] localNonce, byte[] remoteNonce) {
    byte[] iv = slice(localNonce, 0, 12)
    List enc = gcmEncrypt(realLocalKey, iv, xorBytes(localNonce, remoteNonce), null)
    return (byte[]) enc[0]
}

// Step 1 payload: the client nonce, sent as cmd 3 under the device local key.
// Step 3 payload: HMAC-SHA256(local key, remote nonce), sent as cmd 5.
byte[] sessionStepThreePayload(byte[] realLocalKey, byte[] remoteNonce) {
    return hmacSha256(realLocalKey, remoteNonce)
}

// Verifies the device's step 2 reply and returns its nonce, or null on mismatch.
byte[] sessionStepTwoRemoteNonce(byte[] realLocalKey, byte[] localNonce, byte[] stepTwoPayload) {
    if (stepTwoPayload == null || stepTwoPayload.length < 48) { return null }
    byte[] remoteNonce = slice(stepTwoPayload, 0, 16)
    byte[] expect = hmacSha256(realLocalKey, localNonce)
    int diff = 0
    for (int i = 0; i < 32; i++) { diff |= (expect[i] ^ stepTwoPayload[16 + i]) }
    if (diff != 0) { return null }
    return remoteNonce
}

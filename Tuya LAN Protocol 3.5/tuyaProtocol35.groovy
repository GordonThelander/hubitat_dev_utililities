library(
    name: 'tuyaProtocol35',
    namespace: 'tuyalan',
    author: 'Gordon Thelander',
    description: 'Tuya LAN protocol 3.5 framing and session handshake for Hubitat drivers',
    category: 'Utility',
    documentationLink: 'https://github.com/GordonThelander/hubitat_dev_utililities'
)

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

import java.security.MessageDigest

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

// ---------- framing ----------

// The IV is supplied rather than generated here so that tests can pin it. In a driver,
// pass 12 fresh random bytes per frame: a repeated IV under one key breaks GCM outright.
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

// Returns [seqno, cmd, retcode, payload], or null when the frame is malformed or the tag
// does not verify. A null here means the bytes are not from something holding the key:
// treat it as a failure, never as an empty reading.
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

// ---------- session ----------

// The session key: GCM-encrypt (localNonce XOR remoteNonce) under the device's local key
// with the first 12 bytes of the local nonce as the IV and no AAD. The 16-byte
// ciphertext IS the key; the tag is discarded.
byte[] deriveSessionKey(byte[] realLocalKey, byte[] localNonce, byte[] remoteNonce) {
    byte[] iv = slice(localNonce, 0, 12)
    List enc = gcmEncrypt(realLocalKey, iv, xorBytes(localNonce, remoteNonce), null)
    return (byte[]) enc[0]
}

// Step 3's payload, sent as cmd 5 under the device's local key.
byte[] sessionStepThreePayload(byte[] realLocalKey, byte[] remoteNonce) {
    return hmacSha256(realLocalKey, remoteNonce)
}

// Checks the device's step 2 reply and returns its nonce, or null if the HMAC is wrong.
// Do not continue on null. That check is the only thing standing between your driver and
// a device that does not hold the key.
byte[] sessionStepTwoRemoteNonce(byte[] realLocalKey, byte[] localNonce, byte[] stepTwoPayload) {
    if (stepTwoPayload == null || stepTwoPayload.length < 48) { return null }
    byte[] remoteNonce = slice(stepTwoPayload, 0, 16)
    byte[] expect = hmacSha256(realLocalKey, localNonce)
    int diff = 0
    for (int i = 0; i < 32; i++) { diff |= (expect[i] ^ stepTwoPayload[16 + i]) }
    if (diff != 0) { return null }
    return remoteNonce
}

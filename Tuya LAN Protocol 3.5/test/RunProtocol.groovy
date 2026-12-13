// Checks tuyaProtocol35.groovy against frames built by a separate Python implementation
// of the same documented layout. Agreement between two implementations written from the
// same description is what gives any confidence the description is right.
//
// Nothing here comes from a real device: the key and nonces are invented.
//
//   groovy test/RunProtocol.groovy

import groovy.json.JsonSlurper

byte[] hex(String s) {
    if (s == null || s.length() == 0) { return new byte[0] }
    byte[] o = new byte[(int) (s.length() / 2)]
    for (int i = 0; i < o.length; i++) {
        o[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16)
    }
    return o
}

String toHex(byte[] b) {
    StringBuilder sb = new StringBuilder()
    for (byte x : b) { sb.append(String.format('%02x', x)) }
    return sb.toString()
}

// Both libraries are concatenated so their methods share one scope, which is what the
// hub's #include does. The library() calls mean nothing off-hub, so they are stripped.
def loadLibraries(List paths) {
    List imports = []
    List bodies = []
    paths.each { String p ->
        String src = new File(p).text.replaceFirst(/(?s)^library\s*\(.*?\)\s*/, '')
        src.eachLine { String line ->
            if (line.trim().startsWith('import ')) {
                if (!imports.contains(line.trim())) { imports << line.trim() }
            } else {
                bodies << line
            }
        }
    }
    return new GroovyShell().parse(imports.join('\n') + '\n' + bodies.join('\n'))
}

def tuya = loadLibraries(['tuyaGcm.groovy', 'tuyaProtocol35.groovy'])
def v = new JsonSlurper().parse(new File('test/protocol-vectors.json'))

int pass = 0
int fail = 0

void report(String what, boolean ok) {
    println (ok ? "  ok    ${what}" : "  FAIL  ${what}")
}

// --- the session handshake ---
byte[] localKey = hex(v.localKey)
byte[] localNonce = hex(v.localNonce)
byte[] remoteNonce = hex(v.remoteNonce)

boolean sessOk = toHex(tuya.deriveSessionKey(localKey, localNonce, remoteNonce)) == v.sessionKey
report('session key matches', sessOk); sessOk ? pass++ : fail++

byte[] gotNonce = tuya.sessionStepTwoRemoteNonce(localKey, localNonce, hex(v.stepTwoPayload))
boolean nonceOk = gotNonce != null && toHex(gotNonce) == v.remoteNonce
report('step 2 HMAC accepted and the device nonce read back', nonceOk); nonceOk ? pass++ : fail++

// A tampered step 2 must be refused. Without this check a driver will happily complete a
// handshake with something that does not hold the key.
byte[] tampered = hex(v.stepTwoPayload)
tampered[20] = (byte) (tampered[20] ^ 0x01)
boolean refuses = tuya.sessionStepTwoRemoteNonce(localKey, localNonce, tampered) == null
report('step 2 with a flipped HMAC bit is REFUSED', refuses); refuses ? pass++ : fail++

boolean stepThreeOk = toHex(tuya.sessionStepThreePayload(localKey, remoteNonce)) == v.stepThreePayload
report('step 3 HMAC matches', stepThreeOk); stepThreeOk ? pass++ : fail++

// --- framing ---
v.frames.each { f ->
    byte[] key = hex(f.key)
    byte[] built = tuya.packFrame(key, (long) f.seqno, (int) f.cmd, hex(f.payload), hex(f.iv))
    boolean packOk = toHex(built) == f.frame
    report("cmd ${f.cmd}, ${hex(f.payload).length} byte payload: frame matches", packOk)
    packOk ? pass++ : fail++
    if (!packOk) {
        println "        want ${f.frame}"
        println "        got  ${toHex(built)}"
    }

    // Unpacking our own frame must give the payload back. A real device prefixes a
    // 4-byte return code, which this frame does not carry, so the first four bytes are
    // consumed as one - hence comparing against the payload minus its first four bytes.
    List got = tuya.unpackFrame(key, hex(f.frame))
    byte[] payload = hex(f.payload)
    String expectTail = payload.length >= 4 ? toHex(tuya.slice(payload, 4, payload.length - 4)) : ''
    boolean unpackOk = got != null && got[0] == (long) f.seqno && got[1] == (long) f.cmd &&
                       toHex((byte[]) got[3]) == expectTail
    report("cmd ${f.cmd}: unpacks, sequence and command read back", unpackOk)
    unpackOk ? pass++ : fail++

    // A single flipped ciphertext bit must be rejected, not silently returned.
    byte[] bad = hex(f.frame)
    bad[31] = (byte) (bad[31] ^ 0x01)
    boolean rejected = tuya.unpackFrame(key, bad) == null
    report("cmd ${f.cmd}: a flipped ciphertext bit is REJECTED", rejected)
    rejected ? pass++ : fail++
}

// --- hostile and broken input: refused, never a crash or a big allocation ---
def check = { String what, boolean ok ->
    report(what, ok)
    ok ? pass++ : fail++
}
def throwsIllegal = { Closure c ->
    try { c(); return false } catch (IllegalArgumentException ignored) { return true }
}
// Returns true when the closure neither throws nor returns anything but null.
def refusedQuietly = { Closure c ->
    try { return c() == null } catch (Throwable t) { println "        threw ${t}"; return false }
}
def withLength = { byte[] frame, long length ->
    byte[] c = frame.clone()
    byte[] l = tuya.be32(length)
    for (int i = 0; i < 4; i++) { c[14 + i] = l[i] }
    c
}

def big = v.frames.find { it.cmd == 13 }
byte[] fKey = hex(big.key)
byte[] good = hex(big.frame)

[0xFFFFFFFFL, 0x80000000L, 0x7FFFFFFFL, 27L, 0L].each { long len ->
    check("length field 0x${Long.toHexString(len)} is refused",
          refusedQuietly { tuya.unpackFrame(fKey, withLength(good, len)) })
}
boolean everyCut = true
for (int cut = 0; cut < good.length; cut++) {
    if (!refusedQuietly { tuya.unpackFrame(fKey, tuya.slice(good, 0, cut)) }) { everyCut = false }
}
check("a frame cut short at every one of its ${good.length} positions is refused", everyCut)
check('a frame with one trailing byte is refused',
      refusedQuietly { tuya.unpackFrame(fKey, tuya.concat([good, [0x00] as byte[]])) })
byte[] badSuffix = good.clone(); badSuffix[good.length - 1] = (byte) 0x67
check('a frame with a wrong suffix is refused', refusedQuietly { tuya.unpackFrame(fKey, badSuffix) })
byte[] badPrefix = good.clone(); badPrefix[2] = (byte) 0x67
check('a frame with a wrong prefix is refused', refusedQuietly { tuya.unpackFrame(fKey, badPrefix) })
check('a null frame is refused', refusedQuietly { tuya.unpackFrame(fKey, null) })
byte[] huge = new byte[tuya.TUYA_MAX_FRAME + 1]
check('a frame over the size cap is refused', refusedQuietly { tuya.unpackFrame(fKey, huge) })

// A reply with no room for a return code must not read as success.
def empty = v.frames.find { hex(it.payload).length == 0 }
List noRc = tuya.unpackFrame(hex(empty.key), hex(empty.frame))
check('a frame too short to hold a return code gives a null retcode, not 0',
      noRc != null && noRc[2] == null)

// --- outbound limits ---
check('packFrame refuses seqno -1', throwsIllegal { tuya.packFrame(fKey, -1L, 13, new byte[1], new byte[12]) })
check('packFrame refuses seqno 2^32', throwsIllegal { tuya.packFrame(fKey, 0x100000000L, 13, new byte[1], new byte[12]) })
check('packFrame refuses a negative cmd', throwsIllegal { tuya.packFrame(fKey, 1L, -1, new byte[1], new byte[12]) })
check('packFrame refuses a null payload', throwsIllegal { tuya.packFrame(fKey, 1L, 13, null, new byte[12]) })
check('packFrame refuses an 11-byte IV', throwsIllegal { tuya.packFrame(fKey, 1L, 13, new byte[1], new byte[11]) })
check('packFrame refuses a payload over the size cap',
      throwsIllegal { tuya.packFrame(fKey, 1L, 13, new byte[tuya.TUYA_MAX_FRAME], new byte[12]) })
check('the largest allowed frame is built',
      tuya.packFrame(fKey, 1L, 13, new byte[tuya.TUYA_MAX_FRAME - 50], new byte[12]).length == tuya.TUYA_MAX_FRAME)

// --- secure IVs ---
// A finite check like this catches a constant or repeated IV, not weak randomness.
byte[] a = tuya.packFrame(fKey, 1L, 13, hex(big.payload))
byte[] b = tuya.packFrame(fKey, 1L, 13, hex(big.payload))
check('the IV-generating packFrame gives a different IV each call and both unpack',
      toHex(tuya.slice(a, 18, 12)) != toHex(tuya.slice(b, 18, 12)) &&
      tuya.unpackFrame(fKey, a) != null && tuya.unpackFrame(fKey, b) != null)
Set seen = new HashSet()
for (int i = 0; i < 2000; i++) { seen << toHex(tuya.tuyaRandomBytes(12)) }
check('2000 generated IVs are all different', seen.size() == 2000)
check('tuyaRandomBytes refuses a size of 0', throwsIllegal { tuya.tuyaRandomBytes(0) })

// --- the stream: TCP splits and joins frames as it likes ---
byte[] f1 = hex(v.frames[0].frame)
byte[] f2 = hex(v.frames[1].frame)
byte[] f3 = hex(v.frames[2].frame)
byte[] three = tuya.concat([f1, f2, f3])

List all = tuya.splitFrames(three)
check('three frames arriving together come out as three whole frames',
      all != null && all[0].size() == 3 && ((byte[]) all[1]).length == 0 &&
      toHex((byte[]) all[0][0]) == toHex(f1) && toHex((byte[]) all[0][2]) == toHex(f3))

// Feed the three frames in two chunks, split at every possible byte.
boolean everySplit = true
for (int cut = 0; cut <= three.length; cut++) {
    List firstPart = tuya.splitFrames(tuya.slice(three, 0, cut))
    if (firstPart == null) { everySplit = false; break }
    byte[] rest = tuya.concat([(byte[]) firstPart[1], tuya.slice(three, cut, three.length - cut)])
    List secondPart = tuya.splitFrames(rest)
    if (secondPart == null || firstPart[0].size() + secondPart[0].size() != 3 ||
        ((byte[]) secondPart[1]).length != 0) { everySplit = false; break }
}
check("three frames split at every one of ${three.length + 1} byte positions reassemble", everySplit)

List partial = tuya.splitFrames(tuya.slice(f3, 0, 40))
check('a partial frame is kept as the tail, not dropped',
      partial != null && partial[0].isEmpty() && ((byte[]) partial[1]).length == 40)
check('garbage in front of a frame drops the stream',
      tuya.splitFrames(tuya.concat([[0x01, 0x02] as byte[], f1])) == null)
check('a wrong first prefix byte is caught before the header is complete',
      tuya.splitFrames([0x00, 0x01] as byte[]) == null)
check('an impossible length drops the stream, without waiting for 4 GB',
      tuya.splitFrames(tuya.slice(withLength(f3, 0xFFFFFFFFL), 0, 18)) == null)
check('a length over the size cap drops the stream',
      tuya.splitFrames(tuya.slice(withLength(f3, (long) tuya.TUYA_MAX_FRAME), 0, 18)) == null)
byte[] f1BadSuffix = f1.clone(); f1BadSuffix[f1.length - 2] = (byte) 0x00
check('a frame with a wrong suffix drops the stream', tuya.splitFrames(f1BadSuffix) == null)

// --- the handshake's own inputs ---
check('deriveSessionKey refuses a 15-byte local nonce',
      throwsIllegal { tuya.deriveSessionKey(localKey, new byte[15], remoteNonce) })
check('deriveSessionKey refuses a 17-byte remote nonce',
      throwsIllegal { tuya.deriveSessionKey(localKey, localNonce, new byte[17]) })
check('deriveSessionKey refuses a 15-byte local key',
      throwsIllegal { tuya.deriveSessionKey(new byte[15], localNonce, remoteNonce) })
check('step 3 refuses a 15-byte remote nonce',
      throwsIllegal { tuya.sessionStepThreePayload(localKey, new byte[15]) })
byte[] step2 = hex(v.stepTwoPayload)
check('a 47-byte step 2 reply is refused',
      tuya.sessionStepTwoRemoteNonce(localKey, localNonce, tuya.slice(step2, 0, 47)) == null)
check('a 49-byte step 2 reply is refused',
      tuya.sessionStepTwoRemoteNonce(localKey, localNonce, tuya.concat([step2, [0x00] as byte[]])) == null)
check('step 2 refuses a 17-byte local nonce',
      throwsIllegal { tuya.sessionStepTwoRemoteNonce(localKey, new byte[17], step2) })

// --- the hub driver carries a copy of both libraries; it must be the same code ---
// TuyaLanDevice.groovy inlines the libraries so it installs as one file. If the copy
// drifts, these tests stop describing what runs on the hub.
String driver = new File('TuyaLanDevice.groovy').text.replace('\r\n', '\n')
['tuyaGcm.groovy', 'tuyaProtocol35.groovy'].each { String lib ->
    String body = new File(lib).text.replace('\r\n', '\n')
            .replaceFirst(/(?s)^library\s*\(.*?\)\s*/, '')
            .readLines().findAll { !it.trim().startsWith('import ') }.join('\n').trim()
    check("TuyaLanDevice.groovy carries ${lib} unchanged", driver.contains(body))
}

println ''
println "TOTAL: ${pass} passed, ${fail} failed"
System.exit(fail == 0 ? 0 : 1)

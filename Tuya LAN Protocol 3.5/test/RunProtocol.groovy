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

println ''
println "TOTAL: ${pass} passed, ${fail} failed"
System.exit(fail == 0 ? 0 : 1)

# Tuya LAN Protocol 3.5

Two Hubitat libraries that let a driver talk to a current-generation Tuya device **on the
local network**, with no cloud and no internet dependency at runtime.

Tuya devices up to protocol 3.4 use AES-ECB with a plain checksum, which several Hubitat
drivers already speak. Protocol 3.5 replaced that with **AES-GCM** and added a three-frame
session handshake. Every earlier driver stops at that door, so recently manufactured Tuya
devices are cloud-only on Hubitat — until the hub can do GCM.

The hub cannot, directly. That is the problem this solves.

## Contents

| File | Status | Purpose |
| --- | --- | --- |
| `tuyaGcm.groovy` | Working, tested | AES-GCM built from `AES/ECB/NoPadding` alone, because the sandbox refuses `GCMParameterSpec`. Not Tuya-specific — any driver needing GCM can use it. |
| `tuyaProtocol35.groovy` | Working, tested | The "6699" frame format, the session-key derivation and the three-frame handshake. |
| `ExampleDriver.groovy` | Skeleton | A driver that connects, handshakes, reads status and closes. Shows the socket flow; does not map data points. |
| `test/RunVectors.groovy` | Test | 353 known-answer cases (AES-128, -192 and -256), malformed-input and tamper checks, and the fast GHASH checked against the plain one. |
| `test/RunProtocol.groovy` | Test | Frames checked byte-for-byte against an independent Python implementation, plus hostile and broken frames, a split and joined byte stream, and the handshake's own inputs. |
| `test/Bench.groovy` | Benchmark | Times this against the straightforward implementation. |

## Why the hub needs a hand-written GCM

The Hubitat Groovy sandbox allows `javax.crypto.Cipher` with `AES/ECB/NoPadding` and
`javax.crypto.spec.SecretKeySpec`. It refuses `javax.crypto.spec.GCMParameterSpec` and
`Class.forName`, so `AES/GCM/NoPadding` cannot be constructed however you come at it. It
refuses `System.arraycopy` too, which is why every array copy in these files is a
written-out loop. Measured on a C-8, platform 2.5.3.149, December 2026.

This is almost certainly blocking by omission rather than a decision about GCM: the
allowlist was built for the common cases and that parameter class was never added.

GCM is not a mysterious primitive, though. It is AES in counter mode for secrecy plus a
polynomial MAC over GF(2^128) for integrity, and both are reachable from a raw AES block.
So the counter mode and the GHASH authenticator are written out here by hand.

## Installing

1. **Drivers and Apps Code → Libraries → New Library**, paste `tuyaGcm.groovy`, save.
2. Same again for `tuyaProtocol35.groovy`.
3. In your driver:

```groovy
#include tuyalan.tuyaGcm
#include tuyalan.tuyaProtocol35
```

`tuyaProtocol35` depends on `tuyaGcm`, so include both, that way round.

## Using it

```groovy
// Build a frame. This picks a fresh secure random IV itself.
byte[] frame = packFrame(key, seqno, cmd, payload)

// The socket hands you hex in chunks that ignore frame boundaries. Keep a buffer,
// and let splitFrames cut the whole frames off the front of it.
List split = splitFrames(buffer)        // [frames, tail], or null: drop the connection
List got = unpackFrame(key, frame)      // [seqno, cmd, retcode, payload], or null

// The handshake, in three frames.
byte[] remoteNonce = sessionStepTwoRemoteNonce(localKey, localNonce, stepTwoPayload)
byte[] sessionKey  = deriveSessionKey(localKey, localNonce, remoteNonce)
byte[] stepThree   = sessionStepThreePayload(localKey, remoteNonce)
```

`unpackFrame` returning `null` means the bytes did not come from something holding the
key. Treat it as a failure. Do not treat it as an empty reading.

### The rules the libraries enforce

| Input | Rule |
| --- | --- |
| GCM key | 16, 24 or 32 bytes; a Tuya local or session key exactly 16 |
| GCM IV | exactly 12 bytes |
| GCM tag | exactly 16 bytes; no truncated tags |
| Handshake nonces | exactly 16 bytes each; a step 2 reply exactly 48 bytes |
| A frame | at most 64 KB, its length field checked before anything is allocated, the right prefix and suffix, and nothing after it |

A caller's own mistake (a wrong-sized key, a null payload) throws
`IllegalArgumentException`. Anything that came off the wire and is the wrong shape gives
`null` instead, because a malformed frame is a rejected frame, not a crash. A reply too
short to hold a return code has a `retcode` of `null`, not 0, so it never reads as success.

`packFrame(key, seqno, cmd, payload, iv)` still exists, so tests can pin the IV. If you
call it yourself, the IV is your responsibility: a repeated IV under one key breaks GCM.
IVs come from `SecureRandom`, which the hub's sandbox allows (checked on a C-8, platform
2.5.3.149, December 2026). There is no fallback: if it fails, nothing is sent. Random
96-bit IVs stay safe for about four billion frames under one key; a driver polling every
five minutes uses the long-term key three times a poll, under a million times a year.

**Breaking changes, December 2026:** the checks above, a `null` retcode where it used to
be 0, and `unpackFrame` now refusing a frame with extra bytes after it (cut the stream up
with `splitFrames` first).

Read `ExampleDriver.groovy` for the whole flow over an asynchronous socket.

## What you still have to supply

The device's **id** and **local key**, which come from a Tuya IoT developer account. There
is no way around this, the key is not visible in the Tuya or Smart Life app, and no
amount of packaging makes that step pleasant. The local key is a **16-character string**,
and its raw bytes are the AES key — running it through a hex decoder gives a wrong key
silently, and then every frame fails to authenticate with nothing to say why.

You also have to decide what the device's data points mean. That is per-device, and it is
read from its instruction set in the Tuya developer console.

## One connection, and the bug it causes

A Tuya device accepts **one** local connection. Hold it open between polls and the owner
is locked out of the Tuya app and the device shows as offline in the cloud.

Worse is what happens when the socket dies. A driver that keeps its session across a
socket error will write into a dead socket indefinitely, and its attributes simply freeze
at their last plausible values. Nothing looks broken. During development here, a heat pump
read "on" for two hours while the app showed it off, and the only clue was `Broken pipe`
in the logs.

So: reconnect per poll, drop the session on any socket error, and release the socket once
the reading is in. A fresh handshake costs about 1.9 seconds end to end. That is the price
of not lying about the state of the device, and it is worth paying.

## Testing

```
groovy test/RunVectors.groovy      # 353 known-answer cases and the input checks
groovy test/RunProtocol.groovy     # framing against an independent implementation
groovy test/Bench.groovy ../path/to/older.groovy
```

`RunVectors` checks every case four ways: the ciphertext matches, the tag matches,
decryption returns the plaintext, and **a single flipped tag bit is rejected**. That last
one carries the weight — an authenticator that accepts everything passes the first three.
It also checks the table-driven GHASH against the plain bit-by-bit multiply on 400 random
pairs, because a table can be wrong for only some inputs and still look fine.

`RunProtocol` checks frames byte-for-byte against frames built by a separate Python
implementation of the same documented layout, including that a flipped ciphertext bit is
rejected and that a tampered handshake is refused. The keys and nonces in it are invented;
nothing there comes from a real device.

The vector files are regenerated with `test/make_vectors.py` and
`test/make_protocol_vectors.py`, which need Python's `cryptography` package.

## Speed

GHASH is the whole cost. The straightforward implementation multiplies one bit at a time,
128 iterations per 16 bytes, at about 213 µs a block on Groovy 2.4. This one precomputes
sixteen multiples of H and works four bits at a time: about 89 µs, so roughly 2.4 times
faster, with a one-off table build of about 40 µs per frame.

End to end, on an ordinary laptop with Groovy 2.4 and Java 8:

| Payload | This library | Bit-by-bit | Speed-up |
| --- | --- | --- | --- |
| 32 B | 88 µs | 114 µs | 1.3x |
| 96 B | 75 µs | 156 µs | 2.1x |
| 256 B | 148 µs | 327 µs | 2.2x |
| 512 B | 237 µs | 547 µs | 2.3x |

A hub is considerably slower than a laptop, so treat these as a ratio, not a forecast.

Two warnings for anyone benchmarking this. Discard the result and the compiler deletes
the work: an earlier run had the *slower* implementation completing four GHASH multiplies
in less time than one multiply takes. And whichever payload size is measured first carries
a warm-up penalty that survives every warm-up; running the sizes in the other order moves
the penalty to the other end of the table rather than to another size.

## Honest limits

- **This is hand-rolled cryptography.** It matches its reference on 353 vectors and works
  against real devices, but it has not been independently reviewed. It exists so a hub can
  talk to a plug on your own network. Do not use it to protect anything that matters.
- **Nothing here is proven constant-time.** The tag and HMAC comparisons look at every
  byte rather than stopping at the first difference, but that is not a guarantee in a
  Groovy interpreter, and the GHASH table lookups have not been assessed for timing leaks.
  No certification of any kind is claimed.
- **The libraries are a transport layer, not a driver.** Device behaviour, data point
  mapping and Hubitat capabilities are still yours to write.
- **Tested against the 3.5 devices to hand** — a kettle and a pool heat pump. Other
  devices may have quirks these have not met.

## Prior art, and what is actually new here

Building GCM from AES-ECB inside the sandbox is **not a new idea**, and it would be wrong
to present it as one. Two released Hubitat drivers already do it:

- **Cat Litter Box (Tuya Local)** by Albert Mulder (`almulder`), November 2026 - a full
  protocol 3.5 implementation, framing and session handshake included, with its own
  hand-built GCM. Its source carries the same finding: the sandbox blocks
  `GCMParameterSpec`, so GCM is built from AES-ECB plus GHASH. It is licensed
  **PolyForm Noncommercial**, and it is written for one litter box.
- **Roborock Integration (Local Control)** by `JdThomas24`, November 2026 - not Tuya at
  all, but the same workaround for the same sandbox restriction.

Two people arriving independently at the same approach is reassuring: it says the method
is sound, not clever. Read either as a second opinion on this code.

What is new here is only this: a **general-purpose, reusable pair of libraries** rather
than protocol code embedded in one device's driver, under a permissive licence
(Apache 2.0, from the repository root), with a test suite you can run.

There is also an open Hubitat feature request asking for GCM support directly -
["Enable AES GCM Encryption support in Hubitat Groovy"](https://community.hubitat.com/t/enable-aes-gcm-encryption-support-in-hubitat-groovy/160420),
January 2026, which names Tuya 3.5 as the reason. It received no replies and closed. If
that request is ever granted, these libraries become unnecessary, which would be the best
outcome.

Hubitat also ships a built-in **Tuya Integration (beta)**, platform code rather than
sandboxed Groovy and currently C-8 Pro only. Which protocol versions it speaks is not
documented, so whether it covers 3.5 is unknown.

## Credit

The 3.5 wire format was worked out by the `tinytuya` and `localtuya` projects. The
sandbox workaround was demonstrated first by the two drivers above. This is a packaging
and testing contribution, not a discovery.

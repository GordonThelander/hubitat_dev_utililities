"""Builds protocol 3.5 frames with an independent implementation, for the Groovy side to match.

The keys and nonces here are invented. Nothing in this file comes from a real device, and
nothing in it needs to: the point is to check the Groovy framing against a second
implementation of the same documented layout, written from Python's own AES-GCM.
"""
import hashlib
import hmac
import json
import os
import struct

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

PREFIX = bytes.fromhex('00006699')
SUFFIX = bytes.fromhex('00009966')
LOCAL_KEY = b'0123456789abcdef'


def pack(key, seqno, cmd, payload, iv):
    header = PREFIX + b'\x00\x00' + struct.pack('>III', seqno, cmd, len(payload) + 28)
    aad = header[4:18]
    blob = AESGCM(key).encrypt(iv, payload, aad)
    return header + iv + blob + SUFFIX


def session_key(local_key, local_nonce, remote_nonce):
    xored = bytes(a ^ b for a, b in zip(local_nonce, remote_nonce))
    return AESGCM(local_key).encrypt(local_nonce[:12], xored, None)[:16]


local_nonce = bytes(range(16))
remote_nonce = bytes(range(100, 116))
sess = session_key(LOCAL_KEY, local_nonce, remote_nonce)

cases = []
# Handshake step 1, then two ordinary frames under the session key: a status request with
# an empty payload, and a control frame carrying JSON of a realistic size.
for seqno, cmd, key, payload, iv in [
    (1, 3, LOCAL_KEY, local_nonce, bytes(range(12))),
    (3, 10, sess, b'', bytes(range(20, 32))),
    (4, 13, sess, json.dumps({'protocol': 5, 'data': {'dps': {'1': True, '2': 42}}}).encode(), bytes(range(40, 52))),
]:
    cases.append({'seqno': seqno, 'cmd': cmd, 'key': key.hex(), 'payload': payload.hex(),
                  'iv': iv.hex(), 'frame': pack(key, seqno, cmd, payload, iv).hex()})

out = {
    'localKey': LOCAL_KEY.hex(),
    'localNonce': local_nonce.hex(),
    'remoteNonce': remote_nonce.hex(),
    'sessionKey': sess.hex(),
    'stepTwoPayload': (remote_nonce + hmac.new(LOCAL_KEY, local_nonce, hashlib.sha256).digest()).hex(),
    'stepThreePayload': hmac.new(LOCAL_KEY, remote_nonce, hashlib.sha256).digest().hex(),
    'frames': cases,
}
with open(os.path.join(os.path.dirname(__file__), 'protocol-vectors.json'), 'w') as fh:
    json.dump(out, fh, indent=1)
print('protocol vectors written: %d frames' % len(cases))

"""Generates AES-GCM test vectors from Python's AESGCM, the reference this is checked against.

The 13 hand-picked cases in vectors.json cover the published spec cases and the awkward
lengths (empty, part blocks, exact blocks). These add random coverage on top, because a
table-driven GHASH can be wrong for only some bit patterns and still pass a small suite.
"""
import json
import os
import random
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

random.seed(int(sys.argv[2]) if len(sys.argv) > 2 else 20261212)
count = int(sys.argv[1]) if len(sys.argv) > 1 else 200
# Optional: key sizes in bytes, comma separated, and the output file. The AES-192 suite is
#   python make_vectors.py 40 20261213 24 vectors-aes192.json
key_sizes = [int(k) for k in sys.argv[3].split(',')] if len(sys.argv) > 3 else [16, 32]
out_file = sys.argv[4] if len(sys.argv) > 4 else 'vectors-random.json'
out = []
for _ in range(count):
    key = bytes(random.getrandbits(8) for _ in range(random.choice(key_sizes)))
    iv = bytes(random.getrandbits(8) for _ in range(12))
    pt = bytes(random.getrandbits(8) for _ in range(random.randint(0, 600)))
    aad = bytes(random.getrandbits(8) for _ in range(random.randint(0, 80)))
    blob = AESGCM(key).encrypt(iv, pt, aad or None)
    out.append({'key': key.hex(), 'iv': iv.hex(), 'pt': pt.hex(), 'aad': aad.hex(),
                'ct': blob[:-16].hex(), 'tag': blob[-16:].hex()})
with open(out_file, 'w') as fh:
    json.dump(out, fh)
print('%d random vectors written' % len(out))

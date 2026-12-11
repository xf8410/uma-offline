#!/usr/bin/env python3
"""Write repo secrets using libsodium (PyNaCl)."""
import os, sys, json, base64, urllib.request, urllib.error
from nacl import encoding, public

TOKEN = os.environ["ADMIN_TOKEN"]
REPO = os.environ["REPO"]
API = f"https://api.github.com/repos/{REPO}"


def gh(path, method="GET", body=None):
    data = json.dumps(body).encode() if body else None
    req = urllib.request.Request(API + path, method=method, data=data,
                                 headers={"Authorization": "Bearer " + TOKEN,
                                          "Accept": "application/vnd.github+json",
                                          "User-Agent": "set-secrets",
                                          "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        return e.code, {"error": e.read().decode()[:300]}


def encrypt(pub_b64, value):
    pk = public.PublicKey(pub_b64.encode(), encoding.Base64Encoder())
    return base64.b64encode(public.SealedBox(pk).encrypt(value.encode())).decode()


def main():
    st, k = gh("/actions/secrets/public-key")
    if st != 200:
        print("get public key failed:", st, k); sys.exit(1)
    key_id, key = k["key_id"], k["key"]
    print("key_id:", key_id)
    pairs = [("UNITY_EMAIL", os.environ["UNITY_EMAIL"]),
             ("UNITY_PASSWORD", os.environ["UNITY_PASSWORD"])]
    for name, value in pairs:
        enc = encrypt(key, value)
        st2, resp = gh("/actions/secrets/" + name, "PUT",
                       {"encrypted_value": enc, "key_id": key_id})
        ok = st2 in (201, 204)
        print("  %-18s %s %s" % (name, st2, "OK" if ok else resp))


if __name__ == "__main__":
    main()

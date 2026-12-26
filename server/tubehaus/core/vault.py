"""Members' libraries, locked with a key that only their password opens (HT_ENCRYPT=1 on a public instance)."""
import base64
import glob
import hashlib
import importlib
import secrets
import sys

from . import base
from .base import env

# A random key per account locks its library files (XChaCha20-Poly1305: three times as fast as AES on the ARM servers). The key itself is on the disk only locked with the
# account's password (users.json: "kb", with its own salt "ks"), and a signed-in device carries it in its session
# token, locked with the server's session key: neither the disk alone nor a token alone opens a library. The server
# has a library open only while it answers a request of its owner. A forgotten password can't be got around: whoever
# runs the server can set a new one, but the library locked with the old one stays shut.
# Only for a public instance: elsewhere the server reads the libraries by itself (the feed, new videos to keep), and
# only without single sign-on, where no password ever reaches the server.
ROUNDS = 600_000
_cipher = None


class Locked(Exception):
    """a library that this request has no key for"""


def cipher():
    """ChaCha20_Poly1305 from pycryptodomex, which comes with yt-dlp (in the Docker image: in yt-dlp's own environment), or None"""
    global _cipher
    if _cipher is None:
        _cipher = False
        for p in [None] + sorted(glob.glob("/opt/venv/lib/python%d.%d/site-packages" % sys.version_info[:2])):
            if p:
                sys.path.append(p)
            try:
                _cipher = importlib.import_module("Cryptodome.Cipher.ChaCha20_Poly1305")
                break
            except Exception:
                pass
            finally:
                if p:
                    sys.path.remove(p)
    return _cipher or None


def on():
    """new accounts and those that sign in with their password get a locked library"""
    return bool(base.PUBLIC_MODE and base.ACCOUNTS and env("HT_ENCRYPT", "0").strip() == "1"
                and not env("HT_OIDC_ISSUER", "").strip() and cipher())


def seal(key, data, about):
    """data locked with key; about: what it is (whose, which file), so one can't be put in another's place"""
    nonce = secrets.token_bytes(24)
    c = cipher().new(key=key, nonce=nonce)
    c.update(about.encode())
    out, tag = c.encrypt_and_digest(data)
    return nonce + out + tag


def unseal(key, blob, about):
    """what seal locked; ValueError when the key, the data or about isn't the same"""
    if len(blob) < 40:
        raise ValueError("too short")
    c = cipher().new(key=key, nonce=blob[:24])
    c.update(about.encode())
    return c.decrypt_and_verify(blob[24:-16], blob[-16:])


def text(blob):
    return base64.urlsafe_b64encode(blob).decode().rstrip("=")


def blob(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def _password_key(password, salt):
    return hashlib.pbkdf2_hmac("sha256", password.encode(), b"library:" + salt, ROUNDS)


def new_key():
    return secrets.token_bytes(32)


def lock_key(user, password, key):
    """the fields of users.json that keep key for this password"""
    salt = secrets.token_bytes(16)
    return {"ks": salt.hex(), "kb": text(seal(_password_key(password, salt), key, "key:" + user))}


def open_key(user, password, rec):
    return unseal(_password_key(password, bytes.fromhex(rec["ks"])), blob(rec["kb"]), "key:" + user)

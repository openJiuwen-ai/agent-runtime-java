"""Generates security/golden.json: Python-side reference values for the Java security parity tests.

Run (from this directory) with the same libraries the Python identity center uses:
    uv run --no-project --with pyjwt==2.15.1 --with cryptography python gen_golden.py

Libraries: PyJWT (code repository, https://github.com/jpadilla/pyjwt) and pyca/cryptography
(code repository, https://github.com/pyca/cryptography).
"""

from __future__ import annotations

import base64
import hashlib
import json
from datetime import datetime, timezone

import jwt
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ISS = "openjiuwen-identity"
AUD = "openjiuwen"

key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
priv_pem = key.private_bytes(
    encoding=serialization.Encoding.PEM,
    format=serialization.PrivateFormat.PKCS8,
    encryption_algorithm=serialization.NoEncryption(),
)
pub_pem = key.public_key().public_bytes(
    encoding=serialization.Encoding.PEM,
    format=serialization.PublicFormat.SubjectPublicKeyInfo,
)


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def issued(user_id, display_name, is_admin, groups, surface, now, ttl, jti):
    # Same payload construction as identity_center/security/tokens.py issue_access_token.
    payload = {
        "sub": user_id,
        "name": display_name or user_id,
        "is_admin": bool(is_admin),
        "groups": groups or [],
        "iss": ISS,
        "aud": AUD,
        "iat": now,
        "exp": datetime.fromtimestamp(now.timestamp() + ttl, tz=timezone.utc),
        "jti": jti,
        "typ": "access",
        "surface": surface,
    }
    return jwt.encode(payload, priv_pem, algorithm="RS256")


def raw_token(header: dict, payload, sign: bool = True) -> str:
    # Hand-built compact JWS so malformed variants can be produced.
    h = b64url(json.dumps(header, separators=(",", ":")).encode())
    p = b64url(payload if isinstance(payload, bytes) else json.dumps(payload, separators=(",", ":")).encode())
    from cryptography.hazmat.primitives.asymmetric import padding

    sig = key.sign(f"{h}.{p}".encode(), padding.PKCS1v15(), hashes.SHA256()) if sign else b"x"
    return f"{h}.{p}.{b64url(sig)}"


def decode(token):
    try:
        return {"claims": jwt.decode(
            token, pub_pem, algorithms=["RS256"], audience=AUD, issuer=ISS,
            options={"require": ["exp", "iat", "sub"]},
        )}
    except jwt.PyJWTError as exc:
        return {"error": type(exc).__name__, "message": str(exc)}
    except Exception as exc:  # noqa: BLE001 - recorded so the Java test can see non-PyJWT failures
        return {"error": "!" + type(exc).__name__, "message": str(exc)}


now = datetime(2026, 1, 2, 3, 4, 5, 123456, tzinfo=timezone.utc)
issued_cases = [
    {"user_id": "u-1", "display_name": "Zo\u00eb \u6d4b\u8bd5 \"q\" </> \\ \u2028\x7f\U0001F600\n",
     "is_admin": True, "groups": ["g1", "\u7ec4"], "surface": "user", "ttl": 1800,
     "jti": "6f1c1b9e-1d6c-4d43-9a43-6c0c4b0b8a11"},
    {"user_id": "admin", "display_name": None, "is_admin": False, "groups": None, "surface": "manager",
     "ttl": 60, "jti": "00000000-0000-4000-8000-000000000000"},
    {"user_id": "x", "display_name": "", "is_admin": False, "groups": [], "surface": "manager",
     "ttl": 0, "jti": "j"},
]
for case in issued_cases:
    case["token"] = issued(case["user_id"], case["display_name"], case["is_admin"], case["groups"],
                           case["surface"], now, case["ttl"], case["jti"])
    case["iat"] = int(now.timestamp())

VALID_IAT, VALID_EXP = 1_700_000_000, 4_000_000_000
HDR = {"alg": "RS256", "typ": "JWT"}


def claims(**overrides):
    base = {"sub": "u-1", "iss": ISS, "aud": AUD, "iat": VALID_IAT, "exp": VALID_EXP, "surface": "manager"}
    for name, value in overrides.items():
        if value is ...:
            base.pop(name, None)
        else:
            base[name] = value
    return base


good = raw_token(HDR, claims())
h, p, s = good.split(".")
decode_cases = {
    "valid": good,
    "valid_aud_list": raw_token(HDR, claims(aud=["other", AUD])),
    "valid_exp_float": raw_token(HDR, claims(exp=4000000000.9)),
    "valid_iat_string": raw_token(HDR, claims(iat=" 1700000000 ")),
    "valid_iat_bool": raw_token(HDR, claims(iat=True)),
    "valid_no_typ_header": raw_token({"alg": "RS256"}, claims()),
    "valid_kid_header": raw_token({"alg": "RS256", "kid": "k1"}, claims()),
    "valid_padded_signature": f"{h}.{p}.{s}==",
    "valid_unicode_escape": raw_token(HDR, claims(name="\u00e9")),
    "valid_nbf_past": raw_token(HDR, claims(nbf=VALID_IAT)),
    "valid_big_exp": raw_token(HDR, claims(exp=10 ** 30)),
    "expired": raw_token(HDR, claims(exp=VALID_IAT + 100)),
    "exp_null": raw_token(HDR, claims(exp=None)),
    "exp_missing": raw_token(HDR, claims(exp=...)),
    "iat_missing": raw_token(HDR, claims(iat=...)),
    "sub_missing": raw_token(HDR, claims(sub=...)),
    "sub_int": raw_token(HDR, claims(sub=5)),
    "iat_future": raw_token(HDR, claims(iat=VALID_EXP)),
    "iat_string_bad": raw_token(HDR, claims(iat="abc")),
    "iat_list": raw_token(HDR, claims(iat=[1])),
    "nbf_future": raw_token(HDR, claims(nbf=VALID_EXP)),
    "nbf_bad": raw_token(HDR, claims(nbf="x")),
    "exp_bad": raw_token(HDR, claims(exp="x")),
    "exp_string_ok": raw_token(HDR, claims(exp="4000000000")),
    "aud_missing": raw_token(HDR, claims(aud=...)),
    "aud_empty_string": raw_token(HDR, claims(aud="")),
    "aud_empty_list": raw_token(HDR, claims(aud=[])),
    "aud_null": raw_token(HDR, claims(aud=None)),
    "aud_wrong": raw_token(HDR, claims(aud="nope")),
    "aud_int": raw_token(HDR, claims(aud=5)),
    "aud_list_with_int": raw_token(HDR, claims(aud=[AUD, 5])),
    "iss_missing": raw_token(HDR, claims(iss=...)),
    "iss_wrong": raw_token(HDR, claims(iss="evil")),
    "iss_int": raw_token(HDR, claims(iss=5)),
    "iss_and_aud_wrong": raw_token(HDR, claims(iss="evil", aud="nope")),
    "jti_null": raw_token(HDR, claims(jti=None)),
    "jti_int": raw_token(HDR, claims(jti=5)),
    "alg_hs256": raw_token({"alg": "HS256", "typ": "JWT"}, claims()),
    "alg_none_value": raw_token({"alg": None}, claims()),
    "alg_missing": raw_token({"typ": "JWT"}, claims()),
    "alg_empty": raw_token({"alg": ""}, claims()),
    "kid_int": raw_token({"alg": "RS256", "kid": 5}, claims()),
    "crit_unsupported": raw_token({"alg": "RS256", "crit": ["exp"], "exp": 1}, claims()),
    "crit_empty": raw_token({"alg": "RS256", "crit": []}, claims()),
    "b64_false_no_crit": raw_token({"alg": "RS256", "b64": False}, b""),
    "b64_false_payload": raw_token({"alg": "RS256", "b64": False, "crit": ["b64"]}, claims()),
    "bad_signature": f"{h}.{p}.{b64url(b'0' * 256)}",
    "tampered_payload": f"{h}.{b64url(json.dumps(claims(sub='admin'), separators=(',', ':')).encode())}.{s}",
    "payload_list": raw_token(HDR, [1, 2]),
    "payload_not_json": raw_token(HDR, b"not json"),
    "payload_trailing": raw_token(HDR, json.dumps(claims()).encode() + b" x"),
    "payload_nan_exp": raw_token(HDR, b'{"sub":"u","iss":"' + ISS.encode() + b'","aud":"' + AUD.encode()
                                 + b'","iat":1700000000,"exp":NaN}'),
    "payload_inf_exp": raw_token(HDR, b'{"sub":"u","iss":"' + ISS.encode() + b'","aud":"' + AUD.encode()
                                 + b'","iat":1700000000,"exp":Infinity}'),
    "header_list": raw_token([1], claims()),
    "header_not_json": f"{b64url(b'xx')}.{p}.{s}",
    "one_segment": "abc",
    "two_segments": "abc.def",
    "four_segments": f"{good}.x",
    "bad_b64_chars": f"{h}.{p}.!!!!",
    "excess_padding": f"{h}.{p}.{s}===",
    "padding_on_aligned_segment": f"{h}==.{p}.{s}",
    "empty": "",
}
decoded = {name: {"token": token, **decode(token)} for name, token in decode_cases.items()}

hkdf_key = HKDF(algorithm=hashes.SHA256(), length=32, salt=None,
                info=b"identity-center/federation-code/v1").derive(priv_pem)
envelopes = []
for token, user_id, nonce in [
    ("eyJhbGciOiJSUzI1NiJ9.e30.sig", "user-1", bytes(range(12))),
    ("t\u00f6ken", "\u7528\u6237-2", b"\xff" * 12),
    ("", "", b"\x00" * 12),
]:
    sealed = AESGCM(hkdf_key).encrypt(nonce, token.encode(), user_id.encode())
    envelopes.append({"token": token, "user_id": user_id, "nonce_hex": nonce.hex(),
                      "envelope": base64.urlsafe_b64encode(nonce + sealed).decode("ascii")})

b64_cases = ["", "QQ", "QQ=", "QQ==", "QR==", "QQ==QQ==", "=QQ=", "Q===", "QUJD", "QUJD====", "QU=D",
             "QUJD\n", " QUJD", "QQ==\n", "QUI=", "QUJ=", "Q", "QUJDRA", "QUJDRA==", "QUJDRB==", "-_-_",
             "+/+/", "QUJ\u00e9"]
b64 = {}
for case in b64_cases:
    try:
        b64[case] = base64.b64decode(case, altchars=b"-_", validate=True).hex()
    except (ValueError, TypeError):
        b64[case] = None

print(json.dumps({
    "private_pem": priv_pem.decode(),
    "public_pem": pub_pem.decode(),
    "fingerprint": hashlib.sha256(pub_pem).hexdigest(),
    "issuer": ISS,
    "audience": AUD,
    "issued": issued_cases,
    "decode": decoded,
    "hkdf_key_hex": hkdf_key.hex(),
    "envelopes": envelopes,
    "b64decode": b64,
}, indent=1, ensure_ascii=True))

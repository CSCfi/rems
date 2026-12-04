

# Running the Python event listener in a virtual environment

This example listener validates DPoP-authenticated `PUT /events` requests. It
binds to `127.0.0.1:9000` and uses the REMS test realm as its default OIDC
discovery endpoint. Start REMS and make sure that endpoint is reachable before
starting the listener; it fetches the discovery document on startup.

## Set up the environment

From the repository root, create and activate a virtual environment, then
install the listener's dependencies:

```sh
python3 -m venv .venv
source .venv/bin/activate
python -m pip install --upgrade pip
python -m pip install "PyJWT[crypto]" requests Flask
```

Save the Python example below as `python-event-listener.py` in the repository
root, then run it from the activated environment:

```sh
python python-event-listener.py
```

The listener is available at `http://127.0.0.1:9000/events`. It only accepts
valid DPoP-authenticated requests; other requests receive `401`.

The defaults can be overridden before starting the listener:

```sh
export OIDC_DISCOVERY_URL=http://localhost:8080/realms/rems-test/.well-known/openid-configuration
export OIDC_ISSUER=http://localhost:8080/realms/rems-test
export EXPECTED_AUDIENCE=rems-api
```

`OIDC_ISSUER` defaults to the issuer in the discovery document, and
`EXPECTED_AUDIENCE` defaults to `rems-api`. The example prints request headers,
including authentication headers, so use it only in a local test environment
and do not share its output.

Stop the listener with `Ctrl+C`. To leave the virtual environment, run
`deactivate`.

## Listener source

Copy this code block into `python-event-listener.py` as described above.

```python
import base64
import hashlib
import hmac
import json
import os
import threading
import time
from urllib.parse import urlsplit, urlunsplit

import jwt
import requests
from flask import Flask, jsonify, request

DISCOVERY_URL = os.getenv(
    "OIDC_DISCOVERY_URL",
    "http://localhost:8080/realms/rems-test/.well-known/openid-configuration",
)
EXPECTED_AUDIENCE = os.getenv("EXPECTED_AUDIENCE", "rems-api")
MAX_PROOF_AGE_SECONDS = 300

discovery_response = requests.get(DISCOVERY_URL, timeout=5)
discovery_response.raise_for_status()
discovery = discovery_response.json()
ISSUER = os.getenv("OIDC_ISSUER", discovery["issuer"])
jwks_client = jwt.PyJWKClient(discovery["jwks_uri"])

app = Flask(__name__)
_seen_jtis = {}
_seen_lock = threading.Lock()


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def thumbprint(jwk):
    public_jwk = {
        "crv": jwk["crv"],
        "kty": jwk["kty"],
        "x": jwk["x"],
        "y": jwk["y"],
    }
    canonical = json.dumps(public_jwk, sort_keys=True, separators=(",", ":"))
    return b64url(hashlib.sha256(canonical.encode("ascii")).digest())


def expected_htu():
    parts = urlsplit(request.url)
    return urlunsplit((parts.scheme, parts.netloc, parts.path or "/", "", ""))


def maybe_corrupt_signature(proof):
    if os.getenv("TAMPER_PROOF") != "1":
        return proof

    parts = proof.split(".")
    if len(parts) != 3 or not parts[2]:
        return proof
    first = "B" if parts[2][0] == "A" else "A"
    parts[2] = first + parts[2][1:]
    return ".".join(parts)


def remember_jti(jti, now):
    with _seen_lock:
        expired = [
            key for key, timestamp in _seen_jtis.items()
            if now - timestamp > 2 * MAX_PROOF_AGE_SECONDS
        ]
        for key in expired:
            del _seen_jtis[key]

        if jti in _seen_jtis:
            return False
        _seen_jtis[jti] = now
        return True


def validate_request():
    authorization = request.headers.get("Authorization", "")
    scheme, _, access_token = authorization.partition(" ")
    if scheme != "DPoP" or not access_token:
        raise ValueError("Missing DPoP access token")

    proof = request.headers.get("DPoP")
    if not proof:
        raise ValueError("Missing DPoP proof")
    proof = maybe_corrupt_signature(proof)

    header = jwt.get_unverified_header(proof)
    if header.get("typ", "").lower() != "dpop+jwt" or header.get("alg") != "ES256":
        raise ValueError("Unexpected DPoP proof header")

    jwk = header.get("jwk")
    if (
        not isinstance(jwk, dict)
        or jwk.get("kty") != "EC"
        or jwk.get("crv") != "P-256"
        or "d" in jwk
    ):
        raise ValueError("Invalid proof public key")

    proof_key = jwt.algorithms.ECAlgorithm.from_jwk(json.dumps(jwk))
    claims = jwt.decode(
        proof,
        proof_key,
        algorithms=["ES256"],
        options={
            "verify_aud": False,
            "verify_exp": False,
            "verify_iat": False,
        },
    )
    # print("Access-token aud:", claims.get("aud"))

    now = time.time()
    issued_at = claims.get("iat")
    if (
        isinstance(issued_at, bool)
        or not isinstance(issued_at, (int, float))
        or abs(now - issued_at) > MAX_PROOF_AGE_SECONDS
    ):
        raise ValueError("Stale DPoP proof")

    if claims.get("htm") != request.method.upper():
        raise ValueError("DPoP method mismatch")
    if claims.get("htu") != expected_htu():
        raise ValueError("DPoP URL mismatch")

    expected_ath = b64url(hashlib.sha256(access_token.encode("ascii")).digest())
    if not hmac.compare_digest(str(claims.get("ath", "")), expected_ath):
        raise ValueError("DPoP access-token hash mismatch")

    token_key = jwks_client.get_signing_key_from_jwt(access_token).key
    token_claims = jwt.decode(
        access_token,
        token_key,
        algorithms=["RS256"],
        issuer=ISSUER,
        audience=EXPECTED_AUDIENCE,
    )

    if token_claims.get("cnf", {}).get("jkt") != thumbprint(jwk):
        raise ValueError("Access token is not bound to the proof key")

    jti = claims.get("jti")
    if not isinstance(jti, str) or not jti:
        raise ValueError("Missing DPoP jti")
    if not remember_jti(jti, now):
        raise ValueError("Replayed DPoP proof")


@app.put("/events")
def events():
    try:
        validate_request()
    # except (jwt.PyJWTError, requests.RequestException, KeyError, TypeError, ValueError) as exc:
    #     app.logger.warning("Rejected DPoP request: %s: %s", type(exc).__name__, exc)
    #     return jsonify(error="invalid DPoP request"), 401
    except (jwt.PyJWTError, requests.RequestException, KeyError, TypeError, ValueError):
        return jsonify(error="invalid DPoP request"), 401

    safe_headers = {
        name: (
             value
        )
        for name, value in request.headers.items()
    }

    print(
        "Validated HTTP request:",
        json.dumps(
            {
                "method": request.method,
                "url": request.path,
                "headers": safe_headers,
                "body": request.get_json(silent=True),
                "response_status": 200,
            },
            indent=2,
            ensure_ascii=False,
        ),
        flush=True,
    )
    return "", 200


if __name__ == "__main__":
    app.run(host="127.0.0.1", port=9000)
```
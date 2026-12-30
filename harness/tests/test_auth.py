"""Step 24: the harness's OAuth2 client-credentials auth (harness/auth.py)."""

import httpx
import pytest

from harness.auth import ClientCredentials

TOKEN_URL = "http://keycloak/realms/ledger/protocol/openid-connect/token"


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def keycloak_and_ledger(reject_tokens=()):
    """Keycloak issues tok-1, tok-2, ... (5 min each); the ledger accepts any token not in reject_tokens."""
    calls = {"token": [], "api": []}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/token"):
            form = dict(x.split("=") for x in request.content.decode().split("&"))
            calls["token"].append(form)
            return httpx.Response(200, json={"access_token": f"tok-{len(calls['token'])}", "expires_in": 300})
        token = request.headers["Authorization"].removeprefix("Bearer ")
        calls["api"].append(token)
        return httpx.Response(401 if token in reject_tokens else 200, json={})

    return httpx.MockTransport(handler), calls


def client(transport, clock):
    auth = ClientCredentials(TOKEN_URL, "harness", "s3cret", refresh_margin_s=30, clock=clock)
    return httpx.Client(base_url="http://ledger", transport=transport, auth=auth), auth


def test_fetches_one_token_with_client_credentials_and_reuses_it():
    transport, calls = keycloak_and_ledger()
    c, auth = client(transport, FakeClock())
    for _ in range(5):
        assert c.get("/accounts/1").status_code == 200

    assert calls["token"] == [{"grant_type": "client_credentials", "client_id": "harness", "client_secret": "s3cret"}]
    assert calls["api"] == ["tok-1"] * 5


def test_gets_a_new_token_shortly_before_the_old_one_expires():
    transport, calls = keycloak_and_ledger()
    clock = FakeClock()
    c, auth = client(transport, clock)
    c.get("/a")
    clock.now += 269          # 31 s left: still fresh
    c.get("/a")
    clock.now += 2            # 29 s left: inside the 30 s margin
    c.get("/a")
    assert calls["api"] == ["tok-1", "tok-1", "tok-2"]


def test_a_401_gets_one_retry_with_a_new_token():
    transport, calls = keycloak_and_ledger(reject_tokens={"tok-1"})
    c, auth = client(transport, FakeClock())
    assert c.get("/a").status_code == 200
    assert calls["api"] == ["tok-1", "tok-2"]


def test_a_401_with_the_new_token_too_is_returned_not_retried_forever():
    transport, calls = keycloak_and_ledger(reject_tokens={"tok-1", "tok-2"})
    c, auth = client(transport, FakeClock())
    assert c.get("/a").status_code == 401
    assert calls["api"] == ["tok-1", "tok-2"]


def test_a_refused_token_request_raises():
    transport = httpx.MockTransport(lambda r: httpx.Response(401, json={"error": "unauthorized_client"}))
    c, auth = client(transport, FakeClock())
    with pytest.raises(httpx.HTTPStatusError, match="token request failed: 401"):
        c.get("/a")

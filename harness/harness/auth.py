"""OAuth2 client-credentials auth for every request to the ledger (Step 24).

`ClientCredentials` is an httpx.Auth: attach it to a client and each request
gets `Authorization: Bearer <token>`. The token is fetched from Keycloak on
first use and fetched again shortly before it expires (tokens live 5 minutes,
a campaign runs for hours). If the ledger still answers 401, the token is
discarded and the request is sent once more with a new one.

Works with both httpx.Client and httpx.AsyncClient, because the token request
is yielded through httpx's auth flow rather than sent directly.
"""

from __future__ import annotations

import time
from typing import Callable, Generator

import httpx

from . import config


class ClientCredentials(httpx.Auth):
    requires_response_body = True   # the token response must be readable inside the flow

    def __init__(self, token_url: str = config.TOKEN_URL, client_id: str = config.CLIENT_ID,
                 client_secret: str = config.CLIENT_SECRET, refresh_margin_s: float = 30,
                 clock: Callable[[], float] = time.monotonic):
        self.token_url, self.client_id, self.client_secret = token_url, client_id, client_secret
        self.refresh_margin_s = refresh_margin_s
        self.clock = clock
        self.token: str | None = None
        self.expires_at = 0.0
        self.fetches = 0            # how many tokens were requested (for tests and curiosity)

    def _token_request(self) -> httpx.Request:
        return httpx.Request("POST", self.token_url, data={
            "grant_type": "client_credentials", "client_id": self.client_id, "client_secret": self.client_secret})

    def _store(self, response: httpx.Response) -> None:
        if response.status_code != 200:
            raise httpx.HTTPStatusError(
                f"token request failed: {response.status_code} {response.text[:200]}",
                request=response.request, response=response)
        body = response.json()
        self.token = body["access_token"]
        self.expires_at = self.clock() + float(body.get("expires_in", 60))
        self.fetches += 1

    def _fresh(self) -> bool:
        return self.token is not None and self.clock() < self.expires_at - self.refresh_margin_s

    def auth_flow(self, request: httpx.Request) -> Generator[httpx.Request, httpx.Response, None]:
        if not self._fresh():
            self._store((yield self._token_request()))
        request.headers["Authorization"] = f"Bearer {self.token}"
        response = yield request
        if response.status_code == 401:
            # Revoked, or Keycloak was recreated with new keys: one retry with a new token.
            self._store((yield self._token_request()))
            request.headers["Authorization"] = f"Bearer {self.token}"
            yield request

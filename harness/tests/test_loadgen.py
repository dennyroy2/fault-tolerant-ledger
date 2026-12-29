"""Step 14: client behaviour of the load generator, against a fake ledger."""

import asyncio
import itertools
import json

import httpx

from harness.loadgen import LoadConfig, run_load


def fake_ledger(fail_first_attempts: int = 0):
    """A fake /payments endpoint. Each request ID times out `fail_first_attempts` times, then gets 201."""
    attempts: dict[str, int] = {}
    seen: list[dict] = []
    ids = itertools.count(1)

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        body["_client_id"] = request.headers.get("X-Client-Id")  # recorded for the tests, not sent
        seen.append(body)
        n = attempts[body["requestId"]] = attempts.get(body["requestId"], 0) + 1
        if n <= fail_first_attempts:
            raise httpx.ReadTimeout("simulated timeout", request=request)
        return httpx.Response(201, json={"id": next(ids)})

    return httpx.MockTransport(handler), seen


def run(cfg, transport, tmp_path):
    log = tmp_path / "acks.jsonl"
    stats = asyncio.run(run_load(cfg, [1, 2, 3], log, base_url="http://fake", transport=transport))
    return stats, [json.loads(line) for line in log.read_text().splitlines()]


def test_every_201_is_logged_as_an_ack(tmp_path):
    transport, seen = fake_ledger()
    stats, records = run(LoadConfig(concurrency=4, duration_s=0.2, duplicate_rate=0, seed=7), transport, tmp_path)

    assert stats.acked == len(records) == len(seen) > 0
    assert all(r["status"] == 201 and r["payment_id"] for r in records)
    assert all(r["from"] != r["to"] for r in records)


def test_timeouts_are_retried_with_the_same_request_id(tmp_path):
    transport, seen = fake_ledger(fail_first_attempts=2)
    stats, records = run(LoadConfig(concurrency=2, duration_s=0.1, duplicate_rate=0, seed=7), transport, tmp_path)

    assert stats.timeouts == 2 * stats.requests
    assert all(r["attempt"] == 3 for r in records)
    # Each logical request hit the server 3 times, always with the same ID.
    per_id = {}
    for body in seen:
        per_id.setdefault(body["requestId"], []).append(body)
    assert all(len(bodies) == 3 and all(b == bodies[0] for b in bodies) for bodies in per_id.values())


def test_duplicate_sends_use_one_request_id_twice(tmp_path):
    transport, seen = fake_ledger()
    stats, records = run(LoadConfig(concurrency=1, duration_s=0.1, duplicate_rate=1.0, seed=7), transport, tmp_path)

    assert stats.duplicate_sends == stats.requests > 0
    dup_ids = [r["request_id"] for r in records if r["kind"] == "duplicate"]
    assert len(dup_ids) == 2 * stats.requests
    assert all(dup_ids.count(i) == 2 for i in dup_ids)


def test_same_seed_generates_the_same_payments(tmp_path):
    def first_payments(seed):
        transport, seen = fake_ledger()
        run(LoadConfig(concurrency=1, duration_s=0.05, duplicate_rate=0, seed=seed), transport, tmp_path)
        return seen[:5]

    assert first_payments(3) == first_payments(3)
    assert first_payments(3) != first_payments(4)


def test_every_request_carries_its_clients_id(tmp_path):
    # Step 19: idempotency keys are scoped per client (X-Client-Id), so retries
    # and duplicate sends must come from the same client id as the original.
    transport, seen = fake_ledger(fail_first_attempts=1)
    run(LoadConfig(concurrency=3, duration_s=0.1, duplicate_rate=0.5, seed=7), transport, tmp_path)

    by_request = {}
    for body in seen:
        by_request.setdefault(body["requestId"], set()).add(body["_client_id"])
    assert all(len(ids) == 1 and None not in ids for ids in by_request.values())
    # requestId "s7-c<n>-<seq>" comes from client n, header "harness-c<n>".
    assert all(ids == {"harness-" + rid.split("-")[1]} for rid, ids in by_request.items())

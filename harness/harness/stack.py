"""Controlling the Docker Compose stack: kill, start, health, and reset between runs."""

from __future__ import annotations

import asyncio
import subprocess
import time

import httpx
import psycopg
from confluent_kafka.admin import AdminClient, NewTopic

from . import config

APP_SERVICES = (config.LEDGER_SERVICE, config.NOTIFICATION_SERVICE)
HEALTH_URLS = {config.LEDGER_SERVICE: config.LEDGER_URL, config.NOTIFICATION_SERVICE: config.NOTIFICATION_URL}


def _compose_args(*args: str) -> list[str]:
    return ["docker", "compose", "-f", str(config.COMPOSE_FILE), "--profile", "apps", *args]


def compose(*args: str, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(_compose_args(*args), check=check, capture_output=True, text=True)


async def acompose(*args: str) -> int:
    proc = await asyncio.create_subprocess_exec(*_compose_args(*args), stdout=asyncio.subprocess.DEVNULL,
                                                stderr=asyncio.subprocess.DEVNULL)
    return await proc.wait()


async def kill(service: str) -> None:
    """SIGKILL: no shutdown hooks, no flushing. The process just stops, like a power cut."""
    await acompose("kill", "-s", "SIGKILL", service)


async def start(service: str) -> None:
    await acompose("start", service)


def wait_healthy(services=APP_SERVICES, timeout_s: float = 120) -> None:
    deadline = time.monotonic() + timeout_s
    for service in services:
        url = HEALTH_URLS[service] + "/actuator/health"
        while True:
            try:
                if httpx.get(url, timeout=2).status_code == 200:
                    break
            except httpx.HTTPError:
                pass
            if time.monotonic() > deadline:
                raise TimeoutError(f"{service} not healthy after {timeout_s}s")
            time.sleep(0.25)


def ensure_running(services=APP_SERVICES) -> None:
    """After a run, bring back anything the injector left dead."""
    for service in services:
        compose("start", service)
    wait_healthy(services)


def build() -> None:
    compose("build", *APP_SERVICES)


def reset() -> None:
    """Return the stack to an empty, healthy state so runs don't affect each other.

    Stops the services cleanly, empties every table, deletes the topic and the
    notification consumer group's offsets, recreates the topic, restarts.
    """
    compose("up", "-d", "postgres", "kafka", "keycloak", "--wait")
    compose("stop", *APP_SERVICES)
    with psycopg.connect(config.PG_DSN, autocommit=True) as conn:
        if conn.execute("SELECT to_regclass('public.payments')").fetchone()[0]:
            conn.execute("TRUNCATE idempotency_keys, ledger_entries, payments, accounts RESTART IDENTITY CASCADE")
        if conn.execute("SELECT to_regclass('public.outbox')").fetchone()[0]:   # Step 20+
            conn.execute("TRUNCATE outbox RESTART IDENTITY")
        if conn.execute("SELECT to_regclass('public.audit_log')").fetchone()[0]:   # Step 27+
            # Append-only: the trigger refuses TRUNCATE, so switch it off for
            # the reset (as table owner). Each run starts a fresh chain.
            with conn.transaction():
                conn.execute("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_truncate")
                conn.execute("TRUNCATE audit_log")
                conn.execute("ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_truncate")
        if conn.execute("SELECT to_regclass('notification.notifications')").fetchone()[0]:
            conn.execute("TRUNCATE notification.notifications RESTART IDENTITY")
        if conn.execute("SELECT to_regclass('notification.processed_events')").fetchone()[0]:   # Step 21+
            conn.execute("TRUNCATE notification.processed_events")
    _reset_kafka()
    compose("up", "-d", *APP_SERVICES)
    wait_healthy()


def _reset_kafka() -> None:
    admin = AdminClient({"bootstrap.servers": config.KAFKA_BOOTSTRAP})
    topic = config.PAYMENT_TOPIC
    if topic in admin.list_topics(timeout=10).topics:
        for f in admin.delete_topics([topic]).values():
            f.result()
    try:
        for f in admin.delete_consumer_groups([config.NOTIFICATION_GROUP]).values():
            f.result()
    except Exception:  # group doesn't exist yet: nothing to delete
        pass
    # Topic deletion is asynchronous; creating it again too early fails.
    deadline = time.monotonic() + 30
    while True:
        try:
            for f in admin.create_topics([NewTopic(topic, config.PAYMENT_TOPIC_PARTITIONS, 1)]).values():
                f.result()
            return
        except Exception:
            if time.monotonic() > deadline:
                raise
            time.sleep(0.5)

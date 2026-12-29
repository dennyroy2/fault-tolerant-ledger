"""Reading the payment-completed topic and the notification consumer's lag."""

from __future__ import annotations

import json
import time
import uuid

from confluent_kafka import OFFSET_BEGINNING, Consumer, TopicPartition

from . import config
from .checker import Event


def _consumer(group_id: str) -> Consumer:
    return Consumer({
        "bootstrap.servers": config.KAFKA_BOOTSTRAP,
        "group.id": group_id,
        "enable.auto.commit": False,
        "auto.offset.reset": "earliest",
    })


def _partitions(consumer: Consumer, topic: str) -> list[int]:
    md = consumer.list_topics(topic, timeout=10)
    t = md.topics.get(topic)
    if t is None or t.error is not None:
        return []
    return sorted(t.partitions)


def read_all_events(topic: str = config.PAYMENT_TOPIC, timeout_s: float = 30) -> tuple[list[Event], int]:
    """Read every message currently in the topic. Returns (events, malformed_count).

    Uses a throwaway consumer group and explicit partition assignment, so it
    never joins or disturbs the notification service's group.
    """
    consumer = _consumer(f"harness-reader-{uuid.uuid4()}")
    try:
        parts = _partitions(consumer, topic)
        ends = {p: consumer.get_watermark_offsets(TopicPartition(topic, p), timeout=10)[1] for p in parts}
        todo = {p for p, end in ends.items() if end > 0}
        consumer.assign([TopicPartition(topic, p, OFFSET_BEGINNING) for p in parts])
        events, malformed = [], 0
        deadline = time.monotonic() + timeout_s
        while todo and time.monotonic() < deadline:
            msg = consumer.poll(0.5)
            if msg is None or msg.error():
                continue
            try:
                body = json.loads(msg.value())
                events.append(Event(str(body["eventId"]), int(body["paymentId"])))
            except (ValueError, KeyError, TypeError):
                malformed += 1
            if msg.offset() + 1 >= ends[msg.partition()]:
                todo.discard(msg.partition())
        if todo:
            raise TimeoutError(f"could not read partitions {sorted(todo)} of {topic} to the end")
        return events, malformed
    finally:
        consumer.close()


def consumer_lag(group: str = config.NOTIFICATION_GROUP, topic: str = config.PAYMENT_TOPIC) -> int:
    """Messages in the topic that the group hasn't committed yet (0 = caught up).

    Only reads the group's committed offsets; it doesn't join the group.
    """
    consumer = _consumer(group)
    try:
        parts = [TopicPartition(topic, p) for p in _partitions(consumer, topic)]
        if not parts:
            return 0
        committed = consumer.committed(parts, timeout=10)
        lag = 0
        for tp in committed:
            low, high = consumer.get_watermark_offsets(TopicPartition(topic, tp.partition), timeout=10)
            pos = tp.offset if tp.offset >= 0 else low
            lag += max(0, high - pos)
        return lag
    finally:
        consumer.close()

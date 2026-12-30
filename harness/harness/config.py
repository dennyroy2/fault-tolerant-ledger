"""Connection settings. Defaults match docker-compose.yml; override with env vars."""

import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
COMPOSE_FILE = REPO_ROOT / "docker-compose.yml"

PG_DSN = os.environ.get("HARNESS_PG_DSN", "postgresql://ledger:ledger@localhost:5432/ledger")
KAFKA_BOOTSTRAP = os.environ.get("HARNESS_KAFKA", "localhost:9092")
LEDGER_URL = os.environ.get("HARNESS_LEDGER_URL", "http://localhost:8080")
NOTIFICATION_URL = os.environ.get("HARNESS_NOTIFICATION_URL", "http://localhost:8081")

PAYMENT_TOPIC = "payment-completed"
PAYMENT_TOPIC_PARTITIONS = 3
NOTIFICATION_GROUP = "notification-service"

LEDGER_SERVICE = "ledger-service"
NOTIFICATION_SERVICE = "notification-service"

# Step 24: the ledger requires an OAuth2 access token. The harness gets one
# from Keycloak with the client-credentials flow, as the "harness" client.
# The default secret is the dev-only one in keycloak/ledger-realm.json.
TOKEN_URL = os.environ.get("HARNESS_TOKEN_URL", "http://localhost:8180/realms/ledger/protocol/openid-connect/token")
CLIENT_ID = os.environ.get("HARNESS_CLIENT_ID", "harness")
CLIENT_SECRET = os.environ.get("HARNESS_CLIENT_SECRET", "harness-dev-secret")

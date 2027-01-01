"""Locust load scenarios for the FinTech public API (Role 4, V2.3).

Four phases against the API gateway (default public prefix ``/api/v1``):
- Normal:   20 RPS
- High:    100 RPS
- Overload: 300 RPS
- Recovery: 20 RPS

Every virtual user sends ~1 request/second. Each logical request gets a fresh
``Idempotency-Key``; a retry of the same logical request reuses that key.
Amounts follow the V2.3 ratio distribution (most well below 30% of the sender
balance, a small share near/above the R5 near-drain threshold).

Run through the gateway (single process, with the app profile and ML serving ready):

    APP_GATEWAY_RATE_LIMIT_ENABLED=false \
    locust -f ml/load-tests/locustfile.py --headless --host http://localhost:8080

The ``APP_GATEWAY_RATE_LIMIT_ENABLED=false`` is required for the setup phase
(registering/login the sender pool). For a direct compose run without the
gateway set ``LOAD_TEST_API_PREFIX=""``, ``LOAD_TEST_BASE_URL`` and
``LOAD_TEST_AUTH_URL`` as documented in ``ml/load-tests/README.md``.
"""
from __future__ import annotations

import hashlib
import os
import queue
import random
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import requests
from locust import HttpUser, LoadTestShape, constant_pacing, events, task

API_URL = os.getenv("LOAD_TEST_BASE_URL", "http://localhost:8080").rstrip("/")
AUTH_URL = os.getenv("LOAD_TEST_AUTH_URL", API_URL).rstrip("/")
API_PREFIX = os.getenv("LOAD_TEST_API_PREFIX", "/api/v1").rstrip("/")
if API_PREFIX and not API_PREFIX.startswith("/"):
    API_PREFIX = "/" + API_PREFIX
PASSWORD = os.getenv("LOAD_TEST_PASSWORD", "LoadTestPass123!")
SENDER_COUNT = int(os.getenv("LOAD_TEST_SENDERS", "350"))
RECEIVER_COUNT = int(os.getenv("LOAD_TEST_RECEIVERS", "10"))
SETUP_WORKERS = max(1, int(os.getenv("LOAD_TEST_SETUP_WORKERS", "6")))
RUN_ID = os.getenv("LOAD_TEST_RUN_ID", uuid.uuid4().hex[:8])
PHASE_SECONDS = int(os.getenv("LOAD_TEST_PHASE_SECONDS", "120"))
HTTP_TIMEOUT = float(os.getenv("LOAD_TEST_HTTP_TIMEOUT", "30"))

# Send ratio distribution (V2.3 near-drain validation):
# 90% well below 30%, 8% near threshold, 2% at/above 0.95 R5 threshold.
RATIO_BELOW_30 = float(os.getenv("LOAD_TEST_RATIO_BELOW_30", "0.90"))
RATIO_MID = float(os.getenv("LOAD_TEST_RATIO_MID", "0.08"))

SENDERS: "queue.Queue[dict]" = queue.Queue()
RECEIVERS: list[dict] = []
_SETUP_ERROR: str | None = None


def _api_path(path: str) -> str:
    return f"{API_PREFIX}{path}"


def _api_url(base: str, path: str) -> str:
    return f"{base}{_api_path(path)}"


def _headers(token: str, idempotency_key: str | None = None) -> dict[str, str]:
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    if idempotency_key:
        headers["Idempotency-Key"] = idempotency_key
    return headers


def _phone_number(prefix: str, index: int) -> str:
    # Unique per run id + pool prefix + index; avoids phone/email collisions between
    # receiver and sender pools and across runs whose RUN_ID shares a common prefix.
    digest = hashlib.sha1(f"{RUN_ID}:{prefix}".encode()).hexdigest()[:8]
    base = int(digest, 16) % 1_000_000_000
    return f"+2126{base:09d}{index:03d}"


def _register_and_login(session: requests.Session, prefix: str, index: int) -> dict:
    username = f"{prefix}_{RUN_ID}_{index}"
    email = f"{username}@load.test"
    phone = _phone_number(prefix, index)
    payload = {
        "email": email,
        "username": username,
        "phone": phone,
        "password": PASSWORD,
        "accountKind": "PERSONAL",
        "displayName": username,
    }
    response = session.post(
        _api_url(AUTH_URL, "/auth/register"), json=payload, timeout=HTTP_TIMEOUT
    )
    if response.status_code not in (201, 409):
        raise RuntimeError(
            f"register {username} -> HTTP {response.status_code}: {response.text[:200]}"
        )
    login = session.post(
        _api_url(AUTH_URL, "/auth/login"),
        json={"identifier": username, "password": PASSWORD},
        timeout=HTTP_TIMEOUT,
    )
    if login.status_code != 200:
        raise RuntimeError(
            f"login {username} -> HTTP {login.status_code} "
            f"(register was HTTP {response.status_code}): {login.text[:200]}"
        )
    data = login.json()
    return {
        "username": username,
        "token": data["accessToken"],
        "user_id": data["userId"],
        "balance": 0.0,
    }


def _wait_for_wallet(session: requests.Session, user: dict) -> float:
    for _ in range(60):
        response = session.get(
            _api_url(API_URL, "/wallet"),
            headers=_headers(user["token"]),
            timeout=HTTP_TIMEOUT,
        )
        if response.status_code == 200:
            balance = float(response.json().get("availableBalance", 0.0))
            if balance > 0:
                return balance
        time.sleep(1.0)
    raise RuntimeError(f"wallet for {user['username']} not funded within 60s")


def _provision_one(prefix: str, index: int) -> dict:
    last_exc: Exception | None = None
    for attempt in range(3):
        session = requests.Session()
        try:
            user = _register_and_login(session, prefix, index)
            user["balance"] = _wait_for_wallet(session, user)
            return user
        except requests.RequestException as exc:
            last_exc = exc
            time.sleep(2.0 * (attempt + 1))
        except RuntimeError as exc:
            last_exc = exc
            # Retry only transient server errors; 4xx/auth failures need fixing first.
            if "HTTP 5" not in str(exc):
                raise
            time.sleep(2.0 * (attempt + 1))
        finally:
            session.close()
    raise last_exc if last_exc is not None else RuntimeError("provisioning failed")


@events.init.add_listener
def setup_user_pool(environment, **kwargs) -> None:
    """Provision the account pool once, before the four-phase shape clock starts."""
    global _SETUP_ERROR
    try:
        if RECEIVER_COUNT < 1:
            raise RuntimeError("LOAD_TEST_RECEIVERS must be >= 1")
        with ThreadPoolExecutor(max_workers=SETUP_WORKERS) as pool:
            futures = [
                pool.submit(_provision_one, "load_recv", i) for i in range(RECEIVER_COUNT)
            ]
            receivers = [future.result() for future in futures]
        RECEIVERS[:] = receivers

        with ThreadPoolExecutor(max_workers=SETUP_WORKERS) as pool:
            futures = [
                pool.submit(_provision_one, "load_send", i) for i in range(SENDER_COUNT)
            ]
            for i, future in enumerate(futures):
                sender = future.result()
                sender["receiver_id"] = receivers[i % len(receivers)]["user_id"]
                SENDERS.put(sender)
                if (i + 1) % 50 == 0:
                    print(f"[load-test] provisioned {i + 1}/{SENDER_COUNT} senders", flush=True)
        print(
            f"[load-test] pool ready: {SENDER_COUNT} senders, "
            f"{RECEIVER_COUNT} receivers (setup workers={SETUP_WORKERS})",
            flush=True,
        )
    except Exception as exc:  # noqa: BLE001
        _SETUP_ERROR = str(exc)
        print(f"[load-test] SETUP FAILED: {exc}", flush=True)
        raise


def _pick_ratio() -> float:
    draw = random.random()
    if draw < RATIO_BELOW_30:
        return random.uniform(0.001, 0.05)
    if draw < RATIO_BELOW_30 + RATIO_MID:
        return random.uniform(0.80, 0.94)
    return random.uniform(0.95, 0.99)


class PlatformUser(HttpUser):
    """Customer traffic against the public API: transfers + occasional payment requests."""

    host = API_URL
    wait_time = constant_pacing(1.0)

    def on_start(self) -> None:
        if _SETUP_ERROR:
            self.environment.runner.quit()
            return
        if SENDERS.empty():
            # More virtual users than senders: share a sender safely enough for a load test.
            self.sender = {}
        else:
            self.sender = SENDERS.get_nowait()
        self.sender_id = self.sender.get("user_id")
        self.receiver_id = self.sender.get("receiver_id")
        self.token = self.sender.get("token", "")
        self.balance = float(self.sender.get("balance", 0.0))
        self.gen = 0
        self.skipped_no_balance = 0

    def on_stop(self) -> None:
        if getattr(self, "sender", None) and self.sender and not SENDERS.full():
            self.sender["balance"] = self.balance
            SENDERS.put(self.sender)

    def _refresh_balance(self) -> None:
        response = self.client.get(
            _api_path("/wallet"), headers=_headers(self.token), name="/wallet"
        )
        if response.status_code == 200:
            self.balance = float(response.json().get("availableBalance", 0.0))

    def _post_idempotent(
        self,
        path: str,
        payload: dict | None,
        *,
        name: str,
        headers: dict[str, str],
        expected_conflict_codes: frozenset[str] = frozenset(),
    ) -> dict | None:
        key = str(uuid.uuid4())
        for attempt in range(2):
            started = time.perf_counter()
            try:
                with self.client.post(
                    path,
                    json=payload,
                    headers={**headers, "Idempotency-Key": key},
                    name=name,
                    catch_response=True,
                ) as response:
                    if response.status_code in (500, 502, 503, 504):
                        if attempt == 0:
                            response.failure(f"retryable HTTP {response.status_code}")
                            continue
                        response.failure(f"HTTP {response.status_code}")
                        return None
                    if response.status_code == 409 and expected_conflict_codes:
                        code = ""
                        try:
                            code = str(response.json().get("code", ""))
                        except Exception:  # noqa: BLE001
                            pass
                        if code in expected_conflict_codes:
                            # Expected business rule (e.g. one PENDING payment request per pair).
                            response.success()
                            return None
                    if response.status_code != 201:
                        response.failure(
                            f"HTTP {response.status_code}: {response.text[:160]}"
                        )
                        return None
                    response.success()
                    return response.json()
            except Exception as exc:  # noqa: BLE001
                if attempt == 0:
                    continue
                elapsed_ms = (time.perf_counter() - started) * 1000.0
                self.environment.events.request.fire(
                    request_type="POST",
                    name=name,
                    response_time=elapsed_ms,
                    response_length=0,
                    exception=exc,
                )
                return None
        return None

    @task(19)
    def transfer(self) -> None:
        if not self.token or not self.receiver_id:
            return
        if self.balance < 1.0:
            self._refresh_balance()
            if self.balance < 1.0:
                self.skipped_no_balance += 1
                if self.skipped_no_balance in (1, 10) or self.skipped_no_balance % 100 == 0:
                    print(
                        f"[load-test] low balance for {self.sender.get('username')}; "
                        f"skipped transfers={self.skipped_no_balance}",
                        flush=True,
                    )
                return
        ratio = _pick_ratio()
        amount = round(max(0.01, self.balance * ratio), 2)
        if amount > self.balance:
            amount = self.balance
        body = {
            "receiverId": self.receiver_id,
            "amount": amount,
            "type": "TRANSFER",
        }
        result = self._post_idempotent(
            _api_path("/transfers"),
            body,
            name="/transfers",
            headers=_headers(self.token),
        )
        if result:
            status = str(result.get("status", ""))
            if status in ("COMPLETED", "PENDING_REVIEW", "PROCESSING"):
                self.balance = max(0.0, self.balance - amount)
            self.gen += 1
            if self.gen % 25 == 0:
                self._refresh_balance()

    @task(1)
    def payment_request(self) -> None:
        if not self.token or not self.receiver_id:
            return
        amount = round(random.uniform(1.0, 500.0), 2)
        self._post_idempotent(
            _api_path("/payment-requests"),
            {"payerId": self.receiver_id, "amount": amount, "note": "load-test"},
            name="/payment-requests",
            headers=_headers(self.token),
            expected_conflict_codes=frozenset({"INVALID_STATE_TRANSITION"}),
        )


class FourPhaseShape(LoadTestShape):
    """Normal 20 RPS -> High 100 RPS -> Overload 300 RPS -> Recovery 20 RPS."""

    phases = [
        (20, PHASE_SECONDS),
        (100, PHASE_SECONDS),
        (300, PHASE_SECONDS),
        (20, PHASE_SECONDS),
    ]

    def tick(self):
        run_time = self.get_run_time()
        elapsed = 0.0
        for users, duration in self.phases:
            if run_time < elapsed + duration:
                return users, 10
            elapsed += duration
        return None

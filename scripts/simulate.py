#!/usr/bin/env python3
"""Load simulator for the ride-app HTTP API (Python stdlib only).

Creates actors through the eval hook, creates orders, flips them through the
order lifecycle (PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED) and has
riders ping their location every few seconds while they race for delivery offers.

Reports: double assignments (an order accepted by two riders), max active orders
per rider (must stay <= rider capacity), per-endpoint errors, and order latency.

Usage:
    python3 scripts/simulate.py [--base-url http://localhost:8080] \\
        [--riders 100 --orders 200 --restaurants 5 --customers 10 \\
        --rider-capacity 2 --ping-interval 5 --near 37.7749,-122.4194 \\
        --timeout 300]
"""

import argparse
import hashlib
import hmac
import json
import queue
from statistics import mean, quantiles
import sys
import threading
import time
import uuid
import urllib.error
import urllib.request
from collections import Counter, defaultdict

WEBHOOK_SECRET = "whsec_aiopen_r2_test"

DEFAULT_BASE_URL = "http://localhost:8080"


class ApiError(Exception):
    def __init__(self, endpoint, status, body):
        self.endpoint = endpoint
        self.status = status
        self.body = body
        super().__init__(f"{endpoint} -> HTTP {status}: {body[:200]}")


class Client:
    def __init__(self, base_url, timeout=10):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def _raw(self, method, path, body=None, token=None, idempotency_key=None):
        url = self.base_url + path
        data = None
        headers = {"Content-Type": "application/json"}
        if body is not None:
            data = json.dumps(body).encode("utf-8")
        if token:
            headers["Authorization"] = "Bearer " + token
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read()
                return resp.status, (json.loads(raw) if raw else None)
        except urllib.error.HTTPError as e:
            raw = e.read()
            try:
                parsed = json.loads(raw) if raw else None
            except ValueError:
                parsed = raw.decode("utf-8", "replace") if raw else None
            raise ApiError(path, e.code, parsed)

    def get(self, path, token=None):
        return self._raw("GET", path, token=token)

    def post(self, path, body, token=None, idempotency_key=None):
        return self._raw("POST", path, body=body, token=token, idempotency_key=idempotency_key)

    def webhook(self, path, body, signature):
        url = self.base_url + path
        data = json.dumps(body).encode("utf-8")
        headers = {"Content-Type": "application/json", "X-Signature": signature}
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read()
                return resp.status, (json.loads(raw) if raw else None)
        except urllib.error.HTTPError as e:
            raw = e.read()
            try:
                parsed = json.loads(raw) if raw else None
            except ValueError:
                parsed = raw.decode("utf-8", "replace") if raw else None
            raise ApiError(path, e.code, parsed)


def pay_order(client, order_id, amount=1500):
    """Mark an order paid via the signed payment webhook (required before ACCEPTED)."""
    body = {"id": "sim-pay-" + order_id, "type": "payment.succeeded",
            "data": {"order_id": order_id, "amount": amount}}
    raw = json.dumps(body).encode("utf-8")
    t = str(int(time.time()))
    sig = "t=" + t + ",v1=" + hmac.new(WEBHOOK_SECRET.encode("utf-8"),
                                      (t + ".").encode("utf-8") + raw,
                                      hashlib.sha256).hexdigest()
    try:
        status, _ = client.webhook("/api/payments/webhook", body, sig)
        return status
    except ApiError as e:
        return e.status


class Stats:
    """Thread-safe counters and observations collected during the run."""

    def __init__(self):
        self.lock = threading.Lock()
        self.errors = Counter()          # (endpoint, status) -> count
        self.exceptions = Counter()      # endpoint -> count
        self.created_orders = []         # (order_id, created_at)
        self.created_at = {}             # order_id -> created_at
        self.assigned = {}               # order_id -> rider_id
        self.double_assignments = 0
        self.rider_active = defaultdict(set)  # rider_id -> set of order_ids
        self.max_active = 0
        self.latencies = []              # (order_id, seconds)
        self.delivered = set()
        self.delivered_lock_done = threading.Event()  # set when count == expected

    def note_error(self, endpoint, status):
        with self.lock:
            self.errors[(endpoint, status)] += 1

    def note_exception(self, endpoint):
        with self.lock:
            self.exceptions[endpoint] += 1

    def note_created(self, order_id, at):
        with self.lock:
            self.created_orders.append((order_id, at))
            self.created_at[order_id] = at

    def note_assigned(self, order_id, rider_id):
        """Returns True if this was the first assignment for the order."""
        with self.lock:
            if order_id in self.assigned:
                self.double_assignments += 1
                return False
            self.assigned[order_id] = rider_id
            self.rider_active[rider_id].add(order_id)
            self.max_active = max(self.max_active, len(self.rider_active[rider_id]))
            return True

    def note_delivered(self, order_id, rider_id, created_at, at):
        with self.lock:
            self.rider_active[rider_id].discard(order_id)
            self.latencies.append(at - created_at)
            self.delivered.add(order_id)


def pct(values, p):
    if not values:
        return None
    return quantiles(values, n=100, method="inclusive")[int(p) - 1]


def main():
    ap = argparse.ArgumentParser(description="ride-app load simulator")
    ap.add_argument("--base-url", default=DEFAULT_BASE_URL)
    ap.add_argument("--riders", type=int, default=100)
    ap.add_argument("--orders", type=int, default=200)
    ap.add_argument("--restaurants", type=int, default=5)
    ap.add_argument("--customers", type=int, default=10)
    ap.add_argument("--rider-capacity", type=int, default=2)
    ap.add_argument("--ping-interval", type=float, default=5.0)
    ap.add_argument("--near", default="37.7749,-122.4194",
                    help="lat,lng where restaurants and riders are placed")
    ap.add_argument("--timeout", type=float, default=300.0,
                    help="seconds to wait for all orders to deliver")
    args = ap.parse_args()

    try:
        near_lat, near_lng = (float(v) for v in args.near.split(","))
    except ValueError:
        print("--near must be lat,lng", file=sys.stderr)
        return 2

    client = Client(args.base_url)
    stats = Stats()
    stop = threading.Event()

    # --- actors -----------------------------------------------------------
    _, actors = client.post("/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": {"lat": near_lat, "lng": near_lng},
        "rider_capacity": args.rider_capacity,
    })
    if actors is None:
        print("eval hook returned no body; is EVAL_HOOKS_ENABLED=true on deployment?",
              file=sys.stderr)
        return 2
    rider_list = actors.get("riders") or []
    restaurants = actors.get("restaurants") or []
    customers = actors.get("customers") or []
    if not rider_list or not restaurants or not customers:
        print("eval hook returned no actors", file=sys.stderr)
        return 2
    print(f"actors: {len(rider_list)} riders, {len(restaurants)} restaurants, "
          f"{len(customers)} customers (capacity {args.rider_capacity})")

    # --- rider threads: ping location + grab offers -----------------------
    results_queue = queue.Queue()

    def rider_loop(rider):
        rider_id = rider["id"]
        token = rider["token"]
        last_ping = 0.0
        jitter = (hash(rider_id) % 1000) / 10000.0  # spread pings slightly
        while not stop.is_set():
            now = time.monotonic()
            if now - last_ping >= args.ping_interval:
                try:
                    lat = near_lat + ((hash(rider_id + str(now)) % 200 - 100) / 1e5)
                    lng = near_lng + ((hash(rider_id + str(now) + "x") % 200 - 100) / 1e5)
                    client.post(f"/api/riders/{rider_id}/location",
                                {"lat": lat, "lng": lng}, token=token)
                    last_ping = now
                except ApiError as e:
                    stats.note_exception("/api/riders/{id}/location")
                    last_ping = now  # don't hammer on failure
                except Exception:
                    stats.note_exception("/api/riders/{id}/location")
                    last_ping = now
            try:
                _, offers = client.get(f"/api/riders/{rider_id}/offers", token=token)
            except ApiError as e:
                stats.note_error("/api/riders/{id}/offers", e.status)
                time.sleep(0.2)
                continue
            except Exception:
                stats.note_exception("/api/riders/{id}/offers")
                time.sleep(0.2)
                continue
            offer_list = (offers or {}).get("offers") or []
            if not offer_list:
                time.sleep(0.2)
                continue
            offer = offer_list[0]
            offer_id = offer.get("offer_id")
            order_id = offer.get("order_id")
            try:
                client.post(f"/api/riders/{rider_id}/offers/{offer_id}/accept",
                            None, token=token)
            except ApiError as e:
                stats.note_error("/api/riders/{id}/offers/{offerId}/accept", e.status)
                if e.status == 409:
                    # Late accept / already assigned: order belongs to another rider now.
                    pass
                continue
            except Exception:
                stats.note_exception("/api/riders/{id}/offers/{offerId}/accept")
                continue
            if not stats.note_assigned(order_id, rider_id):
                # Double assignment: another rider already accepted this order.
                continue
            # Drive the order to delivery (rider owns pickup and drop-off).
            for target in ("PICKED_UP", "DELIVERED"):
                try:
                    client.post(f"/api/orders/{order_id}/status",
                                {"status": target}, token=token)
                except ApiError as e:
                    stats.note_error("/api/orders/{id}/status", e.status)
                except Exception:
                    stats.note_exception("/api/orders/{id}/status")
            created_at = stats.created_at.get(order_id)
            stats.note_delivered(order_id, rider_id,
                                 created_at if created_at else time.monotonic(),
                                 time.monotonic())
            time.sleep(0.05)

    threads = [threading.Thread(target=rider_loop, args=(r,), daemon=True)
               for r in rider_list]
    for t in threads:
        t.start()

    # --- create orders and advance to READY -------------------------------
    created = []
    ci = 0  # customer index
    ri = 0  # restaurant index
    deadline = time.monotonic() + args.timeout
    for i in range(args.orders):
        customer = customers[ci % len(customers)]
        ci += 1
        restaurant = restaurants[ri % len(restaurants)]
        ri += 1
        drop_lat = near_lat + ((i % 20 - 10) / 1000.0)
        drop_lng = near_lng + ((i % 20 - 10) / 1000.0)
        try:
            status, body = client.post(
                "/api/orders",
                {"restaurant_id": restaurant["id"],
                 "drop_lat": drop_lat, "drop_lng": drop_lng,
                 "items": [{"price": 1500, "qty": 1}]},
                token=customer["token"],
                idempotency_key="sim-" + str(uuid.uuid4()))
            if status not in (200, 201):
                stats.note_error("/api/orders", status)
                continue
        except ApiError as e:
            stats.note_error("/api/orders", e.status)
            continue
        except Exception:
            stats.note_exception("/api/orders")
            continue
        order_id = (body or {}).get("id")
        if not order_id:
            stats.note_error("/api/orders", -1)
            continue
        pay_status = pay_order(client, order_id)
        if pay_status not in (200, 201, 204):
            stats.note_error("/api/payments/webhook", pay_status)
            continue
        created_at = time.monotonic()
        stats.note_created(order_id, created_at)
        created.append(order_id)
        # Restaurant flips PLACED -> ACCEPTED -> READY.
        for target in ("ACCEPTED", "READY"):
            try:
                client.post(f"/api/orders/{order_id}/status",
                            {"status": target}, token=restaurant["token"])
            except ApiError as e:
                stats.note_error("/api/orders/{id}/status", e.status)
            except Exception:
                stats.note_exception("/api/orders/{id}/status")

    print(f"created {len(created)}/{args.orders} orders")

    # --- wait for delivery ------------------------------------------------
    while time.monotonic() < deadline and len(stats.delivered) < len(created):
        time.sleep(0.5)
    stop.set()
    for t in threads:
        t.join(timeout=5)

    # --- report -----------------------------------------------------------
    latencies = sorted(stats.latencies)
    print("\n=== simulator report ===")
    print(f"orders created : {len(created)}")
    print(f"orders delivered: {len(stats.delivered)}")
    print(f"double assignments: {stats.double_assignments}")
    print(f"max active orders per rider: {stats.max_active} "
          f"(capacity {args.rider_capacity})")
    if latencies:
        print(f"latency seconds: avg={mean(latencies):.2f} "
              f"p50={pct(latencies, 50):.2f} p90={pct(latencies, 90):.2f} "
              f"p99={pct(latencies, 99):.2f} max={latencies[-1]:.2f}")
    else:
        print("latency seconds: none delivered")
    if stats.errors:
        print("errors (endpoint, status) -> count:")
        for (endpoint, status), count in sorted(stats.errors.items()):
            print(f"  {endpoint} {status} -> {count}")
    if stats.exceptions:
        print("exceptions by endpoint:")
        for endpoint, count in sorted(stats.exceptions.items()):
            print(f"  {endpoint} -> {count}")
    undelivered = [o for o in created if o not in stats.delivered]
    if undelivered:
        print(f"undelivered orders: {len(undelivered)} (showing first 10)")
        for o in undelivered[:10]:
            print("  ", o)
    print("=====================")
    return 0 if stats.double_assignments == 0 and stats.max_active <= args.rider_capacity else 1


if __name__ == "__main__":
    sys.exit(main())

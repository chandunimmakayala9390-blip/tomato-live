#!/usr/bin/env python3
"""
Tomato Live load simulator (Python 3 stdlib only — no pip packages required).

Simulates:
  - Creating N riders, restaurants, and customers via POST /api/eval/actors
  - Sending live rider location pings to POST /api/riders/{id}/location
  - Creating M orders via POST /api/orders with unique Idempotency-Key headers
  - Signing & delivering payment.succeeded webhooks to POST /api/payments/webhook
  - Marking orders READY to trigger asynchronous RabbitMQ dispatch
  - Polling rider offers, accepting them concurrently, and progressing to DELIVERED
  - Reporting latency, completion counts, and verifying zero double assignments

Usage:
  python scripts/load_simulator.py --base-url http://localhost:8080 --orders 200 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import os
import random
import threading
import time
import urllib.error
import urllib.request
import uuid


def http_json(method, url, payload=None, headers=None, timeout=15):
    data = None
    req_headers = {"Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    if payload is not None:
        if isinstance(payload, (bytes, bytearray)):
            data = payload
        else:
            data = json.dumps(payload).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8")
            return resp.status, (json.loads(body) if body else None)
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8")
        try:
            parsed = json.loads(body) if body else None
        except json.JSONDecodeError:
            parsed = {"raw": body}
        return err.code, parsed
    except Exception as exc:
        return 0, {"error": str(exc)}


def sign_webhook(secret, raw_body):
    ts = str(int(time.time()))
    mac = hmac.new(
        secret.encode("utf-8"),
        (ts + ".").encode("utf-8") + raw_body,
        hashlib.sha256,
    ).hexdigest()
    return f"t={ts},v1={mac}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live load simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=20)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--webhook-secret", default=os.environ.get("PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test"))
    parser.add_argument("--lat", type=float, default=16.5062)
    parser.add_argument("--lng", type=float, default=80.6480)
    parser.add_argument("--workers", type=int, default=16)
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    print(f"[1/4] Creating actors via {base}/api/eval/actors ...")
    status, actors = http_json("POST", f"{base}/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": {"lat": args.lat, "lng": args.lng},
        "rider_capacity": args.capacity,
    }, headers={"X-Isolate-Simulation": "true"})
    if status != 200 or not actors:
        raise SystemExit(
            f"Failed to create actors (status={status}): {actors}\n"
            "Make sure the server is running with EVAL_ENDPOINTS_ENABLED=true."
        )

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    print(f"      Created {len(riders)} riders, {len(restaurants)} restaurants, {len(customers)} customers.")

    # Background thread that periodically pings moving rider locations.
    stop_event = threading.Event()
    rider_coords = {
        r["id"]: [args.lat + random.uniform(-0.01, 0.01), args.lng + random.uniform(-0.01, 0.01)]
        for r in riders
    }
    rider_tokens = {r["id"]: r["token"] for r in riders}
    restaurant_tokens = {r["id"]: r["token"] for r in restaurants}
    assignments = {}
    assignments_lock = threading.Lock()
    stats = {
        "orders_created": 0,
        "orders_failed": 0,
        "webhooks_ok": 0,
        "ready_ok": 0,
        "offers_accepted": 0,
        "double_assignments": 0,
        "delivered": 0,
    }
    stats_lock = threading.Lock()

    def ping_rider(r):
        lat, lng = rider_coords[r["id"]]
        lat += random.uniform(-0.0005, 0.0005)
        lng += random.uniform(-0.0005, 0.0005)
        rider_coords[r["id"]] = [lat, lng]
        http_json(
            "POST",
            f"{base}/api/riders/{r['id']}/location",
            {"latitude": lat, "longitude": lng},
            headers={"Authorization": f"Bearer {r['token']}"},
            timeout=5,
        )

    def rider_worker_loop():
        while not stop_event.is_set():
            with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
                list(pool.map(ping_rider, riders))
            stop_event.wait(5.0)

    def poll_and_deliver(rider):
        headers = {"Authorization": f"Bearer {rider['token']}"}
        st, body = http_json("GET", f"{base}/api/riders/{rider['id']}/offers", headers=headers, timeout=5)
        if st != 200 or not body:
            return
        for offer in body.get("offers", []):
            offer_id = offer["offer_id"]
            order_id = offer["order_id"]
            ast, abody = http_json(
                "POST",
                f"{base}/api/riders/{rider['id']}/offers/{offer_id}/accept",
                headers=headers,
                timeout=10,
            )
            if ast == 200:
                with assignments_lock:
                    if order_id in assignments and assignments[order_id] != rider["id"]:
                        stats["double_assignments"] += 1
                    assignments[order_id] = rider["id"]
                with stats_lock:
                    stats["offers_accepted"] += 1

                p1, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "PICKED_UP"}, headers=headers)
                if p1 == 200:
                    p2, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "DELIVERED"}, headers=headers)
                    if p2 == 200:
                        with stats_lock:
                            stats["delivered"] += 1

    print("[2/4] Sending initial rider location pings ...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        list(pool.map(ping_rider, riders))

    ping_thread = threading.Thread(target=rider_worker_loop, daemon=True)
    ping_thread.start()

    start_time = time.time()

    def run_order_flow(idx):
        customer = customers[idx % len(customers)]
        restaurant = restaurants[idx % len(restaurants)]
        cust_headers = {
            "Authorization": f"Bearer {customer['token']}",
            "Idempotency-Key": f"sim-{uuid.uuid4()}",
        }
        order_payload = {
            "restaurantId": restaurant["id"],
            "deliveryAddress": f"Sim Street {idx}",
            "deliveryLatitude": args.lat + random.uniform(-0.015, 0.015),
            "deliveryLongitude": args.lng + random.uniform(-0.015, 0.015),
            "items": [{"itemName": "Veg Biryani", "quantity": 2, "unitPrice": 120.00}],
        }
        st, order = http_json("POST", f"{base}/api/orders", order_payload, headers=cust_headers)
        if st not in (200, 201) or not order:
            with stats_lock:
                stats["orders_failed"] += 1
            return
        with stats_lock:
            stats["orders_created"] += 1

        order_id = order["id"]
        total = float(order["total"])
        webhook_body = json.dumps({
            "id": f"evt_sim_{uuid.uuid4().hex}",
            "type": "payment.succeeded",
            "data": {"order_id": order_id, "amount": total},
        }).encode("utf-8")
        wst, _ = http_json(
            "POST",
            f"{base}/api/payments/webhook",
            webhook_body,
            headers={"X-Signature": sign_webhook(args.webhook_secret, webhook_body)},
        )
        if wst == 200:
            with stats_lock:
                stats["webhooks_ok"] += 1

        rest_headers = {"Authorization": f"Bearer {restaurant_tokens[restaurant['id']]}"}
        rst, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "READY"}, headers=rest_headers)
        if rst == 200:
            with stats_lock:
                stats["ready_ok"] += 1

    print(f"[3/4] Creating {args.orders} orders, paying via signed webhooks, and marking READY ...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        list(pool.map(run_order_flow, range(args.orders)))

    print("[4/4] Polling rider offers and delivering orders (up to 60s) ...")
    deadline = time.time() + 60
    while time.time() < deadline:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
            list(pool.map(poll_and_deliver, riders))
        with stats_lock:
            if stats["delivered"] >= stats["ready_ok"] and stats["ready_ok"] > 0:
                break
        time.sleep(1.0)

    stop_event.set()
    elapsed = time.time() - start_time

    print("\n=== SIMULATION SUMMARY ===")
    print(f"Elapsed:            {elapsed:.2f}s")
    print(f"Orders created:     {stats['orders_created']} (failed: {stats['orders_failed']})")
    print(f"Webhooks succeeded: {stats['webhooks_ok']}")
    print(f"Orders marked READY:{stats['ready_ok']}")
    print(f"Offers accepted:    {stats['offers_accepted']}")
    print(f"Orders delivered:   {stats['delivered']}")
    print(f"Double assignments: {stats['double_assignments']}")


if __name__ == "__main__":
    main()

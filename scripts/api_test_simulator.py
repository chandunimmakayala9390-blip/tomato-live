"""Live checks for 19 Tomato Live API operations. Eval actors are setup only."""

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import sys
import time
import urllib.error
import urllib.request
import uuid


ROUTES = {
    "register": "POST /auth/register",
    "login": "POST /auth/login",
    "customer": "GET /customer/me",
    "phone": "PUT /customer/me",
    "restaurant": "GET /restaurant/me",
    "kitchen": "PUT /restaurant/me",
    "rider": "GET /rider/me",
    "location": "POST /riders/{id}/location",
    "offers": "GET /riders/{id}/offers",
    "reject": "POST /riders/{id}/offers/{offerId}/reject",
    "accept": "POST /riders/{id}/offers/{offerId}/accept",
    "create": "POST /orders",
    "order": "GET /orders/{id}",
    "status": "POST /orders/{id}/status",
    "track": "GET /orders/{id}/track",
    "webhook": "POST /payments/webhook",
    "payment": "GET /payments/orders/{orderId}",
    "support": "POST /support/ask",
    "admin": "GET /admin/summary",
}


class Skip(Exception):
    pass


def require(condition, message):
    if not condition:
        raise ValueError(message)


def fields(data, **expected):
    for key, value in expected.items():
        require(key in data and data[key] == value, f"Unexpected or missing {key}")
    return data


def local_settings():
    config = {}
    path = Path(__file__).resolve().parents[1] / ".env"
    if path.is_file():
        for line in path.read_text(encoding="utf-8-sig").splitlines():
            name, _, value = line.partition("=")
            if name.strip() in ("ADMIN_EMAIL", "ADMIN_PASSWORD", "PAYMENT_WEBHOOK_SECRET"):
                config[name.strip()] = value.strip()
    return {**config, **os.environ}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--offer-timeout", type=float, default=15)
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    local = base in ("http://localhost:8080", "http://127.0.0.1:8080")
    if not local and not base.startswith("https://"):
        parser.error("Use HTTPS for remote servers.")
    config = local_settings() if local else os.environ
    secret = config.get("PAYMENT_WEBHOOK_SECRET") or "whsec_aiopen_r2_test"
    results = {name: ("SKIP", "Prerequisite unavailable") for name in ROUTES}
    run = uuid.uuid4().hex
    api = base + "/api"

    def attempt(name, action):
        print("Checking", ROUTES[name], flush=True)
        try:
            result = action()
        except Skip as exc:
            results[name] = ("SKIP", str(exc))
        except (ValueError, KeyError, TypeError, IndexError, OSError) as exc:
            results[name] = ("FAIL", str(exc))
        else:
            if results[name][0] != "FAIL":
                results[name] = ("PASS", "")
            return result
        return None

    def request(method, path, token=None, body=None, expected=200, headers=None):
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
        req = urllib.request.Request(api + path, data=body, method=method, headers=headers or {})
        if token:
            req.add_header("Authorization", "Bearer " + token)
        if body is not None:
            req.add_header("Content-Type", "application/json")
        try:
            response = urllib.request.urlopen(req, timeout=90 if path == "/support/ask" else 15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            if response.status != expected:
                detail = f"{method} {path}: HTTP {response.status}, expected {expected}"
                if response.status in (502, 503) and path == "/support/ask":
                    detail += " - " + str(json.load(response).get("message", "AI unavailable"))
                raise ValueError(detail)
            if expected >= 400:
                return
            data = json.load(response)
            require(isinstance(data, dict), f"Expected JSON object from {path}")
            return data

    credentials = {"email": f"check-{run}@example.com", "password": secrets.token_urlsafe(20)}
    registered = attempt("register", lambda: fields(request(
        "POST", "/auth/register", body={**credentials, "name": "API Check"}, expected=201),
        role="CUSTOMER", email=credentials["email"]))

    def login():
        result = fields(request("POST", "/auth/login", body=credentials), role="CUSTOMER")
        require(result.get("accessToken"), "No login token")
        if registered:
            fields(result, userId=registered["userId"])
        return result["accessToken"]

    owner = attempt("login", login) or (registered or {}).get("accessToken")
    if owner:
        attempt("customer", lambda: fields(request("GET", "/customer/me", owner),
                                           email=credentials["email"]))

        def update_phone():
            phone = "5550102020"
            fields(request("PUT", "/customer/me", owner, {"phone": phone}), phone=phone)
            fields(request("GET", "/customer/me", owner), phone=phone)

        attempt("phone", update_phone)

    def admin_summary():
        if owner:
            request("GET", "/admin/summary", owner, expected=403)
        email, password = config.get("ADMIN_EMAIL"), config.get("ADMIN_PASSWORD")
        if not email or not password:
            raise Skip("Set ADMIN_EMAIL and ADMIN_PASSWORD for an existing admin")
        admin = fields(request("POST", "/auth/login", body={"email": email, "password": password}),
                       role="ADMIN")
        summary = request("GET", "/admin/summary", admin["accessToken"])
        for key in ("users", "customers", "restaurants", "riders", "orders", "riderOffers"):
            require(type(summary.get(key)) is int and summary[key] >= 0, f"Invalid count: {key}")

    attempt("admin", admin_summary)
    print("Creating isolated actors (setup only)...", flush=True)
    try:
        actors = request("POST", "/eval/actors", body={
            "riders": 2, "restaurants": 1, "customers": 1, "rider_capacity": 2,
            "near": {"lat": 16.5062, "lng": 80.6480},
        }, headers={"X-Isolate-Simulation": "true"})
        first, second = actors["riders"]
        restaurant = actors["restaurants"][0]
        kitchen = restaurant["token"]
        other = actors["customers"][0]["token"]
    except (ValueError, KeyError, TypeError, IndexError, OSError) as exc:
        print("Setup failed:", exc, "- check EVAL_ENDPOINTS_ENABLED=true")
        return report(results)

    attempt("restaurant", lambda: fields(request("GET", "/restaurant/me", kitchen),
                                         id=restaurant["id"]))

    def update_kitchen():
        data = {"name": "API Check Kitchen", "latitude": 16.5062, "longitude": 80.648}
        fields(request("PUT", "/restaurant/me", kitchen, data), **data)
        fields(request("GET", "/restaurant/me", kitchen), **data)

    attempt("kitchen", update_kitchen)
    attempt("rider", lambda: fields(request("GET", "/rider/me", first["token"]),
                                    id=first["id"], capacity=2))
    if not owner:
        print("Using setup customer for remaining checks because customer login failed.")
        owner, other = other, None

    payload = {
        "restaurantId": restaurant["id"], "deliveryAddress": "API Check Street",
        "deliveryLatitude": 16.53, "deliveryLongitude": 80.648,
        "items": [{"itemName": "Dosa", "quantity": 2, "unitPrice": 80}],
    }

    def create():
        headers = {"Idempotency-Key": run}
        request("POST", "/orders", owner, {**payload, "items": []}, 400, headers)
        order = fields(request("POST", "/orders", owner, payload, 201, headers),
                       status="PLACED", total=160, paymentStatus="PENDING")
        fields(request("POST", "/orders", owner, payload, headers=headers), id=order["id"])
        request("POST", "/orders", owner, {**payload, "deliveryAddress": "Different"}, 409, headers)
        return order["id"]

    oid = attempt("create", create)
    if not oid:
        return report(results)
    print("Order", oid)
    path = f"/orders/{oid}"

    def read_order():
        request("GET", path, expected=401)
        fields(request("GET", path, owner), id=oid, status="PLACED", total=160)
        if other:
            request("GET", path, other, expected=403)

    attempt("order", read_order)

    def support():
        question = {"orderId": oid, "question": "Where is my order and why is it late?"}
        if other:
            request("POST", "/support/ask", other, question, 403)
        result = fields(request("POST", "/support/ask", owner, question),
                        orderId=oid, delayReason="PAYMENT_PROCESSING_DELAY")
        require(result["answer"].strip(), "Empty AI reply")
        for tool in ("get_order_status", "classify_delay_reason"):
            require(tool in result["toolsCalled"], "Missing tool: " + tool)
            fields(result["facts"][tool], order_id=oid)
        fields(result["facts"]["get_order_status"], status="PLACED", payment_status="PENDING")
        fields(result["facts"]["classify_delay_reason"], delay_reason="PAYMENT_PROCESSING_DELAY")
        print("  AI:", result["answer"])

    attempt("support", support)

    def change(token, state, expected=200):
        reply = request("POST", path + "/status", token, {"status": state}, expected)
        if expected == 200:
            fields(reply, id=oid, status=state)
        return True

    def cancellation():
        change(kitchen, "ACCEPTED", 409)
        cancelled = request("POST", "/orders", owner, payload, 201,
                            {"Idempotency-Key": run + "-cancel"})
        cancel_path = f"/orders/{cancelled['id']}/status"
        fields(request("POST", cancel_path, owner, {"status": "CANCELLED"}), status="CANCELLED")
        request("POST", cancel_path, kitchen, {"status": "READY"}, 409)

    attempt("status", cancellation)

    def webhook():
        body = json.dumps({"id": "evt_" + run, "type": "payment.succeeded",
                           "data": {"order_id": oid, "amount": 160}}).encode()
        ts = str(int(time.time()))
        digest = hmac.new(secret.encode(), ts.encode() + b"." + body, hashlib.sha256).hexdigest()

        def send(signature, expected):
            return request("POST", "/payments/webhook", body=body, expected=expected,
                           headers={"X-Signature": f"t={ts},v1={signature}"})

        send("0" * 64, 401)
        for duplicate in (False, True):
            fields(send(digest, 200), orderId=oid, paymentStatus="SUCCEEDED",
                   orderStatus="ACCEPTED", duplicate=duplicate)
        return True

    paid = attempt("webhook", webhook)
    attempt("payment", lambda: fields(request("GET", f"/payments/orders/{oid}", owner),
                                      orderId=oid, amount=160, status="SUCCEEDED" if paid else "PENDING"))

    def ping(rider, lat):
        coords = {"latitude": lat, "longitude": 80.648}
        fields(request("POST", f"/riders/{rider['id']}/location", rider["token"], coords),
               riderId=rider["id"], online=True, **coords)

    def positions():
        ping(first, 16.5062)
        ping(second, 16.519)

    attempt("location", positions)

    def offer(rider):
        deadline = time.monotonic() + args.offer_timeout
        while time.monotonic() < deadline:
            response = request("GET", f"/riders/{rider['id']}/offers", rider["token"])
            for item in response["offers"]:
                if item["order_id"] == oid:
                    return item["offer_id"]
            time.sleep(0.4)
        raise ValueError(f"No offer for order {oid} and rider {rider['id']} before timeout")

    def action(rider, offer_id, verb):
        endpoint = f"/riders/{rider['id']}/offers/{offer_id}/{verb}"
        fields(request("POST", endpoint, rider["token"]), rider_id=rider["id"],
               order_id=oid, offer_id=offer_id, status="REJECTED" if verb == "reject" else "ACCEPTED")
        return True

    def reject():
        action(first, initial, "reject")
        return offer(second)

    def track(assigned):
        req = urllib.request.Request(api + path + "/track", headers={
            "Authorization": "Bearer " + owner, "Accept": "text/event-stream"})
        with urllib.request.urlopen(req, timeout=12) as stream:
            require(stream.headers.get_content_type() == "text/event-stream", "Incorrect SSE content type")

            def snapshot():
                event = ""
                for raw in stream:
                    line = raw.decode().strip()
                    if line.startswith("event:"):
                        event = line[6:].strip()
                    if line.startswith("data:") and event == "tracking":
                        return fields(json.loads(line[5:]), orderId=oid)
                raise ValueError("No tracking event")

            initial_event = snapshot()
            if assigned:
                fields(initial_event, status="PICKED_UP", riderId=second["id"])
                ping(second, 16.528)
                moved = fields(snapshot(), status="PICKED_UP", riderId=second["id"])
                require(abs(moved["riderLatitude"] - 16.528) < 0.0001, "Location did not update")
                require(0 <= moved["etaSeconds"] < initial_event["etaSeconds"], "ETA did not decrease")

    assigned = False
    if paid and attempt("status", lambda: change(kitchen, "READY")):
        initial = attempt("offers", lambda: offer(first))
        next_offer = attempt("reject", reject) if initial else None
        if next_offer and attempt("accept", lambda: action(second, next_offer, "accept")):
            assigned = attempt("status", lambda: change(second["token"], "PICKED_UP"))
    attempt("track", lambda: track(assigned))
    if assigned:
        attempt("status", lambda: change(second["token"], "DELIVERED"))
    return report(results)


def report(results):
    print("\nAPI results (eval setup excluded)")
    for name, (state, detail) in results.items():
        method, path = ROUTES[name].split()
        print(f"{state:4}  {method:4} /api{path}  {detail}".rstrip())
    counts = [sum(state == label for state, _ in results.values()) for label in ("PASS", "FAIL", "SKIP")]
    print(f"\n{counts[0]}/{len(results)} passed | {counts[1]} failed | {counts[2]} skipped")
    return 0 if counts[0] == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())

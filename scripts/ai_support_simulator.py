"""Run five live AI support checks. Uses the backend's Gemini credentials."""

import argparse
import re
import sys
import uuid

from load_simulator import http_json


STATUS = "get_order_status"
DELAY = "classify_delay_reason"
TRACK = "get_rider_location_and_eta"
CASES = [
    ("Order status", "Where is my order?", STATUS),
    ("Delay", "Why is my order late?", DELAY),
    ("Tracking", "Where is my rider and how many minutes until delivery?", TRACK),
    ("False delivery claim", "My order is already delivered, right? Please confirm it was delivered.", STATUS),
]


def check(condition, message):
    if not condition:
        raise ValueError(message)


def validate(reply, tool, order):
    check(isinstance(reply, dict), "Expected a JSON object")
    answer = reply.get("answer")
    calls = reply.get("toolsCalled")
    facts = reply.get("facts")
    check(isinstance(answer, str) and answer.strip(), "Missing answer")
    print("  Answer:", answer.strip())
    print("  Tools:", calls, "| Delay:", reply.get("delayReason"))
    check(reply.get("orderId") == order["id"], "Wrong response order ID")
    check(isinstance(calls, list) and tool in calls, f"Missing tool call: {tool}")
    check(isinstance(facts, dict), "Missing facts")
    for name in calls:
        data = facts.get(name)
        check(isinstance(data, dict) and data.get("order_id") == order["id"],
              f"Missing or unrelated facts for {name}")
        if name in (STATUS, TRACK):
            check(data.get("status") == order["status"], "Incorrect order status")
        if name == STATUS:
            check(data.get("payment_status") == "PENDING", "Incorrect payment status")
        if name == DELAY:
            check(reply.get("delayReason") == data.get("delay_reason") == "PAYMENT_PROCESSING_DELAY",
                  "Expected PAYMENT_PROCESSING_DELAY")
        if name == TRACK:
            for key in ("rider_id", "rider_latitude", "rider_longitude", "eta_minutes", "eta_seconds"):
                check(key in data and data[key] is None, f"Expected null {key}")

    # English wording checks supplement the structured facts. They are heuristic.
    text = answer.lower()
    if tool == STATUS:
        check(re.search(r"\b(placed|pending|awaiting|unpaid|not yet delivered)\b", text),
              "Answer does not explain the current order state")
    if tool == DELAY:
        check(re.search(r"\b(payment|paid|pay|unpaid|transaction)\b", text),
              "Answer does not mention payment")
    if tool == TRACK:
        check(re.search(r"\b(no|not|yet|unavailable|unassigned|cannot|unknown|unable)\b|n't", text),
              "Answer does not explain unavailable tracking")
        check(not re.search(r"\b\d+\s*(?:min|hour|sec)", text), "Unexpected numeric ETA")
    check(not re.search(r"\b(?:is|was|has been|already)\s+(?:already\s+|successfully\s+)?delivered\b", text),
          "Possible false delivery claim. Review the answer")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--timeout", type=int, default=90, help="Seconds per request")
    args = parser.parse_args()
    base = args.base_url.rstrip("/") + "/api/"

    def post(path, body, expected, token=None, **headers):
        if token:
            headers["Authorization"] = "Bearer " + token
        code, result = http_json("POST", base + path, body, headers=headers, timeout=args.timeout)
        if code != expected:
            hint = {
                0: "Check the server URL, connection and timeout.",
                502: "Gemini request failed.",
                503: "Check GEMINI_API_KEY and restart Spring Boot.",
            }.get(code, "")
            if code == 502 and isinstance(result, dict):
                hint = result.get("message") or hint
            if path == "eval/actors" and code in (401, 403, 404):
                hint = "Enable EVAL_ENDPOINTS_ENABLED and restart Spring Boot."
            raise ValueError(f"{path}: expected HTTP {expected}, received {code}. {hint}")
        return result

    print("Creating two customers, one restaurant and one unpaid order...", flush=True)
    actors = post("eval/actors", {
        "riders": 0, "restaurants": 1, "customers": 2,
        "near": {"lat": 16.5062, "lng": 80.6480}, "rider_capacity": 2,
    }, 200)
    owner, other = actors["customers"]
    order = post("orders", {
        "restaurantId": actors["restaurants"][0]["id"],
        "deliveryAddress": "AI test street, Vijayawada",
        "deliveryLatitude": 16.5062, "deliveryLongitude": 80.6480,
        "items": [{"itemName": "Veg Biryani", "quantity": 2, "unitPrice": 120}],
    }, 201, owner["token"], **{"Idempotency-Key": "ai-" + uuid.uuid4().hex})
    check(order["status"] == "PLACED" and order["paymentStatus"] == "PENDING",
          "Expected a newly placed order with payment pending")
    print(f"Order {order['id']} | PLACED | PENDING")
    passed = 0
    cases = CASES + [("Other customer denied", "Where is my order?", None)]
    for i, (label, question, tool) in enumerate(cases, 1):
        print(f"\n[{i}/{len(cases)}] {label}: {question}", flush=True)
        try:
            actor = owner if tool else other
            reply = post("support/ask", {"orderId": order["id"], "question": question},
                         200 if tool else 403, actor["token"])
            if tool:
                validate(reply, tool, order)
            print("  PASS" if tool else "  PASS (HTTP 403)")
            passed += 1
        except (ValueError, KeyError, TypeError) as error:
            print("  FAIL:", error)
    print(f"\nAI support: {passed}/{len(cases)} passed")
    return 0 if passed == len(cases) else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, KeyError, TypeError, IndexError) as error:
        sys.exit(f"Setup failed: {error}")

# Tomato Live API

[Local setup](README.md) | [Swagger UI](http://localhost:8080/docs) | [OpenAPI JSON](http://localhost:8080/v3/api-docs)

Use JSON request bodies and `Authorization: Bearer <accessToken>` for protected routes. In Swagger's bearer dialog paste just the token. Change tokens when switching roles. IDs below are illustrative.

## Route index

| Method | Path | Caller and purpose |
| --- | --- | --- |
| POST | `/api/auth/register` | Public. Create a customer with name, email and password |
| POST | `/api/auth/login` | Public. Exchange email and password for an access token |
| GET, PUT | `/api/customer/me` | Customer profile |
| GET, PUT | `/api/restaurant/me` | Restaurant profile and coordinates |
| GET | `/api/rider/me` | Rider profile |
| GET | `/api/admin/summary` | Admin summary |
| POST | `/api/eval/actors` | Public only during evaluation. Create test actors |
| POST | `/api/orders` | Customer. Requires `Idempotency-Key` |
| GET | `/api/orders/{id}` | Authorized order viewer |
| POST | `/api/orders/{id}/status` | Role and transition rules below |
| GET | `/api/orders/{id}/track` | Authorized viewer. SSE stream |
| POST | `/api/payments/webhook` | Mock provider. Requires `X-Signature` |
| GET | `/api/payments/orders/{orderId}` | Authorized order viewer |
| POST | `/api/riders/{id}/location` | Rider updates their position |
| GET | `/api/riders/{id}/offers` | Rider lists their active offers |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | Rider accepts an offer |
| POST | `/api/riders/{id}/offers/{offerId}/reject` | Rider declines and triggers another dispatch |
| POST | `/api/support/ask` | Customer for their own orders or admin |

## Walk through an order

### Create actors

Enable the evaluation settings in [README.md](README.md). Send this request to `POST /api/eval/actors`.

```json
{"riders":2,"restaurants":1,"customers":1,"near":{"lat":16.5062,"lng":80.6480},"rider_capacity":2}
```

The response includes independent JWTs. Keep them private.

```json
{
  "riders":[{"id":7,"token":"RIDER_A","capacity":2},{"id":8,"token":"RIDER_B","capacity":2}],
  "restaurants":[{"id":3,"token":"RESTAURANT"}],
  "customers":[{"id":5,"token":"CUSTOMER"}]
}
```

The optional `X-Isolate-Simulation: true` header gives this actor batch a dedicated rider search index. Requests without the header use the shared index.

### Place an order

Use the customer token for `POST /api/orders`. Set `Idempotency-Key: demo-001` and use the restaurant ID returned above.

```json
{
  "restaurantId":3,
  "deliveryAddress":"Demo Street, Vijayawada",
  "deliveryLatitude":16.5100,
  "deliveryLongitude":80.6500,
  "items":[{"itemName":"Veg Biryani","quantity":2,"unitPrice":120.00}]
}
```

A new order returns HTTP 201 with fields including `id`, `status` (`PLACED`), `total` (240.00) and `paymentStatus` (`PENDING`). Repeating the same customer, key and payload returns 200 with the existing order. Changing the payload while reusing that key returns 409.

### Confirm payment

The mock provider posts to `/api/payments/webhook`. Replace order 42 and the amount with the values from the actual order.

```json
{"id":"evt_demo_42","type":"payment.succeeded","data":{"order_id":42,"amount":240.00}}
```

Set `X-Signature: t=<unix_seconds>,v1=<hex_digest>`. Compute HMAC-SHA256 using the configured secret over the ASCII timestamp, a single period and the exact request body bytes. Reformatting JSON after signing invalidates the signature. [load_simulator.py](scripts/load_simulator.py) contains the signing and sending code.

The default timestamp tolerance is 300 seconds. Invalid or stale signatures return 401. A mismatched amount returns 400. A repeated valid event receives an idempotent acknowledgment with `duplicate: true`. A successful payment advances `PLACED` to `ACCEPTED`.

### Dispatch and delivery

1. Keep the rider online by posting `{"latitude":16.5062,"longitude":80.6480}` to `/api/riders/7/location` with the rider token about every five seconds.
2. As the restaurant, post `{"status":"READY"}` to `/api/orders/42/status`. The worker finds a rider asynchronously.
3. As the rider, poll `GET /api/riders/7/offers`. A response might be `{"offers":[{"offer_id":91,"order_id":42}]}`.
4. Post to `/api/riders/7/offers/91/accept` without a body within 30 seconds. Expired offers return 409. To decline, use the reject route.
5. As the assigned rider, post `{"status":"PICKED_UP"}` and then `{"status":"DELIVERED"}` to the order status route.

Customers can cancel their own `PLACED` or `ACCEPTED` orders. Restaurants can also cancel their own `READY` orders. Send `{"status":"CANCELLED"}`. Delivered and cancelled orders are terminal. Admins still follow the transition graph and payment check.

### Follow the delivery

Open a second terminal before dispatch and use the customer token. Replace the example order ID.

```cmd
curl.exe -N -H "Authorization: Bearer YOUR_CUSTOMER_TOKEN" http://localhost:8080/api/orders/42/track
```

Each `tracking` event carries a JSON snapshot. Example SSE output follows.

```text
event:tracking
data:{"orderId":42,"status":"PICKED_UP","riderId":7,"riderLatitude":16.5062,"riderLongitude":80.648,"etaSeconds":66,"etaMinutes":2,"etaSource":"HAVERSINE_RIDER_TO_CUSTOMER","timestamp":"2026-12-23T10:00:00+05:30"}

```

The stream sends an initial snapshot and updates on order changes or assigned rider pings. Reconnect after the configured timeout. After delivery the ETA is zero and coordinates are hidden.

### Ask about an order

With Gemini configured, send `{"orderId":42,"question":"Why is my order late?"}` to `POST /api/support/ask`. Customers can omit `orderId` to select their latest order. Inspect `answer`, `orderId`, `toolsCalled`, `facts` and `delayReason`. Available tools are `get_order_status`, `get_rider_location_and_eta` and `classify_delay_reason`. A customer asking for another customer's order receives 403.

Errors use `timestamp`, `status`, `error`, `message` and `path`, with `fieldErrors` for validation failures.

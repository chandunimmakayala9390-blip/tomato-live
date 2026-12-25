# Architecture

Tomato Live runs as one Spring Boot process. The HTTP handlers and RabbitMQ listener run on separate threads. The [schema](database/schema.sql) is the source of truth for database constraints.

```mermaid
flowchart LR
    C[Client] -->|HTTP and JWT| API[Order and profile APIs]
    P[Mock payment provider] -->|Signed webhook| API
    API --> DB[(PostgreSQL)]
    API -->|READY after commit| Q[RabbitMQ]
    Q --> W[Dispatch consumer]
    W --> DB
    W -->|Nearby riders| R[(Redis GEO)]
    RP[Rider pings] --> R
    RP --> T[Tracking service]
    API --> T
    T -->|SSE| C
    C --> S[Support API]
    S --> G[Gemini]
    S -->|Authorized tool calls| DB
    S --> T
```

## Order lifecycle

```text
PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED
   |          |         |
   +----------+---------+----> CANCELLED
```

Order creation saves items and a pending payment in one transaction. The pair of customer ID and idempotency key is unique. A request hash distinguishes retries from conflicting payloads. A verified success event marks the payment successful and advances a placed order. PostgreSQL records the provider event ID once.

## Dispatch and concurrency

1. After the READY transaction commits, the producer publishes to `tomato.dispatch.exchange`. A listener consumes `tomato.dispatch.queue` and locks the order before checking existing assignments and pending offers.
2. The worker searches Redis by ascending distance within 5 km by default. It excludes offline riders, previous rejections and expirations, and riders already carrying their maximum number of active deliveries.
3. A pending offer lasts 30 seconds. The acceptance path checks the deadline directly. An expired accept returns 409 even before the scheduler runs. The scheduler checks every three seconds by default. Rejection and expiration trigger another dispatch.
4. Acceptance locks the rider, order and offer in that order. It rechecks status and counts active assignments under the rider lock. Pending offers do not reserve capacity. Delivery marks the offer completed and releases capacity.
5. PostgreSQL enforces one pending offer per order and one accepted or completed assignment per order with separate partial unique indexes. The capacity check relies on the application lock protocol.

When no eligible rider is found, the retry queue delays another attempt by five seconds. The default limit is six retries. Exhaustion logs a warning. The dead-letter queue handles rejected messages separately.

## Location and tracking

A ping writes longitude and latitude to Redis GEO and updates a last-seen timestamp. A heartbeat older than 60 seconds is treated as offline even though its key lasts 24 hours. A radius query retrieves candidates and a batched Redis read checks their heartbeats. The normal index is `riders:geo`. The optional evaluation batch index keeps simulator runs separate.

The SSE gateway keeps subscribers in memory by order ID. For READY orders, ETA covers the rider-to-restaurant and restaurant-to-customer legs. After pickup it uses the rider-to-customer distance. Distances use the Haversine formula with a configurable average speed of 25 km/h. Traffic and kitchen time are excluded.

## AI support

The service checks customer ownership or admin access for each requested order. Gemini can ask for order status, tracking or delay classification. The backend returns tool results and exposes facts in the support response. Classification uses order state, payment, offer availability and rider heartbeat. `UNKNOWN` is possible when information is insufficient or the classifier was not called.


## Design trade-offs

| Decision | Benefit | Cost or failure mode |
| --- | --- | --- |
| One process for HTTP, workers and SSE | Simple setup and in-process tracking updates | Worker load competes with API traffic. Multiple instances would need event distribution for connected clients. |
| Publish to RabbitMQ after commit | The worker sees the committed READY order | A crash between commit and publish can strand the order. There is no transactional outbox or automatic reconciliation. |
| Lock rider, order and offer during acceptance | Serializes capacity decisions for a rider while database indexes protect each order | Concurrent accepts for the same rider wait on a database lock. Pending offers do not reserve capacity. |
| Redis GEO and separate heartbeat keys | Pings avoid PostgreSQL writes and proximity queries use a spatial index | Position and heartbeat writes are separate. Inactive entries can remain in the shared index and need filtering. |
| Straight-line ETA and fixed speed | Fast updates without a routing provider | Road layout, traffic and preparation time can make the estimate optimistic. |
| Gemini with authorized backend tools | Customers can ask natural-language questions about live data | Calls add latency and consume quota. The prompt requests tool use, but the service can accept a text response without a tool call. |

## Database Architecture

The following ER diagram represents the current PostgreSQL database structure and the relationships between its nine tables.

```mermaid
erDiagram
    USERS ||--o| CUSTOMERS : has
    USERS ||--o| RESTAURANTS : has
    USERS ||--o| RIDERS : has

    CUSTOMERS ||--o{ ORDERS : places
    RESTAURANTS ||--o{ ORDERS : receives

    ORDERS ||--|{ ORDER_ITEMS : contains
    ORDERS ||--o| PAYMENTS : has
    ORDERS ||--o{ PAYMENT_WEBHOOK_EVENTS : receives
    ORDERS ||--o{ RIDER_OFFERS : generates
    RIDERS ||--o{ RIDER_OFFERS : receives

    USERS {
        BIGINT id PK
        VARCHAR name
        VARCHAR email UK
        VARCHAR password_hash
        VARCHAR role
    }

    CUSTOMERS {
        BIGINT id PK
        BIGINT user_id FK, UK
        VARCHAR phone
    }

    RESTAURANTS {
        BIGINT id PK
        BIGINT user_id FK, UK
        VARCHAR name
        DOUBLE latitude
        DOUBLE longitude
    }

    RIDERS {
        BIGINT id PK
        BIGINT user_id FK, UK
        INTEGER capacity
    }

    ORDERS {
        BIGINT id PK
        BIGINT customer_id FK
        BIGINT restaurant_id FK
        VARCHAR status
        NUMERIC total
        TEXT delivery_address
        DOUBLE delivery_latitude
        DOUBLE delivery_longitude
        VARCHAR idempotency_key
        VARCHAR request_hash
        TIMESTAMPTZ created_at
    }

    ORDER_ITEMS {
        BIGINT id PK
        BIGINT order_id FK
        VARCHAR item_name
        INTEGER quantity
        NUMERIC unit_price
    }

    PAYMENTS {
        BIGINT order_id PK, FK
        NUMERIC amount
        VARCHAR status
    }

    PAYMENT_WEBHOOK_EVENTS {
        VARCHAR provider_event_id PK
        BIGINT order_id FK
        VARCHAR event_type
    }

    RIDER_OFFERS {
        BIGINT offer_id PK
        BIGINT order_id FK
        BIGINT rider_id FK
        VARCHAR status
        TIMESTAMPTZ expires_at
    }
```

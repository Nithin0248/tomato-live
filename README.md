# Tomato Live: order dispatch and live tracking backend
**Live demo:** https://tomato-live-j8ti.onrender.com/docs

**Load test on the live deployment:** 300 orders and 100 riders, all 300 delivered in 163 s, with 0 double assignments, 0 capacity violations and 8 request-level errors (no HTTP status).

## Introduction

Tomato handles 50,000 orders a day in one city. When food is ready, the nearest free rider has to be found within seconds, no order may go to two riders, no rider may carry more than their capacity, and the customer has to see the rider move with an updating ETA.

Tomato Live is a backend for that problem. It covers authentication for four roles, an order state machine with idempotent creation, rider location tracking, queue-driven dispatch, live tracking over Server-Sent Events, signed payment webhooks and an order support assistant.

## Research and design decisions

This section compares the options for each hard part of the problem and explains the choice.

| Problem | Options considered | Chosen | Reason |
|---|---|---|---|
| Preventing double assignment | Java `synchronized`; a distributed lock; database locks and constraints | Row locks, a conditional update, `UNIQUE` and `CHECK` | Still correct with several app instances, and the data enforces it |
| Dispatch queue | In-memory queue; Kafka or RabbitMQ; a database table | `dispatch_jobs` table | Written in the same transaction as `READY`, survives restarts, no extra service |
| Rider locations | A row per ping; PostGIS; Redis GEO; an in-memory grid | Redis GEO, or an in-memory grid when Redis is not set | Pings arrive every 5 seconds and only the latest position matters |
| Live updates | Polling; WebSocket; SSE | SSE | Tracking only flows from server to client, over plain HTTP |
| Retried requests and webhooks | Check then insert; unique keys | Unique idempotency and event ids | Check then insert fails when two copies arrive together |
| Support answers | Free-form model reply; tool calls with a check | Tool calls, a status check and a template fallback | The model can only read real order data |

## Tech stack and the reason

| Technology | Used for | Reason |
|---|---|---|
| Java 17 | Whole backend | Strong typing and mature concurrency support |
| JDK `HttpServer` | REST API and SSE | No framework to download, and the request flow is visible |
| JDBC with hand-written SQL | Data access | The locking statements that dispatch depends on are explicit |
| H2 | Local runs | Starts with no installation |
| PostgreSQL | Persistent deployment | Row locks and constraints across instances |
| Redis (optional) | Shared rider locations | `GEOSEARCH` for nearest riders |
| Server-Sent Events | Live tracking | Simple one-way streaming that browsers support |
| Docker | Deployment | Same build on any host |

## Libraries

| Library | Version | Purpose |
|---|---|---|
| Jackson (`databind`, `core`, `annotations`) | 2.14 | Reading and writing JSON |
| H2 Database | 2.2.220 | Embedded database |
| PostgreSQL JDBC driver | 42.7.2 | PostgreSQL connection |
| Swagger UI | bundled | The API docs page at `/docs` |
| JUnit 5 console launcher | 1.9.1 | Race and contract tests |

JWT signing, password hashing, webhook verification, rate limiting and the Redis client are written on top of the JDK. In a larger production system, maintained libraries would be the safer choice for these.

## Features with screenshots

The screenshots come from a local run using the in-memory setup.

### 1. API documentation
All endpoints are listed at `/docs`, where they can be tried with a JWT.


### 2. Creating an order
A new order starts as `PLACED` with payment `PENDING`. The restaurant cannot accept it until a signed payment webhook arrives. Sending the same `Idempotency-Key` again returns the same order.


### 3. Rider offers
When the order becomes `READY`, the dispatch worker offers it to the nearest free rider, who has 30 seconds to accept. After that the next rider is asked.


### 4. Live tracking
The customer subscribes to the order and receives status, rider location and ETA events.



### 5. Order support
"Where is my order?" is answered from the real status, ETA and delay reason. This run had no model key, so `source` is `rules`. With `LLM_API_KEY` set, a model answers through tool calls.



### 6. Operations view
Admins can confirm that no order has two accepted offers and no rider is over capacity.



## Architecture
                        CLIENTS
          (customer, restaurant, rider, admin)
                           |
                           v
        +-------------------------------------+
        |              HTTP API               |
        |  JWT, roles, validation, rate limit |
        +-------------------------------------+
           |          |          |          |
           v          v          v          v
       +--------+ +---------+ +--------+ +---------+
       | Orders | | Payment | |   AI   | |  Rider  |
       | state  | | webhook | | support| |  pings  |
       +--------+ +---------+ +--------+ +---------+
           |          |          |            |
           v          v          v            v
     +--------------------------------+  +----------------+
     |      Database (H2 / Postgres)  |  | Location store |
     |  users, orders, offers, queue  |  | memory / Redis |
     +--------------------------------+  +----------------+
                    |                         ^
                    | READY order             | nearest rider
                    v                         |
             +---------------------------------------+
             |            Dispatch worker            |
             |  offer to rider, 30 s timeout, retry  |
             +---------------------------------------+
                               |
                               v
             +---------------------------------------+
             |     Tracking hub (SSE) with ETA       |
             +---------------------------------------+
                               |
                               v
                            CLIENTS

Tomato Live runs as one deployable application with separate modules for each job.

**Request flow**

1. Clients call the HTTP API, which checks the JWT, role, input and rate limit.
2. The Orders module applies the state machine and saves changes to the database. Idempotency keys stop duplicate orders.
3. The payment webhook verifies the signature and marks the order as paid. Only paid orders can be accepted.
4. When an order becomes `READY`, a job row is written to `dispatch_jobs` in the same transaction.
5. The dispatch worker reads the queue, finds the nearest free rider and creates an offer. This never happens inside the HTTP request.
6. If the rider does not accept within 30 seconds, the offer expires and the next rider is asked.
7. The tracking hub sends status, rider location and ETA to subscribers over Server-Sent Events.

**Modules**

| Package | Responsibility |
|---|---|
| `api` | Routes, errors and rate limiting |
| `auth` | Registration, login, JWT and roles |
| `orders` | State machine and idempotent creation |
| `dispatch` | Queue worker and rider offers |
| `riders` | Location store and route planning |
| `tracking` | SSE events and ETA |
| `payments` | Signed webhook processing |
| `support` | AI support and delay reasons |
| `core` | Configuration, database and validation |

**Data storage**

The database (H2 or PostgreSQL) holds users, orders, offers and the dispatch queue. Rider locations are kept in memory, or in Redis when `REDIS_URL` is set, so location pings never write to the database.


## Contract

Full reference at `/docs` (spec at `/openapi.json`). Errors are always `{"error":{"code","message","details"}}`.

Choices where the brief does not fix a shape:

- **Create order:** `{"restaurant_id", "items":[{"name","qty","price"}], "total", "delivery_location":{"lat","lng"}, "prep_minutes"}`. Give `items`, `total` or both; priced items must add up to `total`. Items without a price count as 100.00. The location defaults to the customer's saved one.
- **Change status:** `{"status":"ACCEPTED"}`.
- **Location ping:** `{"lat","lng"}`.
- **Webhook replay:** a stale timestamp or bad signature gets 401. A repeated, still-valid event is acknowledged with 200 `duplicate: true` and changes nothing, so a provider stops retrying.
- **Tracking:** SSE at `GET /api/orders/:id/track` with `Authorization` header or `?token=`. Events: `snapshot`, `status`, `rider_location`, `eta`.

## Key design questions

### How is double assignment prevented?

1. Every assignment change holds the order's row lock (`SELECT ... FOR UPDATE`).
2. `offers.pending_order` is `UNIQUE`: one live offer per order.
3. Capacity is reserved when an offer is made: `UPDATE riders SET load = load + 1 WHERE user_id = ? AND load < capacity`. No row updated means skip that rider.
4. `CHECK (load <= capacity)` backs this up.

Each worker transaction touches at most one rider row, which avoids lock cycles between orders. The guarantees live in the database, so they do not depend on there being a single thread or instance.

### What happens when a rider accepts after the timeout?

They get 409 `OFFER_EXPIRED`. If the worker has not expired the offer yet, the accept call does it itself: it releases the reserved capacity and makes the job due immediately, so the next rider is asked.

### How do location writes scale?

A ping never writes to the database. It updates an in-memory grid (cells of about 1.1 km) or Redis `GEOADD`, plus a last-seen time used to mark riders offline after 60 s. To scale out: set `REDIS_URL` so instances share positions, then shard the geo key by city or zone.

## Run it (needs JDK 17 or newer)

```
./run.sh            # Windows: run.bat
```

Open http://localhost:8080/docs. This uses in-memory H2 and an in-memory location grid, with test hooks on and admin `admin@tomato.local` / `admin12345`.

In a second terminal:

```
./run.sh smoke      # walks the whole contract, prints PASS/FAIL (run.bat smoke)
./run.sh sim        # 200 orders, 100 moving riders
./run.sh sim http://localhost:8080 300 100 120     # url, orders, riders, seconds
./run.sh test       # race and contract tests (no running server needed)
```

`smoke` and `sim` take a base URL, so they also work against the live link.

With PostgreSQL and Redis: `docker compose up --build`.

## Deploy

1. Push this folder to a new public GitHub repository.
2. On Render: New > Blueprint > select the repository (`render.yaml`). Enter `LLM_API_KEY` if you have one.
3. Run `./run.sh smoke https://your-app.onrender.com`.

Without `DATABASE_URL`, data is lost on restart. Set it to a PostgreSQL URL to keep it. Free hosting plans may sleep when idle, so open the URL before it is tested.

## Limitations

- SSE subscribers are held per instance. With several instances, events need Redis pub/sub, which is not built.
- Without `REDIS_URL`, each instance sees only the pings it received.
- Rate limits are per instance.
- There is no menu catalogue, so item prices come from the client.
- The mock payment endpoint lets a customer mark their own order paid. It exists only when `EVAL_ENABLED=true`.

## AI judgment

- **Where AI helped:** Claude (Anthropic) generated the code, tests and documentation.
- **How it was verified:** race and contract tests on H2 and on PostgreSQL + Redis, and a 300-order, 100-rider load run on one instance and on two sharing a database, with no double assignment or capacity violation (run by Claude).
- **What I checked myself:** I ran the project on Windows and passed all 24 end-to-end checks with a live Groq model, covering forged and stale webhooks, illegal state changes, offer acceptance, live tracking and support answers.
- **Where I did not use AI:** I ran the server, created the API key and executed the tests on my own machine, following setup steps from Claude.
- I ran the smoke and load tests against the live deployment
- The Docker image was built and deployed on Render.
## Conclusion

Tomato Live handles the core risk in this problem, assigning orders correctly under concurrency, by letting the database enforce the rules. In local testing, a run of 300 orders and 100 riders delivered every order with no double assignment or capacity violation. The next steps would be Redis pub/sub so tracking works across instances, a menu catalogue so prices are set by the server, and load testing on the deployed service.

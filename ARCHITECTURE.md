# Tomato Live: Architecture

## 1. Overview

Tomato Live is a food delivery backend that dispatches orders to riders and streams live tracking to customers. It is one deployable Java 17 application with separate modules, using the JDK HTTP server, JDBC and hand-written SQL.

## 2. System diagram

```text
                 CLIENTS (customer, restaurant, rider, admin)
                                    |
                                    v
             +--------------------------------------------+
             |                  HTTP API                  |
             |     JWT, roles, validation, rate limit     |
             +--------------------------------------------+
               |           |            |             |
               v           v            v             v
          +--------+  +---------+  +---------+  +------------+
          | Orders |  | Payment |  |   AI    |  | Rider      |
          |        |  | webhook |  | support |  | locations  |
          +--------+  +---------+  +---------+  +------------+
               |           |            |             |
               v           v            v             v
          +--------------------------------+   +----------------+
          |   Database (H2 / PostgreSQL)   |   | Location store |
          |   orders, offers, job queue    |   | memory / Redis |
          +--------------------------------+   +----------------+
                          |                            |
                          v                            v
                    +----------------------------------------+
                    |            Dispatch worker             |
                    +----------------------------------------+
                                        |
                                        v
                    +----------------------------------------+
                    |    Tracking hub (SSE) with live ETA    |
                    +----------------------------------------+
                                        |
                                        v
                                     CLIENTS
```

The tracking hub also receives updates from order changes, payments and rider pings.

## 3. Modules

Packages are under `src/main/java/tomato`.

| Package | Responsibility |
|---|---|
| `api` | Routes, error format, rate limiting |
| `auth` | Registration, login, JWT, password hashing |
| `orders` | State machine, idempotent creation |
| `dispatch` | Queue worker, offers, accept and decline |
| `riders` | Location store, distance, route planning |
| `tracking` | Server-Sent Events and ETA |
| `payments` | Signed webhook processing |
| `support` | AI support and delay classification |
| `core` | Configuration, database access, validation |

## 4. Order state machine

```text
PLACED --> ACCEPTED --> READY --> PICKED_UP --> DELIVERED
   |           |          |
   +-----------+----------+--> CANCELLED
```

| Change | Who (admin may do any legal change) |
|---|---|
| `ACCEPTED`, `READY` | Restaurant. `ACCEPTED` needs a successful payment |
| `PICKED_UP`, `DELIVERED` | Assigned rider |
| `CANCELLED` | Customer while `PLACED`; restaurant before pickup |

## 5. Dispatch flow

1. Marking an order `READY` writes a row to `dispatch_jobs` in the same transaction.
2. The worker polls the queue every 200 ms, outside any HTTP request.
3. It finds online riders within 5 km and ranks them, mainly by distance.
4. It reserves one capacity slot and creates an offer that lasts 30 seconds.
5. On accept, the rider is assigned and the job is removed.
6. On decline or timeout, the slot is freed and the next rider is asked.
7. If no rider is available, the job is retried after 2 seconds.

### Preventing double assignment

| Protection | How |
|---|---|
| One change at a time per order | `SELECT ... FOR UPDATE` on the order row |
| One live offer per order | `UNIQUE` on `offers.pending_order` |
| Rider capacity | `UPDATE riders SET load = load + 1 WHERE user_id = ? AND load < capacity` |
| Backup | `CHECK (load >= 0 AND load <= capacity)` |

A late accept returns `409 OFFER_EXPIRED`.

## 6. Data model

| Table | Holds |
|---|---|
| `users` | All accounts and their roles |
| `riders` | Capacity and current load |
| `orders` | Status, payment, total, locations, timestamps |
| `offers` | Which rider was asked, and the outcome |
| `dispatch_jobs` | Orders waiting for a rider |
| `order_events` | Order history, used for delay reasons |
| `idempotency_keys` | Prevents duplicate orders |
| `webhook_events` | Prevents processing a payment event twice |

## 7. Rider locations and ETA

- Pings arrive every 5 seconds and are not written to the database.
- Locations are kept in an in-memory grid (cells of about 1.1 km), or in Redis GEO when `REDIS_URL` is set.
- A rider silent for 60 seconds is treated as offline.
- ETA is straight-line distance x 1.3 divided by rider speed, plus preparation time and earlier stops.

## 8. Payments

The webhook carries `X-Signature: t=<time>,v1=<HMAC-SHA256>`. A wrong or old signature gets 401. The amount must match the order total. A repeated event is acknowledged and changes nothing.

## 9. AI support

The model reads the customer's own order through tools. Some false status claims are detected, and a template answer is used instead. The template is also used when no API key is set or the model call fails.

## 10. Deployment

The live service runs as a Docker container on Render with in-memory H2 and the in-memory location store, so data is lost on restart. PostgreSQL and Redis are supported through `DATABASE_URL` and `REDIS_URL`.

## 11. Limitations and next steps

- Live tracking works on one instance. More instances need Redis pub/sub.
- Rate limits are counted per instance.
- There is no menu catalogue, so item prices come from the client.

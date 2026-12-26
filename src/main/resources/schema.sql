CREATE TABLE IF NOT EXISTS users (
  id VARCHAR(40) PRIMARY KEY, role VARCHAR(12) NOT NULL, email VARCHAR(200) UNIQUE,
  password_hash VARCHAR(200), name VARCHAR(120) NOT NULL,
  lat DOUBLE PRECISION, lng DOUBLE PRECISION, created_at BIGINT NOT NULL);

-- "load" counts assigned orders plus pending offers. The CHECK is the last line of defence for capacity.
CREATE TABLE IF NOT EXISTS riders (
  user_id VARCHAR(40) PRIMARY KEY REFERENCES users(id), capacity INT NOT NULL,
  load INT NOT NULL DEFAULT 0, CONSTRAINT rider_capacity CHECK (load >= 0 AND load <= capacity));

CREATE TABLE IF NOT EXISTS orders (
  id VARCHAR(40) PRIMARY KEY, customer_id VARCHAR(40) NOT NULL, restaurant_id VARCHAR(40) NOT NULL,
  rider_id VARCHAR(40), status VARCHAR(12) NOT NULL, payment_status VARCHAR(16) NOT NULL,
  total NUMERIC(12,2) NOT NULL, items VARCHAR(4000) NOT NULL, prep_minutes INT NOT NULL,
  pickup_lat DOUBLE PRECISION NOT NULL, pickup_lng DOUBLE PRECISION NOT NULL,
  drop_lat DOUBLE PRECISION NOT NULL, drop_lng DOUBLE PRECISION NOT NULL,
  created_at BIGINT NOT NULL, paid_at BIGINT, accepted_at BIGINT, ready_at BIGINT,
  assigned_at BIGINT, picked_up_at BIGINT, delivered_at BIGINT, cancelled_at BIGINT);
CREATE INDEX IF NOT EXISTS idx_orders_rider ON orders(rider_id, status);
CREATE INDEX IF NOT EXISTS idx_orders_customer ON orders(customer_id, created_at);
CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);

-- pending_order equals order_id while the offer is PENDING and is NULL afterwards,
-- so UNIQUE guarantees at most one live offer per order.
CREATE TABLE IF NOT EXISTS offers (
  id VARCHAR(40) PRIMARY KEY, order_id VARCHAR(40) NOT NULL, rider_id VARCHAR(40) NOT NULL,
  status VARCHAR(12) NOT NULL, round INT NOT NULL, pending_order VARCHAR(40) UNIQUE,
  created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, responded_at BIGINT);
CREATE INDEX IF NOT EXISTS idx_offers_rider ON offers(rider_id, status);
CREATE INDEX IF NOT EXISTS idx_offers_order ON offers(order_id);

-- The dispatch queue: one durable job per READY order that still has no rider.
CREATE TABLE IF NOT EXISTS dispatch_jobs (
  order_id VARCHAR(40) PRIMARY KEY, run_at BIGINT NOT NULL, round INT NOT NULL DEFAULT 0, enqueued_at BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_jobs_due ON dispatch_jobs(run_at);

CREATE TABLE IF NOT EXISTS order_events (
  order_id VARCHAR(40) NOT NULL, type VARCHAR(40) NOT NULL, detail VARCHAR(500), at BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_events_order ON order_events(order_id, at);

CREATE TABLE IF NOT EXISTS idempotency_keys (
  customer_id VARCHAR(40) NOT NULL, idem_key VARCHAR(200) NOT NULL, request_hash VARCHAR(64) NOT NULL,
  order_id VARCHAR(40) NOT NULL, PRIMARY KEY (customer_id, idem_key));

CREATE TABLE IF NOT EXISTS webhook_events (
  id VARCHAR(200) PRIMARY KEY, order_id VARCHAR(40) NOT NULL, received_at BIGINT NOT NULL);

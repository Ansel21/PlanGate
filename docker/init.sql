-- PlanGate Operational & Audit Schema Initialization
-- PostgreSQL 16

-- ============================================================================
-- 1. Operational Tables (public schema)
-- ============================================================================

CREATE TABLE public.users (
    id SERIAL PRIMARY KEY,
    email VARCHAR(120) NOT NULL,
    tier VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE public.payment_gateways (
    id INT PRIMARY KEY,
    name VARCHAR(60) NOT NULL,
    provider VARCHAR(40) NOT NULL,
    region VARCHAR(20) NOT NULL,
    is_active BOOLEAN NOT NULL
);

CREATE TABLE public.products (
    id INT PRIMARY KEY,
    sku VARCHAR(40) NOT NULL,
    name VARCHAR(100) NOT NULL,
    category VARCHAR(40) NOT NULL,
    price NUMERIC(10,2) NOT NULL,
    stock_quantity INT NOT NULL
);

CREATE TABLE public.orders (
    id SERIAL PRIMARY KEY,
    user_id INT NOT NULL REFERENCES public.users(id),
    product_id INT NOT NULL REFERENCES public.products(id),
    quantity INT NOT NULL,
    total_amount NUMERIC(10,2) NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE public.payments (
    id SERIAL PRIMARY KEY,
    order_id INT NOT NULL REFERENCES public.orders(id),
    gateway_id INT NOT NULL REFERENCES public.payment_gateways(id),
    amount NUMERIC(10,2) NOT NULL,
    status VARCHAR(20) NOT NULL,
    error_code VARCHAR(50),
    latency_ms INT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

-- Operational indexes for cost-bounded analytics
CREATE INDEX idx_users_tier ON public.users(tier);
CREATE INDEX idx_orders_created_at ON public.orders(created_at);
CREATE INDEX idx_orders_product_status ON public.orders(product_id, status);
CREATE INDEX idx_orders_user_id ON public.orders(user_id);
CREATE INDEX idx_payments_created_at ON public.payments(created_at);
CREATE INDEX idx_payments_gateway_status ON public.payments(gateway_id, status);
CREATE INDEX idx_payments_order_id ON public.payments(order_id);

-- ============================================================================
-- 2. Baseline Seed Data
-- ============================================================================

-- 5,000 Users
INSERT INTO public.users (email, tier, created_at)
SELECT
    'user_' || gs || '@ops-corp.io',
    CASE
        WHEN gs % 10 = 0 THEN 'ENTERPRISE'
        WHEN gs % 3 = 0 THEN 'PRO'
        ELSE 'FREE'
    END,
    NOW() - ((gs % 180) || ' days')::INTERVAL - ((gs % 24) || ' hours')::INTERVAL
FROM generate_series(1, 5000) AS gs;

-- 4 Payment Gateways
INSERT INTO public.payment_gateways (id, name, provider, region, is_active) VALUES
    (1, 'Stripe-US-East', 'STRIPE', 'US-EAST', TRUE),
    (2, 'Adyen-EU-West', 'ADYEN', 'EU-WEST', TRUE),
    (3, 'Razorpay-Node-3', 'RAZORPAY', 'AP-SOUTH', TRUE),
    (4, 'Stripe-AP-South', 'STRIPE', 'AP-SOUTH', TRUE);

-- 25 Products (including id = 7: SKU-PRO-99 / Enterprise API Pack)
INSERT INTO public.products (id, sku, name, category, price, stock_quantity)
SELECT
    gs,
    CASE
        WHEN gs = 7 THEN 'SKU-PRO-99'
        ELSE 'SKU-' || LPAD(gs::TEXT, 4, '0')
    END,
    CASE
        WHEN gs = 7 THEN 'Enterprise API Pack'
        ELSE 'Cloud Service Plan #' || gs
    END,
    CASE
        WHEN gs = 7 OR gs % 5 = 0 THEN 'API_QUOTA'
        WHEN gs % 3 = 0 THEN 'ANALYTICS'
        ELSE 'COMPUTE'
    END,
    ROUND((19.99 + (gs * 15.50))::NUMERIC, 2),
    CASE
        WHEN gs = 7 THEN 0
        ELSE 50 + (gs * 12)
    END
FROM generate_series(1, 25) AS gs;

-- 30,000 Orders spread over the last 14 days
INSERT INTO public.orders (user_id, product_id, quantity, total_amount, status, created_at)
SELECT
    1 + ((gs * 7) % 5000),
    1 + ((gs * 3) % 25),
    1 + (gs % 4),
    ROUND(((1 + (gs % 4)) * (19.99 + ((1 + ((gs * 3) % 25)) * 15.50)))::NUMERIC, 2),
    CASE
        WHEN gs % 25 = 0 THEN 'CANCELLED'
        WHEN gs % 40 = 0 THEN 'PENDING'
        ELSE 'COMPLETED'
    END,
    NOW() - ((gs % (14 * 24 * 60)) || ' minutes')::INTERVAL
FROM generate_series(1, 30000) AS gs;

-- 30,000 Baseline Payments corresponding to the 30,000 orders
INSERT INTO public.payments (order_id, gateway_id, amount, status, error_code, latency_ms, created_at)
SELECT
    o.id,
    1 + (o.id % 4),
    o.total_amount,
    CASE
        WHEN o.status = 'CANCELLED' THEN 'FAILED'
        WHEN o.id % 100 = 0 THEN 'FAILED'
        ELSE 'SUCCESS'
    END,
    CASE
        WHEN o.status = 'CANCELLED' THEN 'ORDER_CANCELLED'
        WHEN o.id % 100 = 0 THEN 'CARD_DECLINED'
        ELSE NULL
    END,
    80 + (o.id % 320),
    o.created_at + INTERVAL '15 seconds'
FROM public.orders o;

-- ============================================================================
-- 3. Deliberate Operational Anomalies
-- ============================================================================

-- Anomaly 1: 350 FAILED payments on gateway_id = 3 (Razorpay-Node-3)
-- between NOW() - 26 hours and NOW() - 23 hours with GATEWAY_TIMEOUT & 4500-5000ms latency
INSERT INTO public.payments (order_id, gateway_id, amount, status, error_code, latency_ms, created_at)
SELECT
    gs,
    3,
    o.total_amount,
    'FAILED',
    'GATEWAY_TIMEOUT',
    4500 + (gs % 501),
    NOW() - INTERVAL '26 hours' + ((gs * 30) || ' seconds')::INTERVAL
FROM generate_series(1, 350) AS gs
JOIN public.orders o ON o.id = gs;

-- Anomaly 2: Product id = 7 (SKU-PRO-99, Enterprise API Pack) stock_quantity = 0
-- and 120 CANCELLED orders in the last 48 hours
UPDATE public.products
SET stock_quantity = 0
WHERE id = 7;

INSERT INTO public.orders (user_id, product_id, quantity, total_amount, status, created_at)
SELECT
    1 + ((gs * 11) % 5000),
    7,
    1 + (gs % 3),
    ROUND(((1 + (gs % 3)) * p.price)::NUMERIC, 2),
    'CANCELLED',
    NOW() - ((gs * 20) || ' minutes')::INTERVAL
FROM generate_series(1, 120) AS gs
JOIN public.products p ON p.id = 7;

ANALYZE public.users;
ANALYZE public.payment_gateways;
ANALYZE public.products;
ANALYZE public.orders;
ANALYZE public.payments;

-- ============================================================================
-- 4. Agent Audit Schema & Tables
-- ============================================================================

CREATE SCHEMA IF NOT EXISTS agent_audit;

CREATE TABLE agent_audit.agent_runs (
    run_id UUID PRIMARY KEY,
    question TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    final_sql TEXT,
    summary TEXT,
    attempt_count INT NOT NULL,
    self_corrected BOOLEAN NOT NULL,
    total_latency_ms BIGINT NOT NULL,
    estimated_cost DOUBLE PRECISION,
    input_tokens INT NOT NULL DEFAULT 0,
    output_tokens INT NOT NULL DEFAULT 0,
    llm_cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE agent_audit.agent_steps (
    step_id SERIAL PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES agent_audit.agent_runs(run_id),
    attempt_number INT NOT NULL,
    phase VARCHAR(32) NOT NULL,
    generated_sql TEXT,
    error_type VARCHAR(32),
    error_message TEXT,
    latency_ms BIGINT NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX idx_agent_steps_run_id ON agent_audit.agent_steps(run_id);

-- ============================================================================
-- 5. Locked-Down Read-Only Role (agent_ro)
-- ============================================================================

CREATE ROLE agent_ro LOGIN PASSWORD 'readonly_pass';
GRANT CONNECT ON DATABASE ops_db TO agent_ro;
GRANT USAGE ON SCHEMA public TO agent_ro;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO agent_ro;
ALTER ROLE agent_ro SET default_transaction_read_only = on;
ALTER ROLE agent_ro SET statement_timeout = '5000';

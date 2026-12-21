CREATE SCHEMA IF NOT EXISTS agent_audit;

DROP TABLE IF EXISTS agent_audit.agent_steps;
DROP TABLE IF EXISTS agent_audit.agent_runs;
DROP TABLE IF EXISTS public.payments;
DROP TABLE IF EXISTS public.orders;
DROP TABLE IF EXISTS public.products;
DROP TABLE IF EXISTS public.payment_gateways;
DROP TABLE IF EXISTS public.users;

CREATE TABLE public.users (
    id INT PRIMARY KEY,
    email VARCHAR(120) NOT NULL,
    tier VARCHAR(20) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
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
    price DECIMAL(10,2) NOT NULL,
    stock_quantity INT NOT NULL
);

CREATE TABLE public.orders (
    id INT PRIMARY KEY,
    user_id INT NOT NULL REFERENCES public.users(id),
    product_id INT NOT NULL REFERENCES public.products(id),
    quantity INT NOT NULL,
    total_amount DECIMAL(10,2) NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE public.payments (
    id INT PRIMARY KEY,
    order_id INT NOT NULL REFERENCES public.orders(id),
    gateway_id INT NOT NULL REFERENCES public.payment_gateways(id),
    amount DECIMAL(10,2) NOT NULL,
    status VARCHAR(20) NOT NULL,
    error_code VARCHAR(50),
    latency_ms INT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE agent_audit.agent_runs (
    run_id UUID PRIMARY KEY,
    question VARCHAR(4000) NOT NULL,
    status VARCHAR(32) NOT NULL,
    final_sql VARCHAR(8000),
    summary VARCHAR(8000),
    attempt_count INT NOT NULL,
    self_corrected BOOLEAN NOT NULL,
    total_latency_ms BIGINT NOT NULL,
    estimated_cost DOUBLE PRECISION,
    input_tokens INT NOT NULL DEFAULT 0,
    output_tokens INT NOT NULL DEFAULT 0,
    llm_cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE agent_audit.agent_steps (
    step_id SERIAL PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES agent_audit.agent_runs(run_id),
    attempt_number INT NOT NULL,
    phase VARCHAR(32) NOT NULL,
    generated_sql VARCHAR(8000),
    error_type VARCHAR(32),
    error_message VARCHAR(8000),
    latency_ms BIGINT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO public.users (id, email, tier, created_at) VALUES
    (1, 'alice@ops-corp.io', 'ENTERPRISE', CURRENT_TIMESTAMP),
    (2, 'bob@ops-corp.io', 'PRO', CURRENT_TIMESTAMP);

INSERT INTO public.payment_gateways (id, name, provider, region, is_active) VALUES
    (1, 'Stripe-US-East', 'STRIPE', 'US-EAST', TRUE),
    (3, 'Razorpay-Node-3', 'RAZORPAY', 'AP-SOUTH', TRUE);

INSERT INTO public.products (id, sku, name, category, price, stock_quantity) VALUES
    (7, 'SKU-PRO-99', 'Enterprise API Pack', 'API_QUOTA', 128.49, 0);

INSERT INTO public.orders (id, user_id, product_id, quantity, total_amount, status, created_at) VALUES
    (1, 1, 7, 2, 256.98, 'CANCELLED', CURRENT_TIMESTAMP),
    (2, 2, 7, 1, 128.49, 'COMPLETED', CURRENT_TIMESTAMP);

INSERT INTO public.payments (id, order_id, gateway_id, amount, status, error_code, latency_ms, created_at) VALUES
    (1, 1, 3, 256.98, 'FAILED', 'GATEWAY_TIMEOUT', 4850, CURRENT_TIMESTAMP),
    (2, 2, 1, 128.49, 'SUCCESS', NULL, 120, CURRENT_TIMESTAMP);

-- =============================================================================
-- V1: esquema inicial da aplicação de pedidos e estoque
-- =============================================================================

-- -----------------------------------------------------------------------------
-- Produtos
-- -----------------------------------------------------------------------------
CREATE TABLE products (
    id          UUID           PRIMARY KEY,
    name        VARCHAR(160)   NOT NULL,
    description TEXT,
    category    VARCHAR(80)    NOT NULL,
    price       NUMERIC(12, 2) NOT NULL CHECK (price >= 0),
    active      BOOLEAN        NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ    NOT NULL,
    updated_at  TIMESTAMPTZ    NOT NULL
);

-- Listagem paginada por nome (ordem determinística: name, id)
CREATE INDEX idx_products_name_id ON products (name, id);
-- Filtro comum do catálogo
CREATE INDEX idx_products_active_category ON products (active, category);

-- -----------------------------------------------------------------------------
-- Estoque (1 linha por produto; quantidade nunca negativa)
-- -----------------------------------------------------------------------------
CREATE TABLE inventory (
    product_id UUID        PRIMARY KEY REFERENCES products (id),
    quantity   INTEGER     NOT NULL CHECK (quantity >= 0),
    updated_at TIMESTAMPTZ NOT NULL
);

-- -----------------------------------------------------------------------------
-- Pedidos
-- O status é decidido de forma assíncrona pelo consumidor de eventos.
-- confirmed_at só existe para pedidos CONFIRMED.
-- -----------------------------------------------------------------------------
CREATE TABLE orders (
    id               UUID           PRIMARY KEY,
    status           VARCHAR(20)    NOT NULL CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED')),
    region           VARCHAR(60)    NOT NULL,
    total_amount     NUMERIC(14, 2) NOT NULL CHECK (total_amount >= 0),
    rejection_reason VARCHAR(255),
    created_at       TIMESTAMPTZ    NOT NULL,
    updated_at       TIMESTAMPTZ    NOT NULL,
    confirmed_at     TIMESTAMPTZ,
    CONSTRAINT chk_orders_confirmed_at CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
    CONSTRAINT chk_orders_rejection_reason CHECK (status <> 'REJECTED' OR rejection_reason IS NOT NULL)
);

-- Listagem paginada (created_at DESC, id DESC) e filtro por status
CREATE INDEX idx_orders_created_at_id ON orders (created_at DESC, id DESC);
CREATE INDEX idx_orders_status_created_at ON orders (status, created_at DESC, id DESC);
-- Relatórios: apenas pedidos confirmados, filtrados por confirmed_at
CREATE INDEX idx_orders_confirmed_at ON orders (confirmed_at) WHERE status = 'CONFIRMED';
CREATE INDEX idx_orders_region_confirmed_at ON orders (region, confirmed_at) WHERE status = 'CONFIRMED';

-- -----------------------------------------------------------------------------
-- Itens do pedido (preço unitário é um snapshot no momento da criação)
-- -----------------------------------------------------------------------------
CREATE TABLE order_items (
    id         UUID           PRIMARY KEY,
    order_id   UUID           NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    product_id UUID           NOT NULL REFERENCES products (id),
    unit_price NUMERIC(12, 2) NOT NULL CHECK (unit_price >= 0),
    quantity   INTEGER        NOT NULL CHECK (quantity > 0),
    line_total NUMERIC(14, 2) NOT NULL CHECK (line_total >= 0),
    CONSTRAINT uq_order_items_order_product UNIQUE (order_id, product_id)
);

CREATE INDEX idx_order_items_order_id ON order_items (order_id);
CREATE INDEX idx_order_items_product_id ON order_items (product_id);

-- -----------------------------------------------------------------------------
-- Outbox transacional
-- PENDING     -> disponível para reivindicação quando available_at <= now
-- PROCESSING  -> reivindicado até locked_until (lease); se expirar, é retomado
-- PUBLISHED   -> confirmado pelo broker (published_at preenchido)
-- -----------------------------------------------------------------------------
CREATE TABLE outbox_events (
    id             UUID          PRIMARY KEY,
    aggregate_type VARCHAR(60)   NOT NULL,
    aggregate_id   VARCHAR(80)   NOT NULL,
    event_type     VARCHAR(80)   NOT NULL,
    payload        JSONB         NOT NULL,
    status         VARCHAR(20)   NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'PUBLISHED')),
    attempts       INTEGER       NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at   TIMESTAMPTZ   NOT NULL,
    locked_until   TIMESTAMPTZ,
    last_error     VARCHAR(1000),
    created_at     TIMESTAMPTZ   NOT NULL,
    published_at   TIMESTAMPTZ,
    CONSTRAINT chk_outbox_published_at CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);

-- Busca por eventos prontos para publicação (PENDING) e por eventos elegíveis
CREATE INDEX idx_outbox_status_available ON outbox_events (status, available_at, created_at);
-- Recuperação de eventos PROCESSING cujo lease expirou
CREATE INDEX idx_outbox_processing_lease ON outbox_events (locked_until) WHERE status = 'PROCESSING';

-- -----------------------------------------------------------------------------
-- Idempotência do consumidor: (evento, consumidor) processado no máximo uma vez
-- -----------------------------------------------------------------------------
CREATE TABLE processed_events (
    event_id      UUID         NOT NULL,
    consumer_name VARCHAR(100) NOT NULL,
    processed_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (event_id, consumer_name)
);

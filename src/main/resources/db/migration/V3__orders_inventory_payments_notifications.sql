-- =============================================================================
-- V3: ciclo de vida do pedido, ledger/reservas de estoque, pagamentos,
--     notificações por e-mail, idempotência e replay de DLQ.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- Novos estados do pedido
-- PENDING -> PAYMENT_PENDING -> CONFIRMED | REJECTED | CANCELLED | EXPIRED
-- PENDING -> REJECTED (estoque) | CANCELLED
-- -----------------------------------------------------------------------------
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'PAYMENT_PENDING', 'CONFIRMED', 'REJECTED', 'CANCELLED', 'EXPIRED'));

CREATE TABLE order_status_history (
    id          BIGSERIAL    PRIMARY KEY,
    order_id    UUID         NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    from_status VARCHAR(20),
    to_status   VARCHAR(20)  NOT NULL,
    reason      VARCHAR(255),
    changed_by  VARCHAR(255) NOT NULL,
    changed_at  TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_order_status_history_order ON order_status_history (order_id, changed_at, id);

-- -----------------------------------------------------------------------------
-- Estoque: quantity = saldo físico (on hand); reserved_quantity = reservado.
-- Disponível = quantity - reserved_quantity.
-- -----------------------------------------------------------------------------
ALTER TABLE inventory ADD COLUMN reserved_quantity INTEGER NOT NULL DEFAULT 0
    CHECK (reserved_quantity >= 0);
ALTER TABLE inventory ADD CONSTRAINT chk_inventory_reserved_le_quantity
    CHECK (reserved_quantity <= quantity);

CREATE TABLE stock_reservations (
    id         UUID        PRIMARY KEY,
    order_id   UUID        NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    product_id UUID        NOT NULL REFERENCES inventory (product_id),
    quantity   INTEGER     NOT NULL CHECK (quantity > 0),
    status     VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'CONSUMED', 'RELEASED')),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_stock_reservations_order_product UNIQUE (order_id, product_id)
);

CREATE INDEX idx_stock_reservations_order ON stock_reservations (order_id);
CREATE INDEX idx_stock_reservations_active_expires ON stock_reservations (expires_at) WHERE status = 'ACTIVE';

CREATE TABLE stock_movements (
    id            BIGSERIAL    PRIMARY KEY,
    product_id    UUID         NOT NULL REFERENCES inventory (product_id),
    movement_type VARCHAR(30)  NOT NULL CHECK (movement_type IN ('RESTOCK', 'ADJUST', 'RESERVE', 'CONSUME', 'RELEASE')),
    quantity      INTEGER      NOT NULL CHECK (quantity > 0),
    order_id      UUID,
    note          VARCHAR(255),
    created_at    TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_stock_movements_product ON stock_movements (product_id, created_at DESC);
CREATE INDEX idx_stock_movements_order ON stock_movements (order_id) WHERE order_id IS NOT NULL;

-- -----------------------------------------------------------------------------
-- Pagamentos (gateway simulado para o laboratório; contrato pronto para PSP real)
-- -----------------------------------------------------------------------------
CREATE TABLE payments (
    id                     UUID           PRIMARY KEY,
    order_id               UUID           NOT NULL UNIQUE REFERENCES orders (id),
    customer_id            UUID           NOT NULL REFERENCES customers (id),
    amount                 NUMERIC(14, 2) NOT NULL CHECK (amount > 0),
    status                 VARCHAR(20)    NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'DECLINED', 'CANCELLED')),
    provider               VARCHAR(30)    NOT NULL,
    gateway_transaction_id VARCHAR(120),
    failure_reason         VARCHAR(255),
    created_at             TIMESTAMPTZ    NOT NULL,
    updated_at             TIMESTAMPTZ    NOT NULL,
    processed_at           TIMESTAMPTZ
);

CREATE INDEX idx_payments_status ON payments (status);

-- -----------------------------------------------------------------------------
-- Fila interna de e-mails (notificações de pedido). Não trafega em tópicos
-- compartilhados e é drenada por um dispatcher agendado com retry/backoff.
-- -----------------------------------------------------------------------------
CREATE TABLE email_outbox (
    id           UUID          PRIMARY KEY,
    to_email     VARCHAR(320)  NOT NULL,
    subject      VARCHAR(200)  NOT NULL,
    body         TEXT          NOT NULL,
    status       VARCHAR(16)   NOT NULL CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    attempts     INTEGER       NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at TIMESTAMPTZ   NOT NULL,
    last_error   VARCHAR(1000),
    created_at   TIMESTAMPTZ   NOT NULL,
    sent_at      TIMESTAMPTZ,
    CONSTRAINT chk_email_outbox_sent_at CHECK ((status = 'SENT') = (sent_at IS NOT NULL))
);

CREATE INDEX idx_email_outbox_pending ON email_outbox (status, available_at);

-- -----------------------------------------------------------------------------
-- Idempotência de criação de pedidos (Idempotency-Key por cliente)
-- -----------------------------------------------------------------------------
CREATE TABLE idempotency_keys (
    customer_id     UUID         NOT NULL REFERENCES customers (id),
    idempotency_key VARCHAR(100) NOT NULL,
    request_hash    CHAR(64)     NOT NULL,
    response_status INTEGER,
    response_body   JSONB,
    created_at      TIMESTAMPTZ  NOT NULL,
    expires_at      TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (customer_id, idempotency_key)
);

CREATE INDEX idx_idempotency_expires ON idempotency_keys (expires_at);

-- -----------------------------------------------------------------------------
-- Controle de replay de DLQ: cada registro (tópico, partição, offset) é
-- republicado no máximo uma vez pelo endpoint administrativo.
-- -----------------------------------------------------------------------------
CREATE TABLE dlq_replays (
    source_topic  VARCHAR(100) NOT NULL,
    partition     INTEGER      NOT NULL,
    record_offset BIGINT       NOT NULL,
    replayed_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (source_topic, partition, record_offset)
);

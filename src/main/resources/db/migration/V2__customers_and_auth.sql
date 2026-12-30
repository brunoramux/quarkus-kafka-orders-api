-- =============================================================================
-- V2: clientes, vínculo de pedidos ao cliente e autenticação própria (trilha didática)
-- =============================================================================

-- -----------------------------------------------------------------------------
-- Clientes: perfil de negócio ligado a uma identidade externa (OIDC) ou local.
-- auth_provider = 'oidc' (issuer/sub do Keycloak), 'own' (id do usuário local)
-- -----------------------------------------------------------------------------
CREATE TABLE customers (
    id            UUID         PRIMARY KEY,
    auth_provider VARCHAR(20)  NOT NULL,
    auth_subject  VARCHAR(255) NOT NULL,
    email         VARCHAR(320) NOT NULL,
    name          VARCHAR(160),
    created_at    TIMESTAMPTZ  NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_customers_identity UNIQUE (auth_provider, auth_subject)
);

CREATE INDEX idx_customers_email ON customers (lower(email));

-- Expansão/backfill/contração: pedidos existentes recebem um cliente legado.
INSERT INTO customers (id, auth_provider, auth_subject, email, name, created_at, updated_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'legacy', 'legacy', 'legacy@local.invalid', 'Cliente legado', now(), now());

ALTER TABLE orders ADD COLUMN customer_id UUID REFERENCES customers (id);

UPDATE orders
SET customer_id = '00000000-0000-0000-0000-000000000001'
WHERE customer_id IS NULL;

ALTER TABLE orders ALTER COLUMN customer_id SET NOT NULL;

CREATE INDEX idx_orders_customer_created ON orders (customer_id, created_at DESC, id DESC);

-- -----------------------------------------------------------------------------
-- Autenticação própria (opcional; habilitada por app.auth.own.enabled=true)
-- Senhas nunca são armazenadas em texto puro: apenas hash Argon2id (PHC string).
-- -----------------------------------------------------------------------------
CREATE TABLE auth_users (
    id                    UUID         PRIMARY KEY,
    email                 VARCHAR(320) NOT NULL,
    email_normalized      VARCHAR(320) NOT NULL,
    name                  VARCHAR(160) NOT NULL,
    password_hash         VARCHAR(255) NOT NULL,
    status                VARCHAR(24)  NOT NULL CHECK (status IN ('PENDING_VERIFICATION', 'ACTIVE', 'DISABLED')),
    email_verified_at     TIMESTAMPTZ,
    failed_login_attempts INTEGER      NOT NULL DEFAULT 0 CHECK (failed_login_attempts >= 0),
    locked_until          TIMESTAMPTZ,
    password_changed_at   TIMESTAMPTZ  NOT NULL,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_auth_users_email_normalized UNIQUE (email_normalized)
);

CREATE TABLE auth_user_roles (
    user_id UUID        NOT NULL REFERENCES auth_users (id) ON DELETE CASCADE,
    role    VARCHAR(40) NOT NULL,
    PRIMARY KEY (user_id, role)
);

-- Sessões opacas: apenas o hash SHA-256 do token é persistido.
CREATE TABLE auth_sessions (
    id           UUID        PRIMARY KEY,
    user_id      UUID        NOT NULL REFERENCES auth_users (id) ON DELETE CASCADE,
    token_hash   CHAR(64)    NOT NULL UNIQUE,
    expires_at   TIMESTAMPTZ NOT NULL,
    revoked_at   TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL,
    last_used_at TIMESTAMPTZ,
    ip_address   VARCHAR(64),
    user_agent   VARCHAR(255)
);

CREATE INDEX idx_auth_sessions_user ON auth_sessions (user_id);
CREATE INDEX idx_auth_sessions_expires ON auth_sessions (expires_at);

-- Tokens de uso único para verificação de e-mail e recuperação de senha.
CREATE TABLE auth_one_time_tokens (
    id         UUID        PRIMARY KEY,
    user_id    UUID        NOT NULL REFERENCES auth_users (id) ON DELETE CASCADE,
    purpose    VARCHAR(24) NOT NULL CHECK (purpose IN ('EMAIL_VERIFICATION', 'PASSWORD_RESET')),
    token_hash CHAR(64)    NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at    TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_auth_one_time_tokens_user ON auth_one_time_tokens (user_id, purpose);
CREATE INDEX idx_auth_one_time_tokens_expires ON auth_one_time_tokens (expires_at);

-- -----------------------------------------------------------------------------
-- Auditoria (LGPD/rastreabilidade): ações sensíveis de autenticação e negócio.
-- -----------------------------------------------------------------------------
CREATE TABLE audit_events (
    id          BIGSERIAL    PRIMARY KEY,
    occurred_at TIMESTAMPTZ  NOT NULL,
    actor_type  VARCHAR(20)  NOT NULL,
    actor_id    VARCHAR(255),
    action      VARCHAR(80)  NOT NULL,
    target_type VARCHAR(40),
    target_id   VARCHAR(255),
    ip_address  VARCHAR(64),
    request_id  VARCHAR(64),
    metadata    JSONB
);

CREATE INDEX idx_audit_occurred ON audit_events (occurred_at DESC);
CREATE INDEX idx_audit_target ON audit_events (target_type, target_id);
CREATE INDEX idx_audit_action ON audit_events (action, occurred_at DESC);

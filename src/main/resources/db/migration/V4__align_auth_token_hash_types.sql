-- =============================================================================
-- V4: alinha o tipo das colunas de hash de token com o mapeamento JPA (VARCHAR(64)).
-- CHAR(64) no PostgreSQL é bpchar (com padding), o que divergia de varchar(64)
-- na validação de schema do Hibernate em modo dev.
-- =============================================================================
ALTER TABLE auth_sessions ALTER COLUMN token_hash TYPE VARCHAR(64);
ALTER TABLE auth_one_time_tokens ALTER COLUMN token_hash TYPE VARCHAR(64);

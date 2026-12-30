# Orders Lab — Quarkus, PostgreSQL, Redis, Kafka, Outbox, OIDC e autenticação própria

Aplicação didática de **pedidos, estoque, pagamentos e notificações**, construída como um **monólito modular** em Java 21 + Quarkus 3.40.2.1 (LTS), próxima de um sistema real.

A **opção C** foi implementada: o **Keycloak/OIDC é o provedor de identidade padrão** e existe também um **módulo de autenticação própria** (Argon2id, sessões, verificação de e-mail e recuperação de senha) como trilha didática separada, ativado por perfil.

> **Guia de estudo detalhado:** [`docs/GUIA_DE_ESTUDO.md`](docs/GUIA_DE_ESTUDO.md) explica cada tecnologia (Quarkus, PostgreSQL, autenticação/OIDC, Kafka/Outbox, Redis, testes etc.) com trechos reais do código, diagramas e exercícios. Também disponível em PDF: [`docs/GUIA_DE_ESTUDO.pdf`](docs/GUIA_DE_ESTUDO.pdf) (73 páginas, com capa, sumário clicável, marcadores e diagramas renderizados).

---

## 1. O que está implementado

| Área | Recursos |
|---|---|
| Identidade (padrão) | Keycloak 26.8.4 (OAuth2/OIDC) no Compose, realm versionado, Authorization Code + PKCE, Client Credentials, papéis do realm, provisionamento de cliente por `sub`/e-mail, recuperação de senha e e-mail via Mailpit |
| Identidade (trilha didática) | Cadastro, verificação de e-mail, login com sessão opaca em cookie `HttpOnly`, logout/logout-all, troca de senha, recuperação de senha com token de uso único, bloqueio por tentativas, rate limit no Redis, Argon2id, auditoria |
| Autorização | `@RolesAllowed` (`admin`, `operator`, `analyst`, `support`, `customer`), ownership de pedidos/pagamentos por cliente, 404 para recursos de outro dono |
| Estoque | Saldo físico + reservado + disponível, reservas com expiração, ledger imutável (`stock_movements`), ajustes, consumo e liberação atômicos com lock pessimista ordenado |
| Pedidos | Máquina de estados (`PENDING → PAYMENT_PENDING → CONFIRMED/REJECTED/CANCELLED/EXPIRED`), histórico de transições, cancelamento, listagem offset e por cursor (keyset), `Idempotency-Key` |
| Pagamentos | Gateway simulado, cobrança criada por evento, aprovação automática (dev/test) ou webhook HMAC-SHA256, idempotência, conflito de resultado, cancelamento e expiração de reserva |
| Notificações | Fila `email_outbox` transacional + dispatcher agendado com retry/backoff, e-mails via Quarkus Mailer (MockMailbox nos testes, Mailpit em dev) |
| Outbox/Kafka | Outbox transacional, publicação com `FOR UPDATE SKIP LOCKED`, lease, backoff, tópicos `order-events` e `payment-events`, consumidores idempotentes, retry + DLQ, replay administrativo de DLQ |
| Relatórios | SQL nativo via `EntityManager.createNativeQuery`, parâmetros vinculados, DTOs, paginação + contagem, `EXPLAIN ANALYZE` documentado |
| Cache | Cache-aside no Redis para produto e listagens versionadas, TTL, invalidação, fallback para PostgreSQL |
| Observabilidade | Health checks, métricas Micrometer/Prometheus em `/q/metrics`, OpenTelemetry configurável, logs com `X-Request-Id` (MDC), auditoria em `audit_events`, arquivos Prometheus + alertas |
| Entrega | Dockerfile multi-stage (imagem construída localmente), GitHub Actions CI, manifests Kubernetes + Kustomize, script de teste de carga k6, script de login social, **coleção Postman v2.1 com 143 requisições e ambiente local** |

---

## 2. Stack e versões

| Componente | Versão |
|---|---|
| Java | 21 (`maven.compiler.release=21`) |
| Maven | 3.9.11 via `./mvnw` |
| Quarkus | **3.40.2.1 (LTS)** — BOM `io.quarkus.platform:quarkus-bom` |
| Hibernate ORM / Validator | 7.4.17.Final / 9.1.5.Final |
| Flyway | 12.0.0 |
| PostgreSQL | 17 (Compose e testes) |
| Redis | 8.4 (Compose e testes) |
| Apache Kafka | 4.4.0 KRaft (Compose) / `apache/kafka-native:4.2.0` (Dev Services) |
| Keycloak | 26.8.4 |
| Mailpit | v1.35.1 |
| BouncyCastle | 1.87 (Argon2id) |
| ArchUnit | 1.5.1 |

Extensões Quarkus usadas: `quarkus-rest-jackson`, `quarkus-hibernate-validator`, `quarkus-hibernate-orm-panache`, `quarkus-jdbc-postgresql`, `quarkus-flyway`, `quarkus-redis-client`, `quarkus-messaging-kafka`, `quarkus-smallrye-fault-tolerance`, `quarkus-scheduler`, `quarkus-smallrye-health`, `quarkus-smallrye-openapi`, `quarkus-swagger-ui`, `quarkus-oidc`, `quarkus-security`, `quarkus-mailer`, `quarkus-micrometer-registry-prometheus`, `quarkus-opentelemetry`. Testes: `quarkus-junit`, `rest-assured`, `awaitility`, `quarkus-test-security`, `quarkus-test-oidc-server`, `archunit-junit5`.

> Não há Spring Boot nem Spring Data. SQL nativo usa `EntityManager.createNativeQuery` com parâmetros vinculados e mapeamento explícito para DTOs.

---

## 3. Pré-requisitos

- JDK 21 configurado em `JAVA_HOME`.
- Docker com Docker Compose v2 (para o Compose e para os Dev Services/Testcontainers dos testes).
- Portas livres: `8080` (API), `5432` (PostgreSQL), `6379` (Redis), `9092` (Kafka), `8081` (Keycloak), `8025` (Mailpit UI), `1025` (SMTP Mailpit).

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # macOS; ajuste ao seu SO
export PATH="$JAVA_HOME/bin:$PATH"
java -version
```

---

## 4. Execução local

### 4.1 Subir a infraestrutura

```bash
docker compose up -d
docker compose ps        # aguarde os 5 serviços ficarem "healthy"
```

| Serviço | Container | Portas | Observação |
|---|---|---|---|
| PostgreSQL 17 | `orders-postgres` | 5432 | Dados da aplicação; usuário/senha `orders` (apenas local) |
| Redis 8.4 | `orders-redis` | 6379 | Cache e rate limit; sem persistência |
| Kafka 4.4.0 (KRaft) | `orders-kafka` | 9092 | Um nó; tópicos `order-events`, `payment-events` e DLQs |
| Mailpit | `orders-mailpit` | 1025 / 8025 | SMTP local e UI web para ver e-mails |
| Keycloak 26.8.4 | `orders-keycloak` | 8081 | Console em `/` (admin/admin); realm `orders` importado |

O realm é carregado de `src/main/resources/keycloak/realm-orders.json` (montado no container). O Keycloak em Compose usa `start-dev` (banco H2 embutido do container). **Não use isso em produção**: use `start` com PostgreSQL dedicado, TLS e segredos gerenciados.

> Credenciais locais (Compose, Keycloak, banco, webhook) são de laboratório. O perfil `prod` não possui segredos padrão.

### 4.2 Modo padrão: Keycloak/OIDC

```bash
./mvnw quarkus:dev
```

A aplicação valida tokens JWT do realm `orders` (`OIDC_AUTH_SERVER_URL=http://localhost:8081/realms/orders`). Usuários de demonstração do realm:

| Usuário | Senha | Papéis |
|---|---|---|
| `admin@orders.local` | `Admin@123456` | admin, operator, analyst, support, customer |
| `customer@orders.local` | `Customer@123456` | customer |
| `operator@orders.local` | `Operator@123456` | operator |

Clientes OAuth2 do realm:

| Client | Tipo | Uso |
|---|---|---|
| `orders-web` | público (PKCE S256) | login de usuários (Authorization Code) e, **apenas no realm de dev**, Direct Access Grants para testes com curl |
| `orders-service` | confidencial (`orders-service-secret-dev`) | Client Credentials (M2M); service account tem papel `analyst` |
| `orders-api` | recurso/audiência | valor esperado em `aud` dos tokens (`quarkus.oidc.token.audience=orders-api`) |

Obter um token para testar:

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/realms/orders/protocol/openid-connect/token \
  -H 'Content-Type: application/x-www-form-urlencoded' \
  -d 'grant_type=password&client_id=orders-web&username=customer@orders.local&password=Customer@123456' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["access_token"])')

curl -s http://localhost:8080/api/me -H "Authorization: Bearer $TOKEN"
```

Documentação e saúde:

- Swagger UI (dev/test): <http://localhost:8080/q/swagger-ui/>
- OpenAPI: <http://localhost:8080/q/openapi>
- Health: `/q/health`, `/q/health/live`, `/q/health/ready`, `/q/health/started`
- Métricas Prometheus: `/q/metrics`

**Recuperação de senha no Keycloak**

- Fluxo hospedado: o usuário acessa o login do realm e clica em “Esqueci minha senha”; o Keycloak envia (via SMTP para o Mailpit em dev) um link de ação de uso único com validade configurável (`lifespan`), o usuário define a nova senha respeitando `length(12) and notUsername and notEmail and passwordHistory(3)` e as sessões podem ser revogadas.
- Fluxo administrativo (disparo de e-mail sem abrir o console): use a Admin REST API com `PUT /admin/realms/orders/users/{id}/execute-actions-email?client_id=orders-web&redirect_uri=...` e corpo `["UPDATE_PASSWORD"]`. O e-mail cai no Mailpit (<http://localhost:8025>).
- O e-mail padrão do Keycloak está em inglês (“Update Your Account”); personalize o tema/mensagens no Keycloak se quiser português.

**Login social (OAuth via Identity Brokering)**

Configure Google e/ou GitHub no próprio Keycloak; a API não muda (continua validando tokens do mesmo realm). Use o script:

```bash
GOOGLE_CLIENT_ID=... GOOGLE_CLIENT_SECRET=... ./scripts/configure-social-login.sh
# e/ou
GITHUB_CLIENT_ID=... GITHUB_CLIENT_SECRET=... ./scripts/configure-social-login.sh
```

Callbacks a cadastrar nos provedores:

- Google: `http://localhost:8081/realms/orders/broker/google/endpoint`
- GitHub: `http://localhost:8081/realms/orders/broker/github/endpoint`

O script cria/atualiza os provedores via `kcadm.sh` dentro do container. Ele foi validado localmente com credenciais fictícias (provedores criados no realm); o handshake real com Google/GitHub depende de credenciais válidas e não foi executado neste ambiente. Em produção, configure por IaC/Admin API com segredos gerenciados e restrinja os redirect URIs.

### 4.3 Modo alternativo: autenticação própria (trilha didática)

```bash
./mvnw quarkus:dev -Dquarkus.profile=own-auth
```

Nesse perfil o tenant OIDC é desligado, o mecanismo de sessão própria é ativado e o envio de e-mail usa o Mailpit (`localhost:1025`). Os endpoints OIDC não são necessários.

Fluxo mínimo:

```bash
# 1. Cadastrar (e-mail de verificação vai para o Mailpit em http://localhost:8025)
curl -s -X POST http://localhost:8080/api/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"maria@example.com","name":"Maria Silva","password":"StrongPass123!"}'

# 2. Extrair o token do e-mail de verificação e confirmar
curl -s -X POST http://localhost:8080/api/auth/verify-email -H 'Content-Type: application/json' \
  -d '{"token":"<token-do-email>"}'

# 3. Login: devolve o cookie orders_session (HttpOnly; SameSite=Lax)
curl -s -i -c cookies.txt -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"maria@example.com","password":"StrongPass123!"}'

# 4. Sessão autenticada
curl -s -b cookies.txt http://localhost:8080/api/auth/me
curl -s -b cookies.txt http://localhost:8080/api/me

# 5. Recuperação de senha (link chega no Mailpit)
curl -s -X POST http://localhost:8080/api/auth/password/forgot -H 'Content-Type: application/json' \
  -d '{"email":"maria@example.com"}'
curl -s -X POST http://localhost:8080/api/auth/password/reset -H 'Content-Type: application/json' \
  -d '{"token":"<token-do-email>","newPassword":"NewStrongPass456!"}'
```

Novos usuários recebem o papel `customer`. Para experimentar operações administrativas nesse modo, atribua um papel diretamente no banco (não há endpoint público de promoção):

```sql
INSERT INTO auth_user_roles (user_id, role)
SELECT id, 'admin' FROM auth_users WHERE email_normalized = 'admin@example.com'
ON CONFLICT DO NOTHING;
```

Os papéis são recarregados a cada requisição autenticada; faça novo login ou reutilize a sessão para obter o novo papel.

### 4.4 Produção e Docker

```bash
./mvnw package
docker build -t orders-api:local .    # multi-stage, usuário não-root (uid 1001)

DB_URL='jdbc:postgresql://localhost:5432/orders' \
DB_USER='orders' \
DB_PASSWORD='orders' \
REDIS_HOSTS='redis://localhost:6379' \
KAFKA_BOOTSTRAP_SERVERS='localhost:9092' \
OIDC_AUTH_SERVER_URL='http://localhost:8081/realms/orders' \
PAYMENT_WEBHOOK_SECRET='troque-em-producao' \
MAIL_HOST='localhost' MAIL_PORT='1025' MAIL_START_TLS='OPTIONAL' \
java -jar target/quarkus-app/quarkus-run.jar
```

Variáveis obrigatórias no perfil `prod`: `DB_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_HOSTS`, `KAFKA_BOOTSTRAP_SERVERS`, `OIDC_AUTH_SERVER_URL`, `PAYMENT_WEBHOOK_SECRET`. Opcionais: `OIDC_CLIENT_ID` (padrão `orders-api`), `OIDC_AUDIENCE` (padrão `orders-api`), `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_START_TLS`, `HTTP_PORT`, `OTEL_ENABLED`, `IDEMPOTENCY_TTL`, `OBSERVABILITY_DEV_ENABLED`.

> No perfil `prod`, o Swagger UI fica desabilitado por padrão (habilite com `QUARKUS_SWAGGER_UI_ALWAYS_INCLUDE=true` se necessário); o OpenAPI continua disponível em `/q/openapi`.

### 4.5 Parar os serviços

```bash
docker compose down      # mantém volumes
docker compose down -v   # remove volumes (ambiente limpo)
```

---

## 5. Autenticação e autorização

### 5.1 Opção C: dois modos, um contrato de autorização

Os dois modos produzem a mesma `SecurityIdentity` do Quarkus Security com papéis e atributos, então os recursos de negócio usam as mesmas anotações (`@RolesAllowed`) e o mesmo provisionamento de cliente (`CurrentCustomerService`):

- **OIDC (padrão em dev/prod)**: `quarkus-oidc` valida assinatura via JWKS, `iss`, `aud` (`orders-api`) e `exp`; os papéis vêm de `realm_access/roles`; os claims `sub`, `email`, `name` são lidos do `JsonWebToken` e o cliente é provisionado por `(provider="oidc", subject=sub)`.
- **Auth própria (perfil `own-auth` e testes padrão)**: `OwnSessionAuthenticationMechanism` lê o cookie `orders_session`, resolve o hash no banco e monta a `SecurityIdentity` com atributos `auth_provider=own`, `sub=<userId>`, `email`, `name` e papéis de `auth_user_roles`.
- **Testes**: usam `@TestSecurity` para os testes de negócio; `AuthApiTest` exercita o fluxo real de sessão própria e `OidcKeycloakTest` sobe um Keycloak real via Dev Services com o mesmo realm.

Matriz de autorização:

| Endpoint | Acesso |
|---|---|
| `GET /api/products`, `GET /api/products/{id}`, `GET /api/products/{id}/stock` | Público |
| `POST/PUT/DELETE /api/products`, `PUT .../stock` | `admin`, `operator` |
| `GET .../stock/movements` | `admin`, `operator`, `analyst` |
| `POST /api/orders` | `customer`, `admin` |
| `GET /api/orders/**`, `POST /api/orders/{id}/cancel`, `GET /api/orders/{id}/payment` | `customer`, `support`, `admin` — cliente só enxerga os próprios pedidos; `admin`/`support` enxergam todos |
| `GET /api/reports/**` | `admin`, `analyst` |
| `POST /api/admin/dlq/replay` | `admin` |
| `POST /api/payments/webhook` | Público, autenticado por HMAC-SHA256 (`X-Signature`) |
| `/api/auth/**` | Público quando auth própria habilitada; `404 AUTH_MODE_DISABLED` no modo OIDC |

Pedidos e pagamentos de outro cliente retornam `404 ORDER_NOT_FOUND`/`PAYMENT_NOT_FOUND` (não `403`), evitando revelar a existência do recurso.

### 5.2 Autenticação própria: detalhes

Endpoints (`/api/auth`):

| Método | Caminho | Descrição |
|---|---|---|
| POST | `/register` | Cria usuário `PENDING_VERIFICATION` (papel `customer`) e envia verificação. `409 EMAIL_ALREADY_REGISTERED` se existir |
| POST | `/verify-email` | Ativa a conta com token de uso único |
| POST | `/resend-verification` | Reenvia verificação; resposta `202` sempre genérica |
| POST | `/login` | Valida senha; define cookie `orders_session` (`HttpOnly`, `SameSite=Lax`, `Secure` em prod) |
| POST | `/logout`, `/logout-all` | Revoga a sessão atual ou todas as sessões do usuário |
| GET | `/me` | Dados do usuário autenticado |
| POST | `/password/forgot` | `202` sempre genérico; envia link de redefinição se a conta existir |
| POST | `/password/reset` | Redefine com token de uso único; revoga todas as sessões |
| POST | `/password/change` | Exige senha atual; revoga todas as sessões (é preciso logar novamente) |

Controles implementados:

- **Senhas**: Argon2id (BouncyCastle), 19 MiB, 2 iterações, p=1, salt de 16 bytes, hash de 32 bytes, formato PHC; comparação em tempo constante; hash descartável para equalizar o tempo quando o e-mail não existe.
- **Política**: 12–128 caracteres, ao menos uma letra e um número, sem conter e-mail ou nome.
- **Tokens**: 256 bits aleatórios; apenas SHA-256 é persistido (`auth_sessions.token_hash`, `auth_one_time_tokens.token_hash`); uso único e expiração (verificação 24 h, reset 15 min — configuráveis).
- **Sessões**: opacas, TTL de 8 h (`app.auth.session-ttl`), revogação individual ou total.
- **Bloqueio**: 5 falhas consecutivas bloqueiam a conta por 15 min (`423 ACCOUNT_LOCKED`).
- **Rate limit** no Redis (janela fixa por chave com hash do identificador): forgot por e-mail (5/15 min) e por IP (20/15 min), login por IP (30/15 min); em testes, forgot por e-mail = 2 para exercitar `429`. Falha do Redis → fail-open com aviso.
- **Auditoria** em `audit_events` (transação própria `REQUIRES_NEW` para registrar até falhas de login): cadastro, verificação, login sucesso/falha/bloqueio, logout, pedidos de reset, reset concluído, troca de senha.
- **Enumeração**: forgot e resend sempre `202` e mesma mensagem; login inválido sempre `401 INVALID_CREDENTIALS`.
- O módulo próprio **não** é um authorization server OAuth2 e não implementa login social; OAuth/OIDC e federação ficam no Keycloak.

Configurações relevantes: `app.auth.*` em `application.properties` (TTL de sessão/tokens, limite de falhas, janela de bloqueio, URLs de verificação/reset, limites de rate limit, cookie).

### 5.3 Verificação de autenticação

- **Keycloak**: o realm foi importado no Compose e no Keycloak Dev Services; tokens de `customer` continham `aud=orders-api` e `realm_access.roles=["customer"]`; `OidcKeycloakTest` (3 testes) validou 401 sem token, 403 por papel, 404 para pedido/pagamento de outro cliente, isolamento de listagem, papéis de `operator`/`admin`, Client Credentials do `orders-service` e endpoints de auth própria desabilitados (`404 AUTH_MODE_DISABLED`).
- **Recuperação de senha do Keycloak**: verificada manualmente de ponta a ponta com Keycloak + Mailpit — `execute-actions-email` gerou o e-mail, o link foi aberto, a nova senha foi definida, a senha antiga passou a falhar e a nova autenticou. O assunto padrão do e-mail está em inglês.
- **Auth própria**: `AuthApiTest` (6 testes) cobre cadastro, verificação por e-mail (MockMailbox), login/cookie, sessão, logout, reset com revogação de sessões, token reutilizado, política de senha, rate limit, bloqueio e troca de senha. O fluxo também foi verificado em modo dev com SMTP real no Mailpit.

---

## 6. Domínio: pedidos, estoque, pagamentos e notificações

### 6.1 Ciclo de vida do pedido

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /api/orders (+ outbox order.created)
    PENDING --> PAYMENT_PENDING: estoque reservado (consumidor order.created)
    PENDING --> REJECTED: estoque insuficiente
    PENDING --> CANCELLED: cancelamento antes da reserva
    PAYMENT_PENDING --> CONFIRMED: pagamento aprovado + consumo da reserva
    PAYMENT_PENDING --> REJECTED: pagamento recusado + liberação da reserva
    PAYMENT_PENDING --> CANCELLED: cancelamento + liberação da reserva
    PAYMENT_PENDING --> EXPIRED: prazo da reserva vencido
    CONFIRMED --> [*]
    REJECTED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
```

Toda transição é registrada em `order_status_history` (`from_status`, `to_status`, `reason`, `changed_by`, `changed_at`) e exposta em `GET /api/orders/{id}/history`. As transições são métodos da entidade `Order` e só ocorrem sob lock pessimista da linha do pedido (`SELECT ... FOR UPDATE`), serializando pagamento, cancelamento, expiração e consumo de eventos.

### 6.2 Fluxo completo de um pedido

```mermaid
flowchart LR
    C[Cliente autenticado] -->|POST /api/orders<br/>Idempotency-Key opcional| API[Orders API]
    API -->|1. transação: pedido PENDING + itens + histórico| PG[(PostgreSQL)]
    API -->|1. transação: outbox order.created| PG
    OP[OutboxPublisher] -->|2. claim + publica key=orderId| K1[(Kafka order-events)]
    PG --> OP
    K1 --> S[OrderSettlementService]
    S -->|3. reserva estoque + PAYMENT_PENDING + outbox payment.requested| PG
    OP -->|4. publica| K2[(Kafka payment-events)]
    K2 --> PS[PaymentEventsConsumer]
    PS -->|5. mock auto-aprova ou aguarda webhook| PAY[(payments)]
    PS -->|5. outbox payment.approved/declined| PG
    OP -->|6. publica resultado| K2
    K2 --> OR[OrderPaymentResultService]
    OR -->|7. consome/libera reserva + CONFIRMED/REJECTED| PG
    S -.->|falha após retries| DLQ[(DLQ)]
    PS -.->|falha após retries| DLQ
```

Etapas:

1. `POST /api/orders` (cliente autenticado): valida produtos ativos, quantidades, duplicidade e faz pré-checagem de estoque sem lock; calcula preços/total no servidor; grava pedido `PENDING`, itens, histórico e evento `order.created` na mesma transação. Resposta `201 PENDING`.
2. O publicador do Outbox envia `order.created` (chave = `orderId`) para `order-events`.
3. O consumidor `order.created` registra `processed_events`, bloqueia o pedido, reserva estoque (tudo ou nada) e:
   - se reservar: pedido vira `PAYMENT_PENDING`, grava `payment.requested` no Outbox e enfileira e-mail “Pedido recebido”;
   - se faltar estoque: pedido vira `REJECTED`, nenhuma reserva é feita e enfileira e-mail de recusa.
4. `payment.requested` chega em `payment-events`; o consumidor cria a cobrança (`payments`).
   - Com `app.payment.mock-auto-approve=true` (padrão em dev/test), o gateway simulado aprova na hora e grava `payment.approved` no Outbox.
   - Com `false` (testes de pagamento manual), a cobrança fica `PENDING` até webhook, cancelamento ou expiração.
5. `payment.approved` → consome a reserva (baixa saldo físico e reservado), pedido vira `CONFIRMED`, enfileira e-mail de confirmação. `payment.declined` → libera a reserva, pedido vira `REJECTED` com o motivo, enfileira e-mail de recusa.
6. Em qualquer ponto, o pedido em `PENDING`/`PAYMENT_PENDING` pode ser cancelado; em `PAYMENT_PENDING` as reservas são liberadas e um evento `payment.cancel-requested` cancela a cobrança pendente. Reservas vencidas são varridas pelo `OrderExpiryJob` (a cada `app.payment.reservation-sweep-interval`), que libera estoque, marca `EXPIRED` e solicita o cancelamento da cobrança.

**Limitação conhecida da saga**: se o pagamento for aprovado no gateway e, pouco antes do processamento de `payment.approved`, o pedido for cancelado/expirado, o resultado é ignorado e o pedido permanece `CANCELLED`/`EXPIRED`; **não há estorno automático** no gateway simulado. Em produção, trate `payment.approved` para pedido encerrado como evento de reembolso.

### 6.3 Estoque: saldo, reservas e ledger

- `inventory.quantity` = saldo físico; `inventory.reserved_quantity` = reservado; disponível = `quantity - reserved_quantity` (`CHECK reserved <= quantity`).
- `stock_reservations`: uma linha por `(order_id, product_id)`, status `ACTIVE → CONSUMED | RELEASED`, `expires_at` (padrão 15 min).
- `stock_movements` (ledger imutável): `RESTOCK` (entrada inicial/reposição), `ADJUST` (redução manual), `RESERVE`, `CONSUME`, `RELEASE`.
- Reserva (`tryReserve`): bloqueia todas as linhas de estoque em ordem crescente de `product_id`, valida **todos** os itens pelo disponível e só então reserva todos; se algum faltar, nada é alterado. Testes de concorrência confirmam que dois pedidos de 4 unidades sobre estoque 5 resultam em um `PAYMENT_PENDING` (reservado 4) e um `REJECTED`, com disponível 1.
- Consumo (`consumeReservations`): baixa física e reservada, marca reservas `CONSUMED`, registra `CONSUME`.
- Liberação (`releaseReservations`): reduz apenas o reservado, marca `RELEASED`, registra `RELEASE`. É idempotente quando não há reservas ativas.
- `PUT /api/products/{id}/stock` define o saldo físico; se o novo saldo ficar abaixo do reservado retorna `409 STOCK_BELOW_RESERVED`; a diferença gera `RESTOCK` (aumento) ou `ADJUST` (redução).
- `GET /api/products/{id}/stock` retorna `quantity`, `reservedQuantity`, `availableQuantity`, `updatedAt`; `GET /api/products/{id}/stock/movements` lista o ledger.

### 6.4 Pagamentos

- Tabela `payments` (`PENDING → APPROVED | DECLINED | CANCELLED`), uma por pedido; provedor `mock`.
- **Autoaprovação** (`app.payment.mock-auto-approve=true`): usada em dev e no fluxo padrão de testes; o resultado é publicado via Outbox (`payment.approved`).
- **Webhook** `POST /api/payments/webhook`: corpo `{"paymentId":"...","status":"APPROVED|DECLINED","gatewayTransactionId":"...","reason":"..."}`; assinatura `X-Signature` = HMAC-SHA256(hex) do corpo bruto com `app.payment.webhook-secret`, comparada em tempo constante. Assinatura inválida → `401 INVALID_SIGNATURE`; mesma resposta reenviada é idempotente (`200`); resultado diferente para pagamento já finalizado → `409 PAYMENT_ALREADY_FINAL`.
- `GET /api/orders/{id}/payment`: cliente vê o próprio; admin/support veem qualquer um.
- `payment.cancel-requested` cancela cobrança ainda `PENDING` (não altera `APPROVED`/`DECLINED`).
- `payment-events` tem seu próprio consumidor com `@Retry(maxRetries=3, delay=300)` e DLQ em `payment-events-dlq`.

### 6.5 Notificações por e-mail

- `email_outbox` funciona como fila transacional interna: a linha é gravada na mesma transação da mudança de estado (pedido recebido, confirmado, recusado, cancelado, expirado).
- `EmailOutboxDispatcher` drena a fila a cada 1 s, com backoff exponencial e até 5 tentativas; depois marca `FAILED`. Em dev usa Mailpit; nos testes, `MockMailbox`; a API de autenticação envia seus próprios e-mails via `AuthEmailService` (também com MockMailbox/Mailpit).
- Nenhum token ou senha é logado; os corpos de e-mail não aparecem nos logs.

### 6.6 Idempotência, cursor e histórico

- **`Idempotency-Key`** (opcional, até 100 caracteres) em `POST /api/orders`: chave por cliente + hash do corpo em `idempotency_keys`, gravada na mesma transação do pedido. Repetição com mesmo corpo devolve o mesmo pedido (`201`, header `Idempotent-Replayed: true`); corpo diferente → `409 IDEMPOTENCY_KEY_REUSED`; se a transação original falhar, a chave sofre rollback. TTL padrão 24 h (`app.idempotency.ttl`).
- **Feed por cursor**: `GET /api/orders/feed?limit=&cursor=&status=` usa keyset `(created_at DESC, id DESC)`, estável com inserções concorrentes; retorna `{content, nextCursor, hasNext}`. A paginação offset continua disponível em `GET /api/orders`.
- **Histórico**: `GET /api/orders/{id}/history`.

---

## 7. Referência da API

### 7.1 Produtos e estoque

| Método | Caminho | Descrição |
|---|---|---|
| POST | `/api/products` | Cria produto + estoque inicial (`201` + `Location`) |
| GET | `/api/products/{id}` | Consulta produto (cache-aside) |
| GET | `/api/products?page=&size=&category=&active=` | Lista paginada (categoria case-insensitive) |
| PUT | `/api/products/{id}` | Atualiza dados cadastrais e invalida cache |
| DELETE | `/api/products/{id}` | Desativa (soft delete, idempotente) e invalida cache |
| GET | `/api/products/{id}/stock` | Saldo físico, reservado e disponível |
| PUT | `/api/products/{id}/stock` | Define saldo físico (`admin`/`operator`) |
| GET | `/api/products/{id}/stock/movements` | Ledger de movimentos (`admin`/`operator`/`analyst`) |

```bash
curl -s -X POST http://localhost:8080/api/products -H 'Content-Type: application/json' \
  -d '{"name":"Notebook 14","description":"Notebook didático","category":"informatica","price":3500.00,"initialStock":10}'
```

### 7.2 Pedidos e pagamentos

| Método | Caminho | Descrição |
|---|---|---|
| POST | `/api/orders` | Cria pedido (`Idempotency-Key` opcional) |
| GET | `/api/orders/{id}` | Consulta pedido com itens |
| GET | `/api/orders/{id}/history` | Histórico de transições |
| POST | `/api/orders/{id}/cancel?reason=` | Cancela em `PENDING`/`PAYMENT_PENDING` |
| GET | `/api/orders?page=&size=&status=` | Listagem offset |
| GET | `/api/orders/feed?limit=&cursor=&status=` | Listagem por cursor |
| GET | `/api/orders/{id}/payment` | Cobrança do pedido |
| POST | `/api/payments/webhook` | Webhook HMAC do gateway |
| POST | `/api/admin/dlq/replay?sourceTopic=&limit=` | Replay de DLQ (`admin`) |

```bash
# Criar pedido (com token OIDC; no modo own-auth use -b cookies.txt)
curl -s -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: pedido-123' \
  -d '{"region":"SUDESTE","items":[{"productId":"<id>","quantity":2}]}'

# Acompanhar (o pedido percorre PENDING -> PAYMENT_PENDING -> CONFIRMED)
curl -s http://localhost:8080/api/orders/<order-id> -H "Authorization: Bearer $TOKEN"
curl -s http://localhost:8080/api/orders/<order-id>/history -H "Authorization: Bearer $TOKEN"

# Cancelar
curl -s -X POST 'http://localhost:8080/api/orders/<order-id>/cancel?reason=Desisti' \
  -H "Authorization: Bearer $TOKEN"
```

Exemplo de webhook assinado:

```bash
BODY='{"paymentId":"<payment-id>","status":"DECLINED","gatewayTransactionId":null,"reason":"Cartão recusado"}'
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac 'dev-webhook-secret-change-me' -hex | sed 's/^.* //')
curl -s -X POST http://localhost:8080/api/payments/webhook \
  -H 'Content-Type: application/json' -H "X-Signature: $SIG" -d "$BODY"
```

### 7.3 Clientes e autenticação própria

| Método | Caminho | Descrição |
|---|---|---|
| GET | `/api/me` | Perfil do cliente atual (OIDC ou auth própria) |
| POST | `/api/auth/register`, `/verify-email`, `/resend-verification` | Cadastro e verificação |
| POST | `/api/auth/login`, `/logout`, `/logout-all` | Sessões próprias |
| GET | `/api/auth/me` | Usuário do módulo próprio |
| POST | `/api/auth/password/forgot`, `/reset`, `/change` | Recuperação e troca de senha |

### 7.4 Relatórios

Todos consideram **somente pedidos `CONFIRMED`**, atribuídos a `confirmed_at`, período `[from, to)` com instantes ISO-8601 (UTC para agrupamento). `from`/`to` obrigatórios; `from < to`.

| Método | Caminho | Parâmetros |
|---|---|---|
| GET | `/api/reports/top-products` | `from`, `to`, `page`, `size` — ordena por faturamento desc, `product_id` asc |
| GET | `/api/reports/revenue` | `from`, `to`, `granularity=day\|month`, `page`, `size` |
| GET | `/api/reports/average-ticket` | `from`, `to`, `region` (opcional) |

```bash
curl -s 'http://localhost:8080/api/reports/top-products?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z' \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Sem dados: listas vazias com `totalElements=0`, `totalPages=0`; ticket médio com `orderCount=0` e valores `0.00`. `averageTicket` é arredondado para 2 casas (`HALF_UP`).

### 7.5 Erros, paginação e correlação

- Erros usam envelope único: `{timestamp, status, code, message, path, requestId, details?}`. `details` traz `{field, message}` (ex.: `items[0].quantity`).
- Códigos comuns: `VALIDATION_ERROR`, `INVALID_PARAMETER`, `MALFORMED_REQUEST`, `UNAUTHORIZED`, `FORBIDDEN`, `*_NOT_FOUND`, `INSUFFICIENT_STOCK`, `STOCK_BELOW_RESERVED`, `PRODUCT_INACTIVE`, `DUPLICATE_PRODUCT_ITEM`, `IDEMPOTENCY_KEY_REUSED`, `ORDER_NOT_CANCELLABLE`, `INVALID_CREDENTIALS`, `ACCOUNT_LOCKED`, `EMAIL_NOT_VERIFIED`, `RATE_LIMIT_EXCEEDED`, `PAYMENT_ALREADY_FINAL`, `INVALID_SIGNATURE`, `AUTH_MODE_DISABLED`, `INTERNAL_ERROR`.
- Paginação offset: `page` (base 0), `size` 1..100, envelope `{content, page, size, totalElements, totalPages, first, last}`.
- `X-Request-Id`: aceito (se `[A-Za-z0-9._-]{1,64}`) ou gerado; devolvido no header, no corpo de erro e no MDC dos logs.

---

## 8. Arquitetura e dados

Pacotes em `src/main/java/com/example/orders` (regras verificadas por `ArchitectureTest`/ArchUnit):

| Pacote | Responsabilidade |
|---|---|
| `common` | erros, paginação, parsing de parâmetros, `X-Request-Id`, `Clock`, config de cache |
| `auth` | autenticação própria (entidades, Argon2id, sessões, tokens, e-mails, rate limit, mecanismo HTTP, recurso REST) |
| `customer` | `Customer`, provisionamento JIT por identidade, `/api/me` |
| `audit` | `AuditWriter` (`REQUIRES_NEW`) e `AuditService` |
| `product` | entidade, repositório, cache Redis, serviço, recurso |
| `inventory` | saldo/reservas/ledger, reserva e consumo atômicos, recurso |
| `order` | pedido, itens, histórico, criação idempotente, settlement, resultado de pagamento, expiração, recurso |
| `payment` | cobrança, consumidor de `payment-events`, webhook, consulta |
| `notification` | `email_outbox` e dispatcher |
| `outbox` | writer, repositório, publisher agendado, backoff, config |
| `messaging` | `processed_events`, replay de DLQ, **contratos de eventos de pagamento** (`messaging.event`) compartilhados entre `order` e `payment` |
| `reporting` | consultas SQL nativas e DTOs |
| `security` (implícito em `auth`/`customer`) | identidade e papéis |

Dependências entre módulos são acíclicas: eventos compartilhados entre `order` e `payment` ficam em `messaging.event`; `reporting` só depende de `common`; `inventory`, `outbox` e `notification` não dependem de domínios de negócio.

### Migrations Flyway (`src/main/resources/db/migration`)

| Versão | Conteúdo |
|---|---|
| `V1__create_schema.sql` | `products`, `inventory`, `orders`, `order_items`, `outbox_events`, `processed_events`, constraints e índices |
| `V2__customers_and_auth.sql` | `customers`; `orders.customer_id` (expandir → backfill de cliente legado → `NOT NULL`); `auth_users`, `auth_user_roles`, `auth_sessions`, `auth_one_time_tokens`, `audit_events` |
| `V3__orders_inventory_payments_notifications.sql` | novos status do pedido; `order_status_history`; `inventory.reserved_quantity`; `stock_reservations`; `stock_movements`; `payments`; `email_outbox`; `idempotency_keys`; `dlq_replays` |
| `V4__align_auth_token_hash_types.sql` | `token_hash` de `CHAR(64)` para `VARCHAR(64)` (alinhamento com o mapeamento JPA) |

Valores monetários usam `BigDecimal` e `NUMERIC`; nunca `float`/`double`. Hibernate não gera DDL (`schema-management.strategy=none`); as migrations são a fonte de evolução.

---

## 9. Outbox, Kafka, idempotência e DLQ

### 9.1 Canais e tópicos

| Canal | Direção | Tópico | Consumidor/grupo |
|---|---|---|---|
| `order-events-out` / `order-events-in` | saída/entrada | `order-events` | `order-service` (3 partições) |
| `payment-events-out` / `payment-events-in` | saída/entrada | `payment-events` | `payment-service` (3 partições) |
| DLQs | produtores internos | `order-events-dlq`, `payment-events-dlq` | — |

O `OutboxPublisher` roteia por `event_type`: prefixo `payment.` → `payment-events-out`; demais (`order.created`) → `order-events-out`. A chave Kafka é o `aggregate_id` (id do pedido), preservando ordem por pedido na partição.

### 9.2 Publicação confiável

- `claimBatch`: transação curta com `FOR UPDATE SKIP LOCKED`, marca `PROCESSING` e `locked_until = now + lease` (30 s); recupera `PROCESSING` cujo lease expirou.
- Envio fora da transação; `markPublished` ou `markFailed` (attempts+1, `last_error`, `available_at = now + backoff` exponencial 1 s → 60 s) em nova transação curta.
- `OutboxPublisher` usa `Instance<MutinyEmitter<String>>` resolvido sob demanda (evita erro se o scheduler disparar antes de o canal conectar) e para de iniciar ciclos no `ShutdownEvent`.
- Em falha de um evento, os demais já reivindicados no lote voltam para `PENDING` com backoff.

### 9.3 Consumidores idempotentes

- `OrderEventsConsumer` (`order.created`) → `OrderSettlementService.handle`.
- `PaymentEventsConsumer` (`payment.requested`, `payment.approved`, `payment.declined`, `payment.cancel-requested`) → `PaymentService.handleRequested`, `OrderPaymentResultService.handle`, `PaymentService.cancelPendingForOrder`.
- Ambos usam `@Incoming`, `@Blocking`, `@Retry(maxRetries=3, delay=300)` e `failure-strategy=dead-letter-queue`. O método do consumidor não é transacional; cada tentativa chama um método `@Transactional` próprio.
- Idempotência: `processed_events (event_id, consumer_name)` com `INSERT ... ON CONFLICT DO NOTHING` na **mesma transação** do efeito (`order-settlement`, `payment-requested`, `order-payment-result`). Se o processamento falhar, o rollback remove o registro e o evento pode ser reprocessado.
- Transições de estado também são naturalmente idempotentes por status (pedido fora de `PENDING`/`PAYMENT_PENDING` é ignorado, retornando `ALREADY_SETTLED`/`IGNORED`).

### 9.4 Garantias reais

| Etapa | Garantia |
|---|---|
| Pedido + eventos no Outbox | Atômica (mesma transação PostgreSQL) |
| Publicador → Kafka | **At-least-once** (sem transações Kafka/EOS); queda após ack e antes de `PUBLISHED` reenvia após o lease |
| Kafka → consumidores | **At-least-once** (offset confirmado após processamento) |
| Efeitos | **No máximo uma vez por `eventId`** por consumidor (idempotência transacional); eventos diferentes para pedido já finalizado não têm efeito |
| Falhas persistentes | Após 3 retries (4 tentativas), registro vai para a DLQ e o offset é confirmado |

> Não existe “exactly-once” fim a fim. O que há é entrega at-least-once com consumidores idempotentes, resultando em efeito único por `eventId` para este banco. Efeitos externos (gateway de pagamento, e-mail) não participam dessa transação — por isso o webhook é idempotente e o gateway simulado é local.

### 9.5 O que acontece quando broker ou consumidor fica indisponível

- **Kafka fora na criação do pedido**: a API não depende do Kafka; pedido e Outbox são confirmados no PostgreSQL e a resposta é `201 PENDING`. O publicador falha no envio, registra `attempts`/`last_error` e agenda backoff; quando o broker volta, publica. Nenhum evento é perdido.
- **Queda do publicador entre claim e confirmação**: o lease expira e o evento é reivindicado de novo; pode haver duplicata, absorvida pela idempotência.
- **Consumidor fora**: mensagens ficam retidas nos tópicos; pedidos permanecem `PENDING`/`PAYMENT_PENDING`; ao voltar, o grupo retoma do offset confirmado. O `/q/health/ready` inclui os canais Kafka e fica `DOWN` se o broker/canal não estiver pronto. Retenção do tópico menor que a parada pode causar perda — monitore lag/retenção em produção.
- **Erro transitório no consumidor**: retry em nova transação; persistindo, DLQ.
- **Mensagem inválida**: também é retentada (o retry não distingue o tipo) e termina na DLQ, sem travar o consumo.

### 9.6 Replay de DLQ

`POST /api/admin/dlq/replay?sourceTopic=order-events-dlq|payment-events-dlq&limit=10` (`admin`):

- consome a DLQ do início até os offsets existentes no momento da chamada, republica cada registro ainda não replayed no tópico original (preservando a chave) e grava `(source_topic, partition, record_offset)` em `dlq_replays`;
- uma segunda chamada não reenviará os mesmos offsets; uma queda entre publicar e gravar pode duplicar (absorvido pela idempotência dos consumidores);
- o registro reenviado segue o fluxo normal (ex.: um `order.created` válido leva o pedido a `PAYMENT_PENDING → CONFIRMED`);
- **não há interface de inspeção/edição da DLQ**; mensagens envenenadas precisam ser corrigidas por outro meio e reenviadas ao tópico original.

`DlqReplayTest` (perfil com broker isolado) valida: replay de um evento válido → pedido confirmado; segunda chamada → `replayed=0`; tópico inválido → `400`.

---

## 10. Cache Redis (catálogo)

- Chaves: `orders:catalog:product:{id}` e `orders:catalog:list:v{versao}:p{pagina}:s{tamanho}:{hash}` (versão em `orders:catalog:version`, incrementada em create/update/delete; `hash` = SHA-256 curto da consulta normalizada).
- Fluxo cache-aside: Redis → PostgreSQL em miss/inválido/indisponível → preenche Redis com TTL (`app.cache.product-ttl`, padrão 5 min).
- Invalidação: update/delete removem a chave do produto e incrementam a versão (todas as listagens são invalidadas logicamente); create incrementa a versão. Estoque não invalida o catálogo porque `ProductResponse` não contém estoque.
- Falha do Redis é logada e a leitura segue para o PostgreSQL (o cache é acelerador, não fonte de verdade).
- Contadores Prometheus: `cache_requests_total{cache="catalog",result="hit|miss"}`.
- Testes: `ProductApiTest` (miss, hit via alteração direta no banco, invalidação em update/desativação, cache de listagem) e `ProductCacheExpiryTest` (TTL real de 2 s com Awaitility).

Demonstração manual:

```bash
docker exec orders-redis redis-cli --scan --pattern 'orders:*'
docker exec orders-redis redis-cli TTL orders:catalog:product:<id>
docker exec orders-postgres psql -U orders -d orders \
  -c "UPDATE products SET name = 'Nome direto no banco' WHERE id = '<id>';"
curl -s http://localhost:8080/api/products/<id>        # ainda mostra o nome antigo (cache hit)
curl -s -X PUT http://localhost:8080/api/products/<id> -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -d '{"name":"Nome novo","category":"informatica","price":10.00}'
curl -s http://localhost:8080/api/products/<id>        # mostra "Nome novo" (cache invalidado)
```

Limitações: sem lock distribuído/single-flight (cache stampede); invalidação ocorre antes do commit (se o Redis estiver indisponível, a entrada antiga pode sobreviver até o TTL); chaves antigas de listagem expiram pelo TTL.

---

## 11. Relatórios com SQL nativo e `EXPLAIN ANALYZE`

`ReportQueries` usa `EntityManager.createNativeQuery(sql)`:

- todos os valores variáveis são parâmetros vinculados (`:from`, `:to`, `:limit`, `:offset`, `:granularity`, `:region`); `granularity` é validada para enum antes de virar parâmetro de `date_trunc`; para `region` há duas consultas estáticas (com/sem filtro);
- mapeamento explícito de `Object[]` para records DTO, sem carregar entidades;
- `top-products` e `revenue` têm consulta de contagem e paginação; `average-ticket` é uma linha agregada;
- apenas `status='CONFIRMED'` e `confirmed_at` no intervalo `[from, to)`;
- agrupamento por `date_trunc(:granularity, confirmed_at AT TIME ZONE 'UTC')`;
- ordenação determinística: faturamento desc + `product_id` asc (o PostgreSQL ordena UUID por bytes sem sinal, equivalente à ordem lexicográfica do hexadecimal); período asc.

Testes (`ReportingApiTest`) cobrem: top produtos com paginação/contagem, desempate por UUID, limites inclusivo/exclusivo, faturamento por dia e mês, ticket médio geral/por região, região inexistente, tentativa de injeção SQL tratada como literal, ausência de dados, pedidos PENDING/REJECTED ignorados e validações de parâmetros.

**Inspecionando o plano**

1. Logue o SQL do Hibernate com `QUARKUS_HIBERNATE_ORM_LOG_SQL=true ./mvnw quarkus:dev`.
2. No PostgreSQL:

```sql
PREPARE top_products(timestamptz, timestamptz, int, bigint) AS
SELECT oi.product_id, p.name AS product_name,
       SUM(oi.quantity) AS quantity_sold, SUM(oi.line_total) AS revenue
FROM order_items oi
JOIN orders o ON o.id = oi.order_id
JOIN products p ON p.id = oi.product_id
WHERE o.status = 'CONFIRMED' AND o.confirmed_at >= $1 AND o.confirmed_at < $2
GROUP BY oi.product_id, p.name
ORDER BY SUM(oi.line_total) DESC, oi.product_id ASC
LIMIT $3 OFFSET $4;

EXPLAIN (ANALYZE, BUFFERS, COSTS ON)
EXECUTE top_products('2026-01-01T00:00:00Z', '2027-01-01T00:00:00Z', 20, 0);
```

Plano observado neste ambiente (dados mínimos, após um pedido confirmado), resumido:

```text
Limit (actual time=0.115..0.116 rows=2 loops=1)  Buffers: shared hit=17
  -> Sort (Sort Key: (sum(oi.line_total)) DESC, oi.product_id)
     -> GroupAggregate (Group Key: oi.product_id, p.name)
        -> Sort (Sort Key: oi.product_id, p.name)
           -> Nested Loop
              -> Index Scan using idx_orders_region_confirmed_at on orders o
                 Index Cond: (confirmed_at >= ... AND confirmed_at < ...)
              -> Bitmap Heap Scan on order_items oi ... -> Bitmap Index Scan using idx_order_items_order_id
           -> Index Scan using products_pkey on products p
Planning Time: 1.884 ms   Execution Time: 0.223 ms
```

Como interpretar: `EXPLAIN` estima; `EXPLAIN ANALYZE` executa e mostra linhas/tempo reais; `BUFFERS` mostra páginas em cache (`hit`) e disco (`read`). Compare `rows` estimadas × reais (estatísticas), procure `Seq Scan` em tabelas grandes, ordenações em disco (`external merge Disk`), `Nested Loop` com muitas linhas e filtros tardios. Com poucos dados o planejador pode escolher caminhos de custo baixo; índices importam com volume. **SQL nativo não é automaticamente mais rápido que JPQL** — ambos geram SQL; aqui o ganho é controle sobre recursos do PostgreSQL e projeções enxutas. `EXPLAIN ANALYZE` executa a consulta; para escrita, use dentro de transação com `ROLLBACK`.

Índices relevantes: `idx_orders_confirmed_at` (parcial para `CONFIRMED`), `idx_orders_region_confirmed_at`, `idx_order_items_order_id`, `idx_stock_reservations_active_expires` (parcial), `idx_outbox_status_available`, `idx_outbox_processing_lease` (parcial).

---

## 12. Observabilidade, auditoria e operação

- **Health**: `/q/health` (liveness + readiness), `/q/health/live`, `/q/health/ready` (inclui banco, Redis e canais Kafka), `/q/health/started`.
- **Métricas** (`/q/metrics`, Prometheus): contadores instrumentados no código — `orders_created_total`, `orders_confirmed_total`, `orders_rejected_total{reason}`, `orders_expired_total`, `outbox_published_total`, `outbox_failed_total`, `cache_requests_total{cache,result}`, `auth_login_total{result}`, `auth_password_reset_completed_total`, `payments_processed_total{result}`, `dlq_replayed_total` — além das métricas JVM/HTTP do Quarkus.
- **Prometheus**: `infra/prometheus/prometheus.yml` e `infra/prometheus/alerts.yml` (exemplos de alertas para falha de Outbox, pagamentos recusados, replay de DLQ, 5xx > 2% e aplicação indisponível). Não foram executados com um Prometheus real neste ambiente.
- **OpenTelemetry**: desligado por padrão (`OTEL_ENABLED=false`). Para habilitar com um coletor OTLP: `OTEL_ENABLED=true` e `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT=http://<collector>:4317`. Em dev, `OBSERVABILITY_DEV_ENABLED=true` permite o Dev Service Grafana LGTM do Quarkus (observado subindo; mantido desligado por padrão por baixar ~600 MB). Não foi executada uma exportação de traces para um coletor externo.
- **Logs**: mensagens com IDs, estados e totais; sem e-mails, tokens ou senhas. `X-Request-Id` no MDC (`requestId`).
- **Auditoria**: `audit_events` registra ações de autenticação e de negócio (pedido criado/cancelado/confirmado/rejeitado/expirado, pagamentos, replay de DLQ), em transação própria.
- **LGPD**: minimize PII; defina retenção para `audit_events`, `email_outbox`, `idempotency_keys`, `processed_events`, `outbox_events`; implemente fluxo de eliminação/anonimização de cliente (não incluído).

---

## 13. Testes

```bash
./mvnw test                                        # suíte completa (Docker necessário)
./mvnw test -Dtest=AuthApiTest                     # auth própria real (cookie, MockMailbox)
./mvnw test -Dtest=OidcKeycloakTest                # Keycloak real via Dev Services
./mvnw test -Dtest=ManualPaymentTest               # webhook/cancelamento/expiração
./mvnw test -Dtest=OrderFlowTest                   # fluxo completo OIDC-like + pagamento + e-mail
./mvnw test -Dtest=ArchitectureTest                # regras ArchUnit
```

- Testes de integração usam **serviços reais** via Dev Services (PostgreSQL 17, Redis 8.4, Kafka nativo 4.2.0, Keycloak 26.8.4 no perfil OIDC). Imagens fixadas em `application.properties`.
- Perfis de teste (`QuarkusTestProfile`): `ProductCacheExpiryTest.ShortTtlProfile` (TTL 2 s), `OrderSettlementTest.NoPublisherProfile` (publicador desligado para controlar o avanço), `ManualPaymentTest.ManualPaymentProfile` (`mock-auto-approve=false`), `DlqReplayTest.IsolatedKafkaProfile` (broker não compartilhado), `OidcKeycloakTest.KeycloakProfile` (OIDC habilitado + realm importado).
- `@TestSecurity` é usado apenas nos testes de negócio; autenticação real é exercitada em `AuthApiTest` e `OidcKeycloakTest`.

| Classe | Tipo | Cobertura |
|---|---|---|
| `ApplicationSmokeTest` | integração | health ready, OpenAPI, `/q/metrics`, erro padronizado com `X-Request-Id` |
| `AuthApiTest` | integração | cadastro, verificação, login/cookie, sessão, logout, reset com revogação, reutilização de token, política de senha, rate limit, bloqueio, troca de senha |
| `OidcKeycloakTest` | integração (Keycloak) | tokens reais, audiência/papéis, 401/403, ownership (404), listagem filtrada, M2M, endpoints próprios desabilitados |
| `ProductApiTest` | integração | CRUD de produto/estoque, paginação, validações, cache miss/hit/invalidação |
| `ProductCacheExpiryTest` | integração | expiração real no Redis e releitura do banco |
| `OrderFlowTest` | integração | pedido → 3 eventos no Outbox → `PAYMENT_PENDING` → pagamento → `CONFIRMED`, histórico, estoque, e-mail, listagem, erros |
| `OrderFeaturesTest` | integração | `Idempotency-Key` (replay, conflito, chave longa), feed por cursor, cancelamento `PENDING`, ledger de estoque |
| `OrderSettlementTest` | integração | settlement idempotente, rejeição multi-item sem reserva, evento posterior, duplicata via Kafka, concorrência de reservas, DLQ |
| `ManualPaymentTest` | integração | webhook assinado (aprovação/recusa), assinatura inválida, idempotência, conflito, cancelamento, expiração |
| `DlqReplayTest` | integração | replay único de DLQ e continuação do fluxo, tópico inválido |
| `OutboxRepositoryTest` | integração | claim/lease, recuperação, backoff, truncamento de erro, publicação |
| `ReportingApiTest` | integração | top produtos, faturamento dia/mês, ticket médio, limites, vazio, injeção, validações |
| `OrderDomainTest` | unitário | estado, transições, histórico, totais, validações |
| `InventoryItemTest` | unitário | reservar/consumir/liberar, limites, disponível |
| `OutboxBackoffTest` | unitário | backoff exponencial e teto |
| `RevenueGranularityTest` | unitário | parsing de granularidade |
| `PaginationTest` | unitário | metadados e limites de paginação |
| `ArchitectureTest` | unitário (ArchUnit) | 7 regras: ciclos entre módulos, isolamento de `common`, `reporting`, `inventory`, `auth`, `outbox`, `notification` |

**Resultado verificado neste ambiente** (`./mvnw test`, JDK 21, Docker Desktop):

- **76 testes, 0 falhas, 0 erros, 0 ignorados** — 34 unitários/arquitetura e 42 de integração;
- `./mvnw package` e `docker build -t orders-api:local .` concluídos com sucesso;
- Compose com PostgreSQL, Redis, Kafka, Mailpit e Keycloak saudáveis;
- fluxo OIDC manual validado (token com `aud=orders-api`, papéis corretos, reset de senha real via link do e-mail no Mailpit);
- fluxo `own-auth` em dev validado com SMTP real no Mailpit (cadastro → verificação → login → reset → sessão revogada);
- **jar empacotado em `prod`** validado contra o Compose completo com OIDC/Keycloak e Mailpit: `401` sem token, `403` para customer criando produto, `Idempotency-Key` com replay do mesmo pedido, `PENDING → PAYMENT_PENDING → CONFIRMED`, pagamento `APPROVED` (7000.00), estoque 10 → 8 sem reservas pendentes, relatório de top produtos, 2 e-mails entregues no Mailpit (`Pedido recebido` e `Pagamento aprovado — pedido confirmado`), 3 eventos no Outbox (`order.created`, `payment.requested`, `payment.approved`) publicados e 3 eventos processados;
- **coleção Postman** validada com Newman nos três modos (OIDC, auth própria e pagamentos manuais), sem falhas de asserção;
- `docker compose down -v` executado ao final.

---

## 14. Coleção Postman

Em `postman/`:

- `Orders-Lab.postman_collection.json` — **9 pastas, 143 requisições** com testes automáticos, polling assíncrono, assinatura HMAC-SHA256 de webhooks e extração de tokens no Mailpit; cobre todos os endpoints da API, health/OpenAPI/métricas, erros e autorização.
- `Orders-Lab.postman_environment.json` — ambiente `Orders Lab - Local` (URLs, usuários de demonstração e variáveis dinâmicas).
- `README.md` — instruções de importação, modos de execução e cobertura.

A coleção se adapta por duas variáveis (`appMode` e `manualPayments`), pulando automaticamente as pastas que não pertencem ao modo:

| Modo | Aplicação | Variáveis | Pastas |
|---|---|---|---|
| OIDC/Keycloak (padrão) | `./mvnw quarkus:dev` | `appMode=oidc`, `manualPayments=false` | `00`–`06` |
| Auth própria | `./mvnw quarkus:dev -Dquarkus.profile=own-auth` | `appMode=own-auth` | `00`, `07` |
| Pagamentos manuais | `APP_PAYMENT_MOCK_AUTO_APPROVE=false ./mvnw quarkus:dev` | `manualPayments=true` | `00`, `08` |

```bash
# Exemplo com Newman
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json --reporters cli

# Auth própria
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json --env-var "appMode=own-auth"

# Pagamentos manuais (aplicação com APP_PAYMENT_MOCK_AUTO_APPROVE=false)
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json --env-var "manualPayments=true"
```

Resultado validado com Newman 6.2.3 contra a aplicação real + Compose: OIDC **157 requisições / 196 asserções / 0 falhas**; auth própria **38 / 71 / 0**; pagamentos manuais **452 (inclui polling) / 65 / 0**. A expiração de reserva por tempo e o replay de um evento válido de DLQ permanecem cobertos apenas pelos testes automatizados (não há endpoint para forçá-los pela coleção).

## 15. Entrega, CI e deploy

- **Dockerfile** multi-stage (`maven:3.9.11-eclipse-temurin-21` → `eclipse-temurin:21-jre`), usuário `appuser` (uid 1001), `MaxRAMPercentage`, `ExitOnOutOfMemoryError`. Imagem construída localmente.
- **CI** (`.github/workflows/ci.yml`): JDK 21 + cache Maven, `./mvnw -B verify` (testes com Dev Services) e `docker build`. Não foi executado no GitHub neste ambiente.
- **Kubernetes** (`deploy/k8s/`): Namespace, ConfigMap, Secret de exemplo, Deployment (2 réplicas, probes, `runAsNonRoot`, rootfs somente leitura, preStop), Service, Ingress e HPA; aplicar com `kubectl apply -k deploy/k8s` após trocar imagem/segredos. Os YAMLs foram validados sintaticamente, mas **não foram aplicados em um cluster**.
- **Carga** (`load/order-burst.js`): script k6 de rajada sobre produto com estoque limitado; criar produto, disparar pedidos e conferir que vendidos ≤ estoque e saldo ≥ 0. Não foi executado (k6 não instalado neste ambiente).
- **Login social** (`scripts/configure-social-login.sh`): cria/atualiza provedores Google/GitHub via `kcadm.sh`; validado com credenciais fictícias.

---

## 16. Limitações e próximos exercícios

**Não implementado / não verificado**

- Frontend/BFF (SPA ou cliente web com Authorization Code + PKCE/cookie) não foi construído; a API foi exercitada via curl/RestAssured.
- Sem refund/estorno automático quando um pagamento é aprovado após cancelamento/expiração do pedido.
- Schema registry/Avro e compatibilidade formal de eventos não implementados (eventos são JSON com campos `eventType`).
- Sem réplica de leitura, materialized views ou paginação para relatórios (os relatórios usam índices e paginação limit/offset; medir com volume real).
- Sem pipeline de arquivamento/expurgo para `outbox_events`, `processed_events`, `audit_events`, `email_outbox`, `idempotency_keys` e sessões/tokens expirados.
- Sem métricas de lag do consumidor por partição, sem dashboard Grafana versionado e sem execução de Prometheus/alertas/OTel collector neste ambiente.
- Keycloak em Compose usa `start-dev`/H2, `sslRequired=none`, Direct Access Grants habilitado em `orders-web` e segredos de exemplo; nada disso vale para produção.
- Sem login social no módulo de auth própria; OAuth/OIDC é responsabilidade do Keycloak.
- Sem MFA no módulo próprio (MFA/WebAuthn podem ser configurados no Keycloak).
- Testes de carga, caos (derrubar broker/consumidor em execução), imagem nativa e deploy em Kubernetes não foram executados.
- A imagem Docker foi construída com sucesso, mas o container da imagem não foi executado contra o Compose; o jar empacotado em `prod` foi executado e validado de ponta a ponta contra o Compose.

**Próximos exercícios sugeridos**

1. BFF/web com Authorization Code + PKCE e cookie de sessão, consumindo os endpoints e o Swagger com OAuth2.
2. Estorno/reembolso automático e conciliação de pagamentos; integração com um PSP real (webhook + idempotência + assinatura).
3. Tópicos de retry atrasado (`delayed-retry-topic`) e ferramenta de inspeção/edição de DLQ.
4. Schema registry (Apicurio) com Avro/JSON Schema e versionamento de eventos; ou CDC com Debezium no lugar do polling.
5. Retenção e arquivamento das tabelas de Outbox/inbox/auditoria; particionamento por data.
6. Métricas de lag/backlog, dashboard Grafana e stack Prometheus/Tempo/Loki via Compose; SLOs e alertas.
7. Testes de caos (broker/consumidor/Redis indisponíveis), k6 em execução e testes de contrato.
8. Lock distribuído no Redis para cache stampede; single-flight.
9. MFA/WebAuthn e políticas de senha com verificação de senhas vazadas (HIBP k-anonymity) no módulo próprio.
10. Anonimização/eliminação de dados de cliente (LGPD) e relatórios de auditoria.

---

## 17. Estrutura de arquivos

```text
.
├── pom.xml / mvnw / mvnw.cmd / .mvn
├── Dockerfile / .dockerignore / docker-compose.yml / .env.example
├── README.md
├── docs/GUIA_DE_ESTUDO.md / GUIA_DE_ESTUDO.pdf
├── .github/workflows/ci.yml
├── postman/{Orders-Lab.postman_collection.json,Orders-Lab.postman_environment.json,README.md}
├── scripts/configure-social-login.sh
├── load/order-burst.js
├── infra/prometheus/{prometheus.yml,alerts.yml}
├── deploy/k8s/{kustomization,namespace,configmap,secret.example,deployment,service,ingress,hpa}.yaml
├── src/main/java/com/example/orders
│   ├── common/{config,error,http}
│   ├── auth/{dto,ratelimit}                # Argon2id, sessões, tokens, e-mails, mecanismo HTTP, recurso
│   ├── customer / audit
│   ├── product/{dto} / inventory/{dto}
│   ├── order/{dto,event,messaging}
│   ├── payment/{dto}
│   ├── notification / outbox / messaging/{event}
│   └── reporting/{dto}
├── src/main/resources
│   ├── application.properties
│   ├── keycloak/realm-orders.json
│   └── db/migration/V1..V4
└── src/test/java/com/example/orders  # 18 classes de teste + TestDataFixture
```

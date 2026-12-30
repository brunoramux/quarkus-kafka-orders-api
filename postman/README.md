# Coleção Postman — Orders Lab

Arquivos:

- `Orders-Lab.postman_collection.json` — coleção **Postman Collection v2.1** com **9 pastas e 143 requisições** cobrindo todos os endpoints da API, com testes automáticos (`pm.test`) e encadeamento de variáveis.
- `Orders-Lab.postman_environment.json` — ambiente local (`Orders Lab - Local`) com URLs, usuários de demonstração do Keycloak, segredos de desenvolvimento e variáveis dinâmicas.

> Todos os usuários, senhas e segredos do ambiente são **apenas de desenvolvimento local** (os mesmos do `docker-compose.yml` e do realm de dev). Não use em produção.

## 1. Pré-requisitos

```bash
docker compose up -d          # PostgreSQL, Redis, Kafka, Mailpit e Keycloak saudáveis
```

A coleção foi feita para a aplicação em modo `dev` (Swagger UI habilitado). A aplicação precisa estar rodando em `http://localhost:8080`; Keycloak em `http://localhost:8081` e Mailpit em `http://localhost:8025`.

## 2. Importar no Postman

1. Postman → **Import** → selecione `postman/Orders-Lab.postman_collection.json` e `postman/Orders-Lab.postman_environment.json`.
2. Selecione o ambiente **Orders Lab - Local** no canto superior direito.
3. Rode a coleção inteira no **Collection Runner** ou pasta a pasta, na ordem apresentada. A pasta `01 - Keycloak/OIDC: obter tokens` precisa rodar antes das pastas de negócio (ou execute os requests de token individualmente).

O cookie jar automático do Postman está desabilitado na coleção (`disableCookies=true`): no fluxo de auth própria o cookie `orders_session` é definido/removido explicitamente pelo header `Cookie` a partir das variáveis de ambiente, evitando que cookies antigos interfiram nos testes de revogação.

## 3. Modos de execução

A coleção se adapta por duas variáveis de ambiente (`appMode` e `manualPayments`). Pastas que não pertencem ao modo atual são **puladas automaticamente** (`pm.execution.skipRequest()`), então a coleção inteira pode ser executada em cada modo sem falhas por endpoints indisponíveis.

| Modo | Como iniciar a aplicação | Variáveis | Pastas executadas |
|---|---|---|---|
| **OIDC/Keycloak (padrão)** | `./mvnw quarkus:dev` | `appMode=oidc`, `manualPayments=false` | `00` a `06`; `07` e `08` são puladas |
| **Auth própria (trilha didática)** | `./mvnw quarkus:dev -Dquarkus.profile=own-auth` | `appMode=own-auth` | `00` e `07`; as demais são puladas |
| **Pagamentos manuais (webhook)** | `APP_PAYMENT_MOCK_AUTO_APPROVE=false ./mvnw quarkus:dev` | `manualPayments=true` (e `appMode=oidc`) | `00` e `08`; as demais são puladas |

### 3.1 Modo OIDC/Keycloak (padrão)

1. `docker compose up -d`
2. `./mvnw quarkus:dev`
3. Rode a coleção com o ambiente padrão.

Cobre: health/OpenAPI/Swagger/métricas; obtenção de tokens (admin, customer, operator e serviço M2M); produtos e estoque (CRUD, listagens, movimentos, desativação); criação idempotente de pedido; saga `PENDING → PAYMENT_PENDING → CONFIRMED`; histórico; estoque após confirmação; cobrança; ownership (404 para recurso de outro cliente); feed por cursor; erros de validação/permissão; webhook assinado (idempotência e conflito); relatórios; `/api/me`; replay de DLQ.

### 3.2 Modo auth própria

1. `docker compose up -d` (Mailpit é usado para capturar os e-mails).
2. `./mvnw quarkus:dev -Dquarkus.profile=own-auth`
3. Rode a coleção com `appMode=own-auth` e `manualPayments=false`.

A pasta `07` cria um e-mail único por execução, extrai os tokens de verificação e de redefinição diretamente da API do Mailpit (`/api/v1/search` e `/api/v1/message/{id}`) e valida: cadastro, validações, duplicidade, login bloqueado antes da verificação, verificação (e reutilização do token), login com cookie `HttpOnly`/`SameSite=Lax`, `/api/auth/me`, `/api/me`, listagem de pedidos vazia, forgot/reset, revogação de sessões, troca de senha, logout, logout-all e 401 sem cookie.

### 3.3 Modo pagamentos manuais

1. `docker compose up -d`
2. `APP_PAYMENT_MOCK_AUTO_APPROVE=false ./mvnw quarkus:dev` (o gateway simulado não aprova sozinho)
3. Rode a coleção com `manualPayments=true` e `appMode=oidc`.

A pasta `08` é autocontida (obtém os próprios tokens e cria o próprio produto) e cobre:

- pedido em `PAYMENT_PENDING` com reserva ativa (físico 10, reservado 3, disponível 7);
- webhook `DECLINED` assinado → pedido `REJECTED` e reserva liberada sem baixa física;
- webhook `APPROVED` assinado → pedido `CONFIRMED` e baixa física (8);
- cancelamento em `PAYMENT_PENDING` → `CANCELLED`, reserva liberada e cobrança cancelada via `payment.cancel-requested`; webhook aprovado atrasado → `409 PAYMENT_ALREADY_FINAL`; segundo cancelamento → `409 ORDER_NOT_CANCELLABLE`.

## 4. Execução via Newman (CLI)

Com Newman instalado (`npm install -g newman` ou `npx newman`):

```bash
# 1) Modo OIDC padrão (app: ./mvnw quarkus:dev)
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json --reporters cli

# 2) Auth própria (app: ./mvnw quarkus:dev -Dquarkus.profile=own-auth)
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json \
  --env-var "appMode=own-auth" --reporters cli

# 3) Pagamentos manuais (app: APP_PAYMENT_MOCK_AUTO_APPROVE=false ./mvnw quarkus:dev)
npx --yes newman@6 run postman/Orders-Lab.postman_collection.json \
  -e postman/Orders-Lab.postman_environment.json \
  --env-var "manualPayments=true" --reporters cli
```

Os scripts de polling usam `await`/`setTimeout` e `pm.sendRequest`; os requests de webhook calculam o HMAC-SHA256 com `CryptoJS` a partir de `webhookSecret`.

## 5. Estrutura da coleção

| Pasta | Requisições | Conteúdo |
|---|---|---|
| `00 - Infraestrutura, health e documentação` | 7 | `/q/health`, `/live`, `/ready`, `/started`, `/q/openapi`, `/q/swagger-ui/`, `/q/metrics` |
| `01 - Keycloak/OIDC: obter tokens` | 5 | Discovery OIDC; tokens admin, customer, operator (password grant, client `orders-web`) e serviço (`client_credentials`, `orders-service`) |
| `02 - Produtos e estoque` | 19 | Criar A/B/descartável, consultar, listar por categoria/ativo, atualizar, estoque, definir estoque, movimentos, desativar, 403/404/400/validações |
| `03 - Pedidos` | 29 | Criar com 2 itens + `Idempotency-Key`, replay, conflito de chave, polling até `CONFIRMED`, consultas, histórico, estoque, ledger, cobrança, listagens, feed por cursor (2 páginas), ownership, cancelamento inválido/inexistente, 401 e erros |
| `04 - Pagamentos (webhook assinado)` | 5 | Assinatura inválida, webhook idempotente para pagamento aprovado, conflito `DECLINED`, status inválido, JSON inválido |
| `05 - Clientes e relatórios` | 15 | `/api/me` (customer/admin), top produtos (com verificação de ordenação e paginação), faturamento dia/mês, ticket médio por região/geral/vazio, M2M `analyst`, 403 para customer/operator, validações |
| `06 - Administração / DLQ` | 7 | Replay de `order-events-dlq` e `payment-events-dlq`, tópico inválido, limite inválido, 403 para customer/operator, métricas de negócio após o fluxo |
| `07 - Autenticação própria (perfil own-auth)` | 31 | Fluxo completo descrito na seção 3.2, incluindo extração de tokens no Mailpit |
| `08 - Pagamentos manuais (webhook, cancelamento)` | 25 | Fluxos de recusa, aprovação e cancelamento descritos na seção 3.3 |

## 6. Variáveis de ambiente

| Variável | Valor padrão | Uso |
|---|---|---|
| `baseUrl` | `http://localhost:8080` | API |
| `keycloakUrl` | `http://localhost:8081` | Keycloak |
| `realm` | `orders` | Realm |
| `clientId` | `orders-web` | Client público (password grant em dev) |
| `adminEmail` / `adminPassword` | `admin@orders.local` / `Admin@123456` | Usuário admin |
| `customerEmail` / `customerPassword` | `customer@orders.local` / `Customer@123456` | Cliente |
| `operatorEmail` / `operatorPassword` | `operator@orders.local` / `Operator@123456` | Operador |
| `serviceClientId` / `serviceClientSecret` | `orders-service` / `orders-service-secret-dev` | Client Credentials |
| `webhookSecret` | `dev-webhook-secret-change-me` | Assinatura HMAC dos webhooks (deve ser igual a `app.payment.webhook-secret`) |
| `mailpitUrl` | `http://localhost:8025` | Leitura dos e-mails no modo own-auth |
| `appMode` | `oidc` | `oidc` ou `own-auth` |
| `manualPayments` | `false` | `true` para o modo de pagamentos manuais |

As demais variáveis (`adminToken`, `customerToken`, `operatorToken`, `serviceToken`, `productId`, `secondProductId`, `orderId`, `paymentId`, `idempotencyKey`, `ownSessionToken`, tokens do Mailpit, etc.) são preenchidas pelos scripts durante a execução. Para outro ambiente, duplique o environment e ajuste URLs/credenciais.

## 7. O que a coleção não cobre

- **Expiração de reserva por tempo**: não existe endpoint para forçar a expiração; é validada nos testes automatizados (`ManualPaymentTest.expiracaoDaReservaMarcaPedidoExpiradoELiberaEstoque`).
- **Replay de DLQ com evento válido**: a coleção exercita o endpoint (idempotente) e seus erros; o fluxo completo de um evento válido saindo da DLQ é coberto por `DlqReplayTest`.
- **Recuperação de senha no Keycloak**: o fluxo hospedado/Admin API do Keycloak é manual (ver README principal); a pasta `07` cobre a recuperação de senha do módulo próprio.
- **Login social Google/GitHub**: depende de credenciais reais e interação no navegador (ver `scripts/configure-social-login.sh` e README principal).
- **Rate limit e bloqueio de conta**: cobertos por `AuthApiTest` (os limites de teste diferem dos padrões de dev, então não são reproduzidos na coleção).

## 8. Resultados da validação

A coleção foi executada com **Newman 6.2.3** contra a aplicação real + Docker Compose:

| Modo | Requisições Newman | Asserções | Falhas |
|---|---|---|---|
| OIDC/Keycloak (padrão) | 157 | 196 | 0 |
| Auth própria (`appMode=own-auth`) | 38 | 71 | 0 |
| Pagamentos manuais (`manualPayments=true`) | 452 (inclui polling) | 65 | 0 |

As contagens de requisições incluem chamadas auxiliares de polling (`pm.sendRequest`) e requests pulados não entram.

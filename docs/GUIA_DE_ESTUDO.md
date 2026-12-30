# Guia de Estudo — Orders Lab

> **Objetivo deste documento:** explicar, do zero e com profundidade, todas as tecnologias e decisões de arquitetura usadas neste projeto, conectando cada conceito a trechos reais do código. Leia com o projeto aberto ao lado e, de preferência, com a aplicação rodando (`docker compose up -d` + `./mvnw quarkus:dev`).
>
> **Público:** quem já sabe Java e SQL básicos, mas está tendo o primeiro contato com Quarkus, Kafka, OAuth2/OIDC, Redis, Outbox, arquitetura de eventos, etc.
>
> **Documentos complementares:** `README.md` (como executar, referência da API, resultados verificados) e `postman/README.md` (coleção para exercitar todos os endpoints). Este guia é o material de estudo; o README é o manual operacional.

---

## Sumário

1. [Como estudar este projeto](#1-como-estudar-este-projeto)
2. [Visão geral da arquitetura](#2-visão-geral-da-arquitetura)
3. [Java 21 e Maven](#3-java-21-e-maven)
4. [Quarkus: os recursos usados no projeto](#4-quarkus-os-recursos-usados-no-projeto)
5. [PostgreSQL, transações e persistência](#5-postgresql-transações-e-persistência)
6. [Autenticação e autorização](#6-autenticação-e-autorização)
7. [Kafka, mensageria e arquitetura de eventos](#7-kafka-mensageria-e-arquitetura-de-eventos)
8. [Pedidos e estoque: estratégias e decisões](#8-pedidos-e-estoque-estratégias-e-decisões)
9. [Redis: cache e rate limit](#9-redis-cache-e-rate-limit)
10. [Relatórios com SQL nativo e `EXPLAIN ANALYZE`](#10-relatórios-com-sql-nativo-e-explain-analyze)
11. [Padrões de arquitetura e princípios aplicados](#11-padrões-de-arquitetura-e-princípios-aplicados)
12. [Observabilidade, segurança e operação](#12-observabilidade-segurança-e-operação)
13. [Testes: como o projeto prova o que afirma](#13-testes-como-o-projeto-prova-o-que-afirma)
14. [Roteiro prático de estudo](#14-roteiro-prático-de-estudo)
15. [Perguntas de revisão, glossário e mapa de arquivos](#15-perguntas-de-revisão-glossário-e-mapa-de-arquivos)

---

## 1. Como estudar este projeto

### 1.1 O problema que o projeto resolve

O sistema recebe pedidos de clientes autenticados, valida produtos e estoque, **reserva** estoque, cobra por meio de um gateway de pagamento (simulado localmente) e confirma ou rejeita o pedido — tudo de forma assíncrona e confiável. Também expõe relatórios analíticos, catálogo com cache, autenticação via Keycloak/OIDC e um módulo alternativo de autenticação própria para estudo.

O que torna o projeto “próximo de um sistema real” não é a quantidade de endpoints, e sim as **decisões de consistência e falha**:

- Como impedir que dois pedidos concorrentes vendam o mesmo estoque?
- Como garantir que um pedido e seu evento sejam gravados juntos (sem “dual write”)?
- O que acontece se o Kafka cair no meio do fluxo?
- Como evitar que uma mensagem entregue duas vezes baixe o estoque duas vezes?
- Como autenticar usuários sem armazenar senhas na aplicação?
- Como recuperar senha e permitir login social de forma segura?
- Como invalidar cache e medir comportamento em produção?

Cada seção deste guia explica um desses problemas e como o código responde a ele.

### 1.2 Ordem sugerida de leitura

Se você está começando, uma boa sequência é:

1. Rode o projeto (`docker compose up -d` e `./mvnw quarkus:dev`) e crie um pedido com curl ou Postman; observe o status mudando de `PENDING` para `CONFIRMED`.
2. Leia as seções **2 (visão geral)**, **3 (Java/Maven)** e **4 (Quarkus)**.
3. Estude **5 (PostgreSQL/transações)** e **8 (pedidos e estoque)** juntos: são o coração do domínio.
4. Estude **7 (Kafka/Outbox/eventos)**: é a parte mais importante para entender por que o pedido demora alguns segundos para confirmar.
5. Estude **6 (autenticação)**: primeiro OIDC/Keycloak, depois o módulo próprio.
6. Complete com **9 (Redis)**, **10 (relatórios)**, **11 (padrões)**, **12 (operação)** e **13 (testes)**.
7. Faça o **roteiro prático (seção 14)** e responda às **perguntas (seção 15)** sem consultar o texto.

### 1.3 Convenções

- Caminhos como `src/main/java/com/example/orders/order/Order.java` são relativos à raiz do repositório.
- Trechos marcados com `// ...` foram abreviados para focar no conceito; o arquivo original é a fonte de verdade.
- Diagramas usam [Mermaid](https://mermaid.js.org/) (renderizam no GitHub, VS Code, Obsidian etc.).
- “Produtor” = quem envia mensagens ao Kafka; “consumidor” = quem lê; “tópico” = canal lógico; “partição” = subdivisão ordenada do tópico.

---

## 2. Visão geral da arquitetura

### 2.1 Monólito modular

O projeto é **um único deploy** (um jar Quarkus), mas organizado em **módulos por domínio** dentro de `src/main/java/com/example/orders`:

```text
com.example.orders
├── common       erros HTTP padronizados, paginação, parsing, X-Request-Id, Clock, config de cache
├── auth         autenticação própria (Argon2id, sessões, tokens, e-mails, rate limit, mecanismo HTTP)
├── customer     Customer vinculado à identidade (OIDC ou própria), provisionamento JIT, /api/me
├── audit        registro de auditoria em transação própria
├── product      catálogo (Panache), cache Redis, ProductResource/Service
├── inventory    saldo, reservas, ledger de movimentos, InventoryService/Resource
├── order        pedido, itens, histórico, criação idempotente, settlement, resultado de pagamento, expiração
├── payment      cobrança, consumidor de eventos de pagamento, webhook, consulta
├── notification fila email_outbox + dispatcher
├── outbox       Outbox transacional: writer, repositório, publisher agendado, backoff
├── messaging    processed_events, replay de DLQ e contratos de eventos de pagamento compartilhados
└── reporting    consultas SQL nativas e DTOs
```

**Por que não microsserviços?** Microsserviços trazem custo operacional (deploys independentes, rede, observabilidade distribuída, consistência eventual entre serviços). Para um domínio coeso e um único time, um **monólito modular** oferece transações locais simples, refatoração mais fácil e menor custo cognitivo. As fronteiras entre módulos são explícitas e verificadas por testes de arquitetura (`ArchitectureTest`), o que permite extrair um módulo depois se houver uma razão real.

### 2.2 Camadas dentro de cada módulo

Nem todo módulo tem todas as camadas, mas o padrão é:

| Camada | Exemplo | Responsabilidade |
|---|---|---|
| Recurso REST (`*Resource`) | `OrderResource`, `ProductResource` | HTTP, validação de entrada, DTOs, códigos de resposta; **não** contém regra de negócio |
| Serviço (`*Service`) | `OrderService`, `InventoryService` | Casos de uso, transações, orquestração, autorização de domínio |
| Repositório (`*Repository`) | `OrderRepository` | Consultas e persistência (Panache ou `EntityManager`) |
| Entidade (`@Entity`) | `Order`, `Product` | Mapeamento JPA e regras invariantes do agregado |
| DTO (`record`) | `CreateOrderRequest`, `OrderResponse` | Contrato da API; nunca expor entidades JPA |
| Evento (`record`) | `OrderCreatedEvent`, `PaymentResultEvent` | Contrato de mensagem no Kafka/Outbox |

### 2.3 Mapa de dependências entre módulos

```mermaid
flowchart TD
    API[REST Resources] --> ORD[order]
    API --> PROD[product]
    API --> INV[inventory]
    API --> PAY[payment]
    API --> REP[reporting]
    API --> CUST[customer]
    API --> AUTH[auth]
    ORD --> PROD
    ORD --> INV
    ORD --> OUT[outbox]
    ORD --> MSG[messaging]
    ORD --> CUST
    ORD --> NOTIF[notification]
    ORD --> AUD[audit]
    PAY --> ORD
    PAY --> INV
    PAY --> OUT
    PAY --> MSG
    PAY --> NOTIF
    PAY --> AUD
    PROD --> INV
    AUTH --> AUD
    MSG --> AUD
    OUT --> KAFKA[(Kafka)]
    PROD --> REDIS[(Redis)]
    AUTH --> REDIS
    API --> PG[(PostgreSQL)]
    ORD --> PG
    PAY --> PG
```

Regras verificadas automaticamente em `src/test/java/com/example/orders/ArchitectureTest.java`:

- os pacotes de primeiro nível não podem formar ciclos;
- `common` não depende de nenhum domínio;
- `reporting` não depende de entidades de `order`, `product`, `inventory`, `payment`, `customer`;
- `inventory` não depende de `order`, `payment`, `product`;
- `auth`, `outbox` e `notification` não dependem dos domínios de negócio.

O detalhe interessante é que `order` e `payment` precisam compartilhar contratos de eventos, mas `payment` depende de `order` (para aplicar o resultado ao pedido) e `order` **não pode** depender de `payment`. A solução foi colocar os contratos `PaymentRequestedEvent`, `PaymentResultEvent` e `PaymentCancelRequestedEvent` em `messaging.event`:

```text
order ──► messaging.event ◄── payment
order ──► outbox ──► Kafka
```

Assim os dois módulos dependem de um contrato neutro, e não um do outro.

### 2.4 Visão de execução (containers)

```mermaid
flowchart LR
    U[Cliente / Postman] -->|HTTP| APP[Orders API<br/>Quarkus :8080]
    APP -->|JDBC| PG[(PostgreSQL :5432)]
    APP -->|Redis protocol| RD[(Redis :6379)]
    APP -->|Kafka protocol| KF[(Kafka :9092)]
    APP -->|SMTP| MP[(Mailpit :1025/:8025)]
    U -->|OIDC / login| KC[Keycloak :8081]
    APP -->|JWKS / valida JWT| KC
    KC -->|SMTP| MP
```

---

## 3. Java 21 e Maven

### 3.1 Recursos da linguagem usados

**`record`** — classes imutáveis e concisas para DTOs e eventos, com `equals`, `hashCode`, `toString` e acessores gerados. Exemplo real (`order/dto/OrderResponse.java`):

```java
public record OrderResponse(
        UUID id,
        UUID customerId,
        OrderStatus status,
        String region,
        BigDecimal totalAmount,
        String rejectionReason,
        Instant createdAt,
        Instant updatedAt,
        Instant confirmedAt,
        List<OrderItemResponse> items) {
}
```

Records não substituem entidades JPA (que precisam de construtor sem argumentos, campos mutáveis e proxies do Hibernate), mas são ideais para atravessar fronteiras (API, eventos, mensageria).

**Text blocks (`"""`)** — strings de múltiplas linhas, usadas em SQL nativo e nos JSONs dos testes:

```java
entityManager.createNativeQuery("""
        INSERT INTO outbox_events
            (id, aggregate_type, aggregate_id, event_type, payload, status, attempts, available_at, created_at)
        VALUES
            (:id, :aggregateType, :aggregateId, :eventType, CAST(:payload AS jsonb), 'PENDING', 0, :now, :now)
        """)
```

**Switch expressions e pattern matching** — vistos em `ProductCache`, `QueryParams`, `SecurityException` etc.:

```java
return switch (raw.trim().toLowerCase()) {
    case "true" -> Boolean.TRUE;
    case "false" -> Boolean.FALSE;
    default -> throw new InvalidRequestException("INVALID_PARAMETER", "...");
};
```

Também há `instanceof` com pattern (`if (value instanceof Instant instant) return instant;`) em `OutboxRepository.asInstant`, usado para normalizar tipos temporais devolvidos pelo driver JDBC.

**`Optional`, streams e `var`** — usados extensivamente para consultas e transformação de listas (`rows.stream().map(...).toList()`).

**`java.time`** — `Instant` (instante UTC), `Duration`, `Clock`. O projeto injeta um `Clock` em vez de chamar `Instant.now()` diretamente:

```java
@ApplicationScoped
public class ClockProducer {
    @Produces
    @ApplicationScoped
    public Clock clock() {
        return Clock.systemUTC();
    }
}
```

Isso permite testar tempo e deixa explícito que o sistema trabalha com instantes UTC. O banco usa `TIMESTAMPTZ`; a API serializa `Instant` em ISO-8601.

**`BigDecimal`** — dinheiro nunca usa `float`/`double` (que têm erro de arredondamento binário). Preços e totais usam `BigDecimal` com escala 2 e `RoundingMode.UNNECESSARY` ou `HALF_UP`; no banco, `NUMERIC(12,2)`/`NUMERIC(14,2)`.

### 3.2 Maven, BOM e Maven Wrapper

- `pom.xml` **não** declara versão para cada extensão Quarkus. Ele importa o BOM `io.quarkus.platform:quarkus-bom:3.40.2.1` em `<dependencyManagement>`. O BOM garante que todas as extensões, Hibernate, Jackson, Kafka client etc. sejam compatíveis entre si.
- O **Maven Wrapper** (`./mvnw`) fixa o Maven 3.9.11 no projeto, independentemente do Maven instalado na máquina.
- `maven.compiler.release=21` garante que o código use apenas APIs disponíveis no Java 21, mesmo se o Maven estiver rodando em um JDK mais novo.
- `maven-compiler-plugin` é configurado com `<parameters>true</parameters>`: o Quarkus precisa dos nomes dos parâmetros em tempo de execução para descoberta de endpoints REST/validação.
- Dependências fora do BOM (BouncyCastle 1.87 e ArchUnit 1.5.1) têm versão explícita.

Comandos de build:

```bash
./mvnw quarkus:dev       # modo de desenvolvimento (live reload)
./mvnw test              # testes unitários + integração
./mvnw package           # gera target/quarkus-app/quarkus-run.jar (fast-jar)
./mvnw verify            # testes + empacotamento (usado na CI)
```

### 3.3 Java 21 em execução

O projeto compila com `--release 21`. O Quarkus 3.40.2.1 roda em JDK 21; no ambiente de desenvolvimento havia também JDK 25, por isso o README orienta configurar `JAVA_HOME` para um JDK 21. Recursos como **virtual threads** existem no Java 21, mas não foram adotados explicitamente (o Quarkus REST e o Hibernate usam o pool de threads do Vert.x/worker); seria um próximo exercício comparar `@RunOnVirtualThread` em endpoints bloqueantes.

---

## 4. Quarkus: os recursos usados no projeto

### 4.1 O que é Quarkus e por que ele é diferente

Quarkus é um framework Java “Kubernetes-native” que faz muito trabalho em **build time** (tempo de compilação/empacotamento) em vez de runtime. Em vez de descobrir anotações e montar metadados toda vez que a aplicação sobe, o Quarkus gera bytecode e configurações durante o build. Consequências práticas:

- **Inicialização rápida** e menor consumo de memória (o log mostra ~2–4 s em JVM).
- **Falha cedo**: configuração inválida ou bean sem dependência quebra o build/startup, não uma requisição em produção.
- **Extensões** (`quarkus-*`) integram bibliotecas ao ciclo de build (Hibernate, REST, Kafka, Redis, Keycloak, Mailer, Micrometer...).
- **Dev mode** com live reload, Dev Services (containers automáticos em dev/test) e Dev UI.
- Possibilidade de **imagem nativa** com GraalVM (não faz parte do escopo validado deste projeto).

### 4.2 CDI e Arc (injeção de dependências)

Quarkus usa **CDI** (Jakarta Contexts and Dependency Injection) com a implementação **ArC**, otimizada em build time. Conceitos usados:

- **Escopos**: `@ApplicationScoped` (um bean para toda a aplicação — quase todos os serviços/repositórios), `@Singleton` (produces), `@RequestScoped` (implícito em `SecurityIdentity` via proxy).
- **Injeção por construtor**: todos os serviços usam construtor com `@Inject`. Vantagens: campos `final`, objeto sempre válido, facilidade de teste.
- **Interceptores**: anotações como `@Transactional`, `@RolesAllowed`, `@Retry`, `@Scheduled` funcionam por proxies CDI. **Cuidado com auto-invocação**: chamar um método anotado dentro da mesma classe (`this.metodo()`) não passa pelo proxy e o interceptor não executa. O projeto evita isso separando beans:
  - `AuditService` (sem transação) delega para `AuditWriter` (`@Transactional(REQUIRES_NEW)`);
  - `OrderExpiryJob` (agendador) chama `OrderExpiryService` (`@Transactional`);
  - `OrderEventsConsumer` (não transacional) chama `OrderSettlementService` (`@Transactional`);
  - `EmailOutboxDispatcher` chama `EmailOutboxRepository` (métodos transacionais).
- **Eventos CDI**: `OutboxPublisher` e `EmailOutboxDispatcher` observam `ShutdownEvent` para parar de iniciar ciclos durante o desligamento:

```java
void onShutdown(@Observes ShutdownEvent event) {
    this.stopping = true;
}
```

- **`Instance<T>`**: injeção preguiçosa. O `OutboxPublisher` injeta `@Channel("order-events-out") Instance<MutinyEmitter<String>>` e só chama `.get()` na hora de enviar. Isso evita que o bean falhe se o agendador disparar antes de o canal Kafka estar conectado no startup.

Exemplo real de serviço com injeção por construtor (`product/ProductService.java`, abreviado):

```java
@ApplicationScoped
public class ProductService {
    private final ProductRepository products;
    private final InventoryService inventoryService;
    private final ProductCache cache;
    private final Clock clock;

    @Inject
    public ProductService(ProductRepository products, InventoryService inventoryService,
                          ProductCache cache, Clock clock) {
        this.products = products;
        this.inventoryService = inventoryService;
        this.cache = cache;
        this.clock = clock;
    }
}
```

### 4.3 Configuração e perfis

O arquivo `src/main/resources/application.properties` concentra a configuração. O Quarkus suporta **perfis** (`dev`, `test`, `prod` e perfis customizados como `own-auth`), com prefixos `%perfil.`. Exemplos reais:

```properties
# base
quarkus.datasource.db-kind=postgresql
quarkus.flyway.migrate-at-start=true
quarkus.hibernate-orm.schema-management.strategy=none

# dev: aponta para o Compose
%dev.quarkus.datasource.jdbc.url=${DB_URL:jdbc:postgresql://localhost:5432/orders}
%dev.quarkus.datasource.username=${DB_USER:orders}
%dev.quarkus.datasource.password=${DB_PASSWORD:orders}
%dev.quarkus.redis.hosts=${REDIS_HOSTS:redis://localhost:6379}
%dev.kafka.bootstrap.servers=${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
%dev.quarkus.oidc.tenant-enabled=true
%dev.quarkus.oidc.auth-server-url=${OIDC_AUTH_SERVER_URL:http://localhost:8081/realms/orders}
%dev.quarkus.oidc.client-id=${OIDC_CLIENT_ID:orders-api}
%dev.quarkus.oidc.token.audience=${OIDC_AUDIENCE:orders-api}
%dev.quarkus.oidc.roles.role-claim-path=realm_access/roles

# prod: sem credenciais padrão
%prod.quarkus.datasource.jdbc.url=${DB_URL}
%prod.quarkus.datasource.username=${DB_USER}
%prod.quarkus.datasource.password=${DB_PASSWORD}
%prod.quarkus.oidc.auth-server-url=${OIDC_AUTH_SERVER_URL}

# teste: Dev Services + auth própria
%test.quarkus.oidc.tenant-enabled=false
%test.app.auth.own.enabled=true
```

Conceitos importantes:

- `${VAR:valor}` resolve variável de ambiente com valor padrão. O Quarkus também mapeia qualquer propriedade para variável de ambiente (ex.: `APP_PAYMENT_MOCK_AUTO_APPROVE` → `app.payment.mock-auto-approve`).
- **Prioridade**: perfis mais específicos sobrescrevem os demais; variáveis de ambiente sobrescrevem o arquivo.
- `%test` **não define URL de banco/Redis/Kafka de propósito**: sem host configurado, o Quarkus ativa os **Dev Services** e sobe PostgreSQL, Redis, Kafka e Keycloak reais em containers.
- `@ConfigProperty` injeta valores tipados (inclusive `Duration` como `15m`, `500ms`):

```java
@ConfigProperty(name = "app.auth.session-ttl") Duration sessionTtl
```

- `@ConfigMapping` agrupa propriedades com validação na inicialização (`OutboxConfig`, `CacheConfig`):

```java
@ConfigMapping(prefix = "app.outbox")
public interface OutboxConfig {
    @WithDefault("1s") Duration pollInterval();
    @WithDefault("20") int batchSize();
    @WithDefault("30s") Duration lease();
    @WithDefault("1s") Duration baseBackoff();
    @WithDefault("60s") Duration maxBackoff();
    @WithDefault("10s") Duration sendTimeout();
    @WithDefault("true") boolean publisherEnabled();
}
```

**Pegadinha real do projeto:** o `@ConfigMapping(prefix = "app.outbox")` falha no startup se existir no arquivo uma propriedade `app.outbox.*` que não corresponda a nenhum método da interface. Foi o que aconteceu quando `poll-interval` e `initial-delay` existiam no `.properties`, mas não na interface — o Quarkus recusou a configuração com `SRCFG00050`. A correção foi declarar os métodos na interface.

### 4.4 Quarkus REST (JAX-RS) e DTOs

O projeto usa a extensão `quarkus-rest-jackson` (a linha REST reativa do Quarkus, antes chamada RESTEasy Reactive). Recursos REST são classes CDI anotadas com `@Path`:

```java
@Path("/api/products")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Produtos", description = "Catálogo de produtos (leituras usam cache-aside no Redis)")
public class ProductResource {

    private final ProductService productService;

    public ProductResource(ProductService productService) {
        this.productService = productService;
    }

    @POST
    @RolesAllowed({"admin", "operator"})
    @Operation(summary = "Cria um produto com estoque inicial")
    public Response create(@Valid CreateProductRequest request, @Context UriInfo uriInfo) {
        ProductResponse created = productService.create(request);
        URI location = uriInfo.getAbsolutePathBuilder().path(created.id().toString()).build();
        return Response.created(location).entity(created).build();
    }
}
```

Pontos didáticos:

- **Recurso não é serviço**: o recurso só traduz HTTP; a regra está em `ProductService`.
- **Entrada e saída são DTOs** (`CreateProductRequest`, `ProductResponse`), nunca entidades JPA. Isso evita expor colunas internas, permite evoluir o schema sem quebrar o contrato e impede *mass assignment* (cliente mandar campos que não deveria).
- **`@Valid`** dispara o Bean Validation antes do método.
- **`Response`** é usado quando é preciso controlar status e headers (`201` + `Location`, `204`, cookies). Nos demais casos, retornar o DTO diretamente gera `200`.
- **Parsing explícito** de parâmetros: `QueryParams.uuid(...)`, `QueryParams.intValue(...)`, `QueryParams.instantValue(...)`. Em vez de deixar a conversão automática do JAX-RS gerar erros inconsistentes, o projeto converte manualmente e lança `InvalidRequestException` (400) com mensagem clara. Exemplo: `GET /api/products/nao-e-uuid` → `400 INVALID_PARAMETER`.
- **Parâmetros de query chegam como `String`** e são validados por `PageRequest`/`QueryParams`, garantindo paginação e erros consistentes em todos os endpoints.

**Por que não usar `@Query(nativeQuery = true)`?** Essa anotação é do Spring Data JPA. No Quarkus/Hibernate ORM, SQL nativo é feito com `EntityManager.createNativeQuery(...)` (seção 10).

### 4.5 Validação (Hibernate Validator / Bean Validation)

As regras de formato ficam nos DTOs de entrada:

```java
public record CreateOrderRequest(
        @NotBlank(message = "region é obrigatório")
        @Size(max = 60, message = "region deve ter no máximo 60 caracteres")
        String region,

        @NotEmpty(message = "items deve conter pelo menos um item")
        @Size(max = 50, message = "items deve conter no máximo 50 itens")
        List<@Valid OrderItemRequest> items) {
}

public record OrderItemRequest(
        @NotNull(message = "productId é obrigatório") UUID productId,
        @NotNull(message = "quantity é obrigatório")
        @Min(value = 1, message = "quantity deve ser maior ou igual a 1")
        @Max(value = 100_000, message = "quantity deve ser no máximo 100000")
        Integer quantity) {
}
```

Quando a validação falha, o `ConstraintViolationExceptionMapper` transforma as violações em:

```json
{
  "status": 400,
  "code": "VALIDATION_ERROR",
  "message": "Um ou mais campos são inválidos.",
  "details": [
    {"field": "items[0].quantity", "message": "quantity deve ser maior ou igual a 1"}
  ]
}
```

O mapper monta o caminho do campo incluindo índices de lista (`items[0].quantity`): na API do Bean Validation, o índice pertence ao nó da propriedade (`quantity` com índice 0) e o mapper o posiciona antes do nome para ficar legível.

**Validação de formato × regra de negócio**: `@NotBlank`, `@Min`, `@Email` são validação de entrada (400). Regras que dependem do estado do sistema — estoque disponível, produto ativo, e-mail já cadastrado, token expirado — ficam no serviço, com códigos próprios (`409`, `422`, `409`, `400`). Essa separação evita colocar consultas ao banco dentro de validators.

### 4.6 Tratamento centralizado de erros

O projeto define uma hierarquia de exceções de negócio em `common/error`:

```java
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    // construtor...
}
```

Subclasses: `InvalidRequestException` (400), `NotFoundException` (404), `ConflictException` (409), `UnprocessableEntityException` (422), `TooManyRequestsException` (429). Exceções específicas herdam delas (`InsufficientStockException extends ConflictException`).

Cada uma é traduzida por um `ExceptionMapper` (`@Provider`) para o envelope `ErrorResponse`:

```java
@Provider
@Priority(Priorities.USER)
public class ApiExceptionMapper implements ExceptionMapper<ApiException> {
    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(ApiException exception) {
        return ErrorResponses.build(exception.getStatus(), exception.getCode(), exception.getMessage(), uriInfo, null);
    }
}
```

Mappers existentes:

| Mapper | Situação |
|---|---|
| `ApiExceptionMapper` | exceções de negócio |
| `ConstraintViolationExceptionMapper` | falha de `@Valid` |
| `MismatchedInputExceptionMapper` | UUID/enum inválido no corpo JSON (o Quarkus tem um mapper padrão que expõe detalhes do Jackson em dev; o do projeto tem precedência e devolve o envelope) |
| `WebApplicationExceptionMapper` | JSON malformado, rota inexistente, método não permitido, mídia não suportada |
| `UnauthorizedExceptionMapper` / `ForbiddenExceptionMapper` | 401/403 do Quarkus Security |
| `GenericExceptionMapper` | fallback 500: loga stack trace com `requestId` e **não** vaza detalhes internos |

O `RequestIdFilter` (`@PreMatching`) lê `X-Request-Id` (se tiver formato seguro) ou gera UUID, coloca no `MDC` (`requestId`), devolve no header da resposta e remove no fim. Os erros incluem esse `requestId`, permitindo correlacionar a resposta com o log.

**Detalhe real encontrado durante o desenvolvimento:** um UUID inválido no corpo JSON (`"productId":"nao-e-uuid"`) estava retornando um JSON fora do envelope, gerado pelo `BuiltinMismatchedInputExceptionMapper` do Quarkus REST (que em dev/test inclui detalhes). A solução foi registrar o `MismatchedInputExceptionMapper` do projeto, que normaliza para `400 MALFORMED_REQUEST`.

### 4.7 Transações e `@Transactional`

`@Transactional` (Jakarta) vem do Narayana JTA integrado ao Quarkus. Regras práticas usadas no projeto:

- Métodos de escrita em serviço são `@Transactional` (propagação `REQUIRED`, padrão): se já houver transação, participam dela. Por isso `InventoryService.tryReserve` chamado por `OrderSettlementService.handle` roda **na mesma transação** do consumidor.
- **`REQUIRES_NEW`** é usado quando a operação precisa commitar independentemente:
  - `OutboxRepository.claimBatch`, `markPublished`, `markFailed` (transações curtas, separadas do envio ao Kafka);
  - `EmailOutboxRepository` (idem);
  - `AuditWriter.write` (auditoria precisa persistir mesmo quando o fluxo principal lança exceção ou faz rollback).
- **`dontRollbackOn`**: em `AuthService.login`, exceções de credencial inválida, bloqueio etc. **não** fazem rollback, para que o incremento de tentativas, o bloqueio temporário e a auditoria sejam persistidos mesmo retornando 401/403/423:

```java
@Transactional(dontRollbackOn = {InvalidCredentialsException.class, AccountLockedException.class,
        EmailNotVerifiedException.class, AccountDisabledException.class})
public LoginResult login(LoginRequest request, String ip, String userAgent) { ... }
```

- **Leituras**: nem todo método de leitura é transacional (ex.: `ProductService.findById` usa cache e pode consultar o banco sem transação explícita). Já os serviços de pedido usam `@Transactional` em leituras que acessam coleções lazy (`items`, `history`) para garantir que a sessão Hibernate esteja aberta.
- **Transação e chamadas externas**: o envio ao Kafka no `OutboxPublisher` acontece **fora** de transação de banco; a alteração de status é feita em outra transação curta. Isso evita manter locks de banco enquanto se espera o broker.

### 4.8 Agendador (`@Scheduled`)

Três jobs usam o scheduler do Quarkus:

```java
@Scheduled(every = "${app.outbox.poll-interval}", delayed = "${app.outbox.initial-delay}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
public void scheduledDispatch() {
    if (!config.publisherEnabled() || stopping) {
        return;
    }
    try {
        int published = dispatchPending();
        // ...
    } catch (RuntimeException e) {
        // ...
    }
}
```

- `every` e `delayed` aceitam expressões de configuração (`${...}`), permitindo acelerar em testes (`%test.app.outbox.poll-interval=1s`).
- `concurrentExecution = SKIP` impede que dois ciclos do mesmo job se sobreponham.
- O scheduler simples do Quarkus exige intervalo mínimo de **1 segundo**; intervalos menores geram aviso e não são suportados. O projeto usa `1s` em dev/teste.
- `OutboxPublisher`, `EmailOutboxDispatcher` e `OrderExpiryJob` tratam exceções para que um erro transitório não mate o agendador.
- Os jobs observam `ShutdownEvent` quando necessário para não acessar o `EntityManagerFactory` já fechado durante o desligamento.

### 4.9 Fault Tolerance (`@Retry`)

O consumidor de eventos usa MicroProfile Fault Tolerance:

```java
@Incoming("order-events-in")
@Blocking
@Retry(maxRetries = 3, delay = 300)
public void onOrderEvent(String payload) {
    OrderCreatedEvent event = parse(payload);
    SettlementOutcome outcome = settlementService.handle(event);
}
```

- `@Retry(maxRetries = 3, delay = 300)` faz até 3 novas tentativas (4 execuções no total) com 300 ms entre elas, para **qualquer exceção**.
- O retry é **em memória**: se o processo cair no meio, o Kafka reentrega depois (o offset não foi confirmado).
- Depois de esgotar as tentativas, a exceção chega ao SmallRye Reactive Messaging, que aplica `failure-strategy=dead-letter-queue` (seção 7).
- O método do consumidor **não** é `@Transactional`: cada tentativa chama `OrderSettlementService.handle`, que abre uma transação nova. Se a transação ficasse no método do consumidor, ela permaneceria aberta (ou marcada para rollback) durante o intervalo entre tentativas.

### 4.10 Health checks, OpenAPI e Swagger

- `quarkus-smallrye-health`: `/q/health`, `/q/health/live`, `/q/health/ready`, `/q/health/started`. O readiness agrega checks do datasource, Redis (`quarkus.redis.health.enabled=true`) e canais Kafka do SmallRye (incoming/outgoing). Se o Kafka estiver fora, o readiness fica `DOWN` — o pod não recebe tráfego, mas o processo continua vivo.
- `quarkus-smallrye-openapi` + `quarkus-swagger-ui`: `/q/openapi` (YAML 3.1) e `/q/swagger-ui/` (habilitado em dev/test; em prod o Swagger UI fica desabilitado por padrão). As anotações `@Tag`, `@Operation` enriquecem a documentação; os schemas dos DTOs são inferidos.
- `ApplicationSmokeTest` valida em teste que `/q/health/ready` está `UP`, que o OpenAPI contém os principais endpoints e que `/q/metrics` responde.

### 4.11 Dev Services e Testcontainers

Em dev/test, quando uma extensão não encontra configuração de conexão, o Quarkus pode iniciar um container automaticamente:

- PostgreSQL 17, Redis 8.4, Kafka nativo 4.2.0 e Keycloak 26.8.4 (no perfil OIDC de teste) foram usados nos testes.
- Os testes **não dependem do Docker Compose**: cada execução de `./mvnw test` sobe containers efêmeros, compartilhados entre classes de mesmo perfil e removidos pelo Testcontainers/Ryuk ao final.
- As imagens foram fixadas em `application.properties` (`%test.quarkus.datasource.devservices.image-name`, etc.) para reprodutibilidade.
- O Keycloak Dev Services usa o realm importado `src/main/resources/keycloak/realm-orders.json` (`quarkus.keycloak.devservices.realm-path`) e é ativado apenas no `OidcKeycloakTest`.

### 4.12 Outras extensões

| Extensão | Uso no projeto |
|---|---|
| `quarkus-hibernate-orm-panache` | repositórios Panache + entidades |
| `quarkus-flyway` | migrations na inicialização |
| `quarkus-redis-client` | `RedisDataSource` para cache e rate limit |
| `quarkus-messaging-kafka` | canais SmallRye/Kafka (produtores e consumidores) |
| `quarkus-scheduler` | jobs do Outbox, e-mails e expiração |
| `quarkus-mailer` | envio SMTP (Auth e notificações) com `MockMailbox` em teste |
| `quarkus-oidc` | validação de JWT do Keycloak |
| `quarkus-security` | `SecurityIdentity`, `@RolesAllowed`, `HttpAuthenticationMechanism` |
| `quarkus-micrometer-registry-prometheus` | métricas em `/q/metrics` |
| `quarkus-opentelemetry` | tracing opcional (desligado por padrão) |

---

## 5. PostgreSQL, transações e persistência

### 5.1 O que o PostgreSQL garante

- **ACID**: Atomicidade (tudo ou nada na transação), Consistência (constraints), Isolamento (transações concorrentes não veem estados inválidos) e Durabilidade (após o commit, sobrevive a falhas).
- O PostgreSQL usa **MVCC** (Multi-Version Concurrency Control): leitores não bloqueiam escritores e vice-versa. Cada transação vê um snapshot; o nível padrão é **READ COMMITTED**.
- Em READ COMMITTED, duas transações podem ler o mesmo saldo antes de qualquer uma escrever → **lost update** ou **overselling** se o código fizer “ler, decidir, gravar” sem lock. É exatamente o problema de estoque resolvido na seção 8.
- **Row locks**: `SELECT ... FOR UPDATE` bloqueia as linhas lidas até o fim da transação; outras transações que tentam `FOR UPDATE` nas mesmas linhas esperam. `FOR UPDATE SKIP LOCKED` ignora linhas já bloqueadas (usado no Outbox e no replay de DLQ).
- **Constraints** são a última linha de defesa: `CHECK (quantity >= 0)`, `CHECK (reserved_quantity <= quantity)`, chaves únicas, FKs. Mesmo que um bug de aplicação tente gravar estado inválido, o banco recusa.

### 5.2 JPA, Hibernate ORM 7 e Panache

- **JPA** é a especificação; **Hibernate ORM** é a implementação usada pelo Quarkus (versão 7.4.17 no BOM).
- **Panache** é uma camada do Quarkus que simplifica JPA: entidades estendem `PanacheEntityBase` e repositórios implementam `PanacheRepositoryBase<Entidade, Id>`, ganhando `persist`, `findById`, `list`, `find`, `count`, `update` etc.

Exemplo de repositório (`order/OrderRepository.java`, abreviado):

```java
@ApplicationScoped
public class OrderRepository implements PanacheRepositoryBase<Order, UUID> {

    public Optional<Order> findByIdWithItems(UUID id) {
        List<Order> result = getEntityManager()
                .createQuery("select distinct o from PurchaseOrder o left join fetch o.items where o.id = :id", Order.class)
                .setParameter("id", id)
                .getResultList();
        return result.stream().findFirst();
    }

    public Optional<Order> findByIdForUpdate(UUID id) {
        return Optional.ofNullable(getEntityManager().find(Order.class, id, LockModeType.PESSIMISTIC_WRITE));
    }
}
```

Conceitos:

- **`left join fetch`**: carrega itens na mesma consulta (evita N+1 e permite usar os itens fora da transação). Em listagens paginadas, o projeto evita `join fetch` de coleção (o Hibernate faria paginação em memória) e usa `OrderSummaryResponse` sem itens.
- **`PESSIMISTIC_WRITE`** em `EntityManager.find`: gera `SELECT ... FOR UPDATE` na linha do pedido.
- **Dirty checking**: dentro de uma transação, alterar campos de uma entidade gerenciada (ex.: `order.confirm(...)`, `item.reserve(...)`) faz o Hibernate emitir `UPDATE` no flush/commit, sem chamar `save`/`update`.
- **`Order` mapeia a tabela `orders`** e usa `@Entity(name = "PurchaseOrder")` para não conflitar com a palavra reservada `ORDER` em JPQL/HQL.
- **`@OneToMany` com `cascade = ALL, orphanRemoval = true`** em `Order` para itens e histórico: persistir o pedido persiste os filhos na mesma transação.
- **IDs UUID gerados na aplicação** (`UUID.randomUUID()`), o que permite conhecer o ID antes do commit (útil para eventos e respostas) e facilita idempotência. Não há `@GeneratedValue` para UUIDs; apenas `OrderStatusHistory` e `StockMovement` usam `BIGSERIAL`/`IDENTITY`.

**Panache × `EntityManager`**: o projeto usa Panache para o básico e `EntityManager` diretamente quando precisa de JPQL dinâmico com filtros opcionais (`ProductRepository.findPage`, `OrderRepository.findPage/feed`), locks ou SQL nativo (relatórios, Outbox, idempotência, auditoria). Saber os dois é importante: Panache é conveniência, não uma caixa-preta.

### 5.3 Modelo de dados

Migrations em `src/main/resources/db/migration` (Flyway 12):

| Migration | O que cria/altera |
|---|---|
| `V1__create_schema.sql` | `products`, `inventory`, `orders`, `order_items`, `outbox_events`, `processed_events` |
| `V2__customers_and_auth.sql` | `customers`, `orders.customer_id` (expandir → backfill → NOT NULL), tabelas `auth_*` e `audit_events` |
| `V3__orders_inventory_payments_notifications.sql` | novos status do pedido, `order_status_history`, `inventory.reserved_quantity`, `stock_reservations`, `stock_movements`, `payments`, `email_outbox`, `idempotency_keys`, `dlq_replays` |
| `V4__align_auth_token_hash_types.sql` | `token_hash` de `CHAR(64)` para `VARCHAR(64)` |

**Flyway** controla a evolução do schema com uma tabela `flyway_schema_history`. Cada migration tem um checksum; alterar um arquivo já aplicado quebra a validação. Por isso a correção de tipo de coluna virou a `V4` em vez de editar a `V2`. As migrations rodam no startup (`quarkus.flyway.migrate-at-start=true`), e o Hibernate está com geração de schema desligada (`schema-management.strategy=none`): **o schema é definido pelas migrations, não pelas entidades**.

Trechos didáticos de DDL:

```sql
-- products: dinheiro com NUMERIC, nunca float/double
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

-- inventory: 1 linha por produto; reservado nunca excede o físico
CREATE TABLE inventory (
    product_id UUID        PRIMARY KEY REFERENCES products (id),
    quantity   INTEGER     NOT NULL CHECK (quantity >= 0),
    updated_at TIMESTAMPTZ NOT NULL
);
ALTER TABLE inventory ADD COLUMN reserved_quantity INTEGER NOT NULL DEFAULT 0
    CHECK (reserved_quantity >= 0);
ALTER TABLE inventory ADD CONSTRAINT chk_inventory_reserved_le_quantity
    CHECK (reserved_quantity <= quantity);
```

Outros destaques de modelagem:

- **`TIMESTAMPTZ`** (timestamp with time zone) para todos os instantes; a aplicação usa `Instant` (UTC). Nunca `timestamp` sem timezone para eventos financeiros.
- **`JSONB`** para payloads de Outbox, metadados de auditoria e resposta idempotente: o banco valida que é JSON e permite consultas/indexação futura.
- **Índices parciais**: `CREATE INDEX idx_orders_confirmed_at ON orders (confirmed_at) WHERE status = 'CONFIRMED';` indexa apenas pedidos confirmados, que são os únicos usados nos relatórios. `idx_stock_reservations_active_expires` idem para reservas ativas.
- **Constraints nomeadas e checks de coerência**: em `orders`, `CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL))` e `CHECK (status <> 'REJECTED' OR rejection_reason IS NOT NULL)` impedem estados inconsistentes.
- **Índices compostos para ordenação paginada**: `idx_orders_created_at_id (created_at DESC, id DESC)` e `idx_orders_customer_created (customer_id, created_at DESC, id DESC)` atendem listagem global e listagem por cliente com a mesma ordem determinística.

### 5.4 Migrations evolutivas: expandir, backfill, contrair

A `V2` precisou adicionar `orders.customer_id NOT NULL` em uma tabela que poderia já ter pedidos. Em vez de `ALTER TABLE ... ADD COLUMN ... NOT NULL` (que falharia com dados existentes), a migration fez:

```sql
-- 1. expandir: coluna opcional + cliente legado
INSERT INTO customers (id, auth_provider, auth_subject, email, name, created_at, updated_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'legacy', 'legacy', 'legacy@local.invalid', 'Cliente legado', now(), now());

ALTER TABLE orders ADD COLUMN customer_id UUID REFERENCES customers (id);

-- 2. backfill
UPDATE orders SET customer_id = '00000000-0000-0000-0000-000000000001' WHERE customer_id IS NULL;

-- 3. contrair
ALTER TABLE orders ALTER COLUMN customer_id SET NOT NULL;
CREATE INDEX idx_orders_customer_created ON orders (customer_id, created_at DESC, id DESC);
```

Esse padrão é conhecido como **expand/contract** e é a forma segura de evoluir schema sem downtime em sistemas reais.

### 5.5 SQL nativo e locking no projeto

**Reserva de estoque** (`InventoryRepository` + `InventoryService`): `getEntityManager().find(InventoryItem.class, productId, LockModeType.PESSIMISTIC_WRITE)` gera `SELECT ... FOR UPDATE`. O serviço bloqueia as linhas em ordem crescente de `product_id` para evitar deadlocks entre pedidos com produtos em comum.

**Claim do Outbox** (`OutboxRepository.claimBatch`): combina CTE, `FOR UPDATE SKIP LOCKED`, `UPDATE ... FROM ... RETURNING` em um único comando atômico:

```sql
WITH candidates AS (
    SELECT id
    FROM outbox_events
    WHERE (status = 'PENDING' AND available_at <= :now)
       OR (status = 'PROCESSING' AND locked_until < :now)
    ORDER BY available_at ASC, created_at ASC, id ASC
    LIMIT :batchSize
    FOR UPDATE SKIP LOCKED
)
UPDATE outbox_events o
SET status = 'PROCESSING',
    locked_until = :lockedUntil
FROM candidates c
WHERE o.id = c.id
RETURNING o.id, o.aggregate_type, o.aggregate_id, o.event_type,
          o.payload::text, o.attempts, o.created_at
```

- `FOR UPDATE SKIP LOCKED` dentro da CTE permite que duas instâncias do publicador rodem ao mesmo tempo sem pegar as mesmas linhas.
- `UPDATE ... FROM candidates` marca como `PROCESSING` e define o **lease** (`locked_until`).
- `RETURNING` devolve os dados já atualizados, evitando um segundo `SELECT`.
- A condição `PROCESSING AND locked_until < :now` recupera eventos de um publicador que caiu após o claim.

**`ON CONFLICT DO NOTHING`** é usado para idempotência (`processed_events`, `idempotency_keys`) e para upserts de cliente (`customers`): o banco resolve a corrida de forma atômica, sem “select e depois insert” sujeito a duplicidade.

**`CAST(:payload AS jsonb)`**: o parâmetro JDBC é uma `String`; o cast faz o PostgreSQL armazenar como JSON binário validado.

### 5.6 Armazenamento de dinheiro e arredondamento

- API e domínio: `BigDecimal` com escala 2.
- Preço unitário no item é um **snapshot**: `OrderItem` copia `product.price` no momento da criação. Alterar o preço do produto depois não muda pedidos existentes.
- `lineTotal = unitPrice * quantity` com `setScale(2, HALF_UP)`; `totalAmount` é a soma dos itens, sempre recalculada no servidor.
- `@Digits(integer = 10, fraction = 2)` na entrada rejeita valores com mais de 2 casas decimais (ex.: `10.999` → `400 VALIDATION_ERROR`) antes de chegar ao banco.
- Relatórios usam `SUM`/`AVG` no PostgreSQL (`NUMERIC`) e arredondam para 2 casas com `HALF_UP` no mapeamento.

---

## 6. Autenticação e autorização

Esta é a parte que mais costuma assustar quem vem de aplicações simples com “login e senha na mesma tabela”. O projeto implementa **dois modos** que produzem a mesma `SecurityIdentity` para o restante da aplicação:

- **OIDC/Keycloak (padrão)**: a identidade é delegada a um provedor externo; a API só valida tokens.
- **Autenticação própria (perfil `own-auth`)**: a aplicação implementa cadastro, senha, sessões, verificação de e-mail e recuperação de senha — para aprender como essas peças funcionam por dentro.

### 6.1 Fundamentos: autenticação × autorização

- **Autenticação (authn)** responde “quem é você?”. Ex.: validar usuário/senha, validar um JWT, resolver uma sessão.
- **Autorização (authz)** responde “o que você pode fazer?”. Ex.: `admin` pode criar produto; `customer` só lê os próprios pedidos.
- **401 Unauthorized** = não autenticado (ou credencial inválida). **403 Forbidden** = autenticado, mas sem permissão. **404** pode ser usado de propósito para esconder a existência de um recurso de outro dono (o projeto faz isso em pedidos/pagamentos).

**Sessão × token**

| Abordagem | Como funciona | Prós | Contras |
|---|---|---|---|
| Sessão opaca | Cookie com ID aleatório; servidor guarda a sessão | Revogação imediata, simples de entender, token não carrega dados | Precisa de armazenamento (DB/Redis); CSRF se cookie |
| JWT (token autocontido) | Token assinado com claims (`sub`, `exp`, `roles`...) | Escala horizontal sem estado, ótimo para APIs/microsserviços | Revogação difícil antes de expirar; tamanho; cuidado com dados sensíveis; não pode ser “só decodificado”, precisa ser **verificado** |

O projeto usa **JWT** no modo OIDC (access token de vida curta emitido pelo Keycloak) e **sessão opaca em cookie** no modo próprio. Ambos são válidos; a escolha depende de quem é o dono da identidade.

### 6.2 OAuth2 e OpenID Connect em 5 minutos

**OAuth2** é um protocolo de **autorização delegada**: permite que um cliente acesse recursos em nome de um usuário (ou de si mesmo) sem ver a senha. Papéis:

- **Resource Owner**: o usuário (dono dos dados).
- **Client**: a aplicação que quer acessar a API (SPA, mobile, backend, serviço).
- **Authorization Server (AS)**: emite tokens (Keycloak).
- **Resource Server**: a API que valida tokens e protege recursos (nossa aplicação Quarkus).

**OIDC (OpenID Connect)** é uma camada de **identidade** sobre OAuth2: adiciona o `id_token` (JWT com dados de quem autenticou) e o endpoint `userinfo`, além do discovery (`/.well-known/openid-configuration`). OAuth2 sozinho não diz “quem é o usuário”; OIDC sim.

**Fluxos (grant types) relevantes**

| Fluxo | Uso | Como funciona | Observação |
|---|---|---|---|
| **Authorization Code + PKCE** | Login de usuários em SPA, mobile, BFF/web | Cliente redireciona ao AS, usuário autentica, AS devolve `code`, cliente troca `code + code_verifier` por tokens | Recomendado para usuários; PKCE protege contra interceptação do code |
| **Client Credentials** | Comunicação máquina-a-máquina (M2M) | Cliente envia `client_id` + `client_secret` e recebe access token | Sem usuário; usado por `orders-service` para relatórios |
| **Refresh Token** | Renovar access token sem novo login | Envia refresh token ao endpoint de token | No realm, `revokeRefreshToken=true` e `refreshTokenMaxReuse=0` (rotação com detecção de reuso) |
| **Direct Access Grants (password)** | Enviar usuário/senha direto ao endpoint de token | `grant_type=password` | **Desencorajado em produção**; habilitado no `orders-web` apenas no realm de dev para facilitar curl/Postman/testes |
| Implicit | Fluxo legado para SPAs | Access token direto na URL | Inseguro; desabilitado |

**JWT (JSON Web Token)** tem três partes separadas por ponto: `header.payload.signature`, codificadas em Base64URL. O payload contém claims. Exemplo de access token do Keycloak usado no projeto (decodificado):

```json
{
  "iss": "http://localhost:8081/realms/orders",
  "sub": "73bb2278-80b1-497b-ac84-4f4563177f5b",
  "aud": "orders-api",
  "azp": "orders-web",
  "email": "customer@orders.local",
  "name": "Cliente Demo",
  "realm_access": { "roles": ["customer"] },
  "exp": 1798599999,
  "iat": 1798599099
}
```

Validação séria de um JWT inclui:

1. **Assinatura** com a chave pública do emissor (obtida em JWKS, `jwks_uri`), garantindo que o token não foi forjado.
2. **`iss`** (emissor) esperado.
3. **`aud`** (audiência) contendo a API (`orders-api`) — evita que um token emitido para outro serviço seja aceito.
4. **`exp`/`nbf`** (validade) e tolerância de clock.
5. **Papéis/escopos** para autorização.

Nunca confie em um JWT só porque ele “decodifica”: qualquer um pode montar um JSON. O Quarkus OIDC faz as validações 1–4; o `@RolesAllowed` cuida da 5.

### 6.3 Keycloak no projeto (modo padrão)

O `docker-compose.yml` sobe `quay.io/keycloak/keycloak:26.8.4` em modo `start-dev --import-realm`, com o arquivo `src/main/resources/keycloak/realm-orders.json` montado em `/opt/keycloak/data/import/`. O realm `orders` é criado automaticamente com:

- **Papéis de realm**: `admin`, `operator`, `analyst`, `support`, `customer`.
- **Usuários de demonstração**: `admin@orders.local` (todos os papéis), `customer@orders.local` (`customer`), `operator@orders.local` (`operator`); senhas em `README.md` (apenas dev).
- **Client `orders-web`**: público, Authorization Code + PKCE (`pkce.code.challenge.method=S256`), Direct Access Grants habilitado só para dev/testes.
- **Client `orders-service`**: confidencial (`orders-service-secret-dev`), `serviceAccountsEnabled=true`; o service account `service-account-orders-service` recebe o papel `analyst`.
- **Client `orders-api`**: cliente de recurso/audiência, sem fluxo habilitado.
- **Protocol mapper `oidc-audience-mapper`** nos clients que emitem tokens: inclui `orders-api` em `aud`.
- **SMTP** apontando para `mailpit:1025`, `resetPasswordAllowed=true`, política de senha (`length(12) and notUsername and notEmail and passwordHistory(3)`), brute force protection (`failureFactor=5`), rotação de refresh token.
- `accessTokenLifespan=900` (15 min).

No `application.properties`, o perfil `dev` configura o Quarkus como **Resource Server**:

```properties
%dev.quarkus.oidc.tenant-enabled=true
%dev.quarkus.oidc.auth-server-url=${OIDC_AUTH_SERVER_URL:http://localhost:8081/realms/orders}
%dev.quarkus.oidc.client-id=${OIDC_CLIENT_ID:orders-api}
%dev.quarkus.oidc.token.audience=${OIDC_AUDIENCE:orders-api}
%dev.quarkus.oidc.roles.role-claim-path=realm_access/roles
```

- `auth-server-url` aponta para o realm; o Quarkus baixa o discovery e o JWKS automaticamente.
- `token.audience=orders-api` exige a audiência correta.
- `roles.role-claim-path=realm_access/roles` diz onde estão os papéis no token do Keycloak. Sem isso, o Quarkus não saberia que `realm_access.roles` são os papéis usados por `@RolesAllowed`.

No perfil `test` padrão, o tenant OIDC fica desligado (`%test.quarkus.oidc.tenant-enabled=false`) e a auth própria é habilitada; o `OidcKeycloakTest` usa um `QuarkusTestProfile` que religa o OIDC e pede ao Keycloak Dev Services para importar o mesmo realm:

```java
public static class KeycloakProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of(
                "quarkus.oidc.tenant-enabled", "true",
                "quarkus.oidc.client-id", "orders-api",
                "quarkus.oidc.token.audience", "orders-api",
                "quarkus.oidc.roles.role-claim-path", "realm_access/roles",
                "quarkus.keycloak.devservices.realm-path", "keycloak/realm-orders.json",
                "quarkus.keycloak.devservices.realm-name", "orders",
                "quarkus.keycloak.devservices.image-name", "quay.io/keycloak/keycloak:26.8.4",
                "app.auth.own.enabled", "false");
    }
}
```

### 6.4 Como a API usa a identidade (igual nos dois modos)

Independentemente de o token vir do Keycloak ou de uma sessão própria, o Quarkus Security expõe uma `SecurityIdentity` com:

- **principal** (nome/e-mail),
- **papéis** (`identity.hasRole("admin")`),
- **atributos** (`sub`, `email`, `name`, `auth_provider`).

Os recursos usam `@RolesAllowed`:

```java
@POST
@RolesAllowed({"customer", "admin"})
public Response create(@Valid CreateOrderRequest request, ...) { ... }

@GET
@Path("/{id}")
@RolesAllowed({"customer", "support", "admin"})
public OrderResponse getById(@PathParam("id") String id) { ... }

@Path("/api/reports")
@RolesAllowed({"admin", "analyst"})
public class ReportingResource { ... }
```

A matriz completa está no `README.md`. O ponto crucial é que **papel não é suficiente**: um `customer` pode acessar `GET /api/orders/{id}`, mas só se o pedido for dele. Isso é **ownership** (controle por dono), implementado no serviço:

```java
// OrderService
private void authorizeRead(Order order) {
    if (currentCustomerService.isStaff()) {   // admin ou support
        return;
    }
    Customer current = currentCustomerService.requireCurrent();
    if (!order.getCustomerId().equals(current.getId())) {
        // 404 e não 403: não revela que o pedido de outro cliente existe
        throw orderNotFound(order.getId());
    }
}
```

E a listagem filtrada:

```java
private UUID customerFilter() {
    return currentCustomerService.isStaff() ? null : currentCustomerService.requireCurrent().getId();
}
// OrderRepository.findPage(status, customerFilter, ...) adiciona "and o.customerId = :customerId"
```

Se a verificação fosse só no recurso REST (ex.: `if (order.getCustomerId() != current)`, mas o serviço de listagem não filtrasse), haveria **IDOR** (Insecure Direct Object Reference). O projeto aplica a regra na camada de serviço e repete nos testes (`OidcKeycloakTest`, `OrderFeaturesTest`).

**Provisionamento do cliente (JIT – Just In Time)**

O token traz `sub` (identificador estável do usuário no IdP) e `email`/`name`. A aplicação mantém uma tabela `customers` própria para dados de negócio, ligada à identidade por `(auth_provider, auth_subject)`:

```java
// CurrentCustomerService.requireCurrent()
String provider = claimOrAttribute("auth_provider", "oidc");
String subject = claimOrAttribute("sub", identity.getPrincipal().getName());
String email = claimOrAttribute("email", subject + "@unknown.local");
String name = claimOrAttribute("name", email);

Customer customer = customers.findByAuthIdentity(provider, subject).orElse(null);
if (customer != null) return customer;

// upsert atômico: duas primeiras requisições simultâneas não duplicam o cliente
entityManager.createNativeQuery("""
        INSERT INTO customers (id, auth_provider, auth_subject, email, name, created_at, updated_at)
        VALUES (:id, :provider, :subject, :email, :name, :now, :now)
        ON CONFLICT (auth_provider, auth_subject) DO NOTHING
        """).executeUpdate();
return customers.findByAuthIdentity(provider, subject).orElseThrow(...);
```

`claimOrAttribute` primeiro tenta ler o claim do `JsonWebToken` (OIDC) e depois atributos da `SecurityIdentity` (auth própria e `@TestSecurity`). No OIDC, o `JsonWebToken` está disponível porque `quarkus-oidc` registra esse bean; por isso a injeção usa `Instance<JsonWebToken>` (pode não existir quando o OIDC está desligado).

**Por que provisionar por `sub` e não por e-mail?** O e-mail pode mudar no provedor; o `sub` é estável. Além disso, dois provedores diferentes podem ter o mesmo e-mail para pessoas diferentes — daí a chave composta `(provider, subject)`.

### 6.5 Recuperação de senha e login social com Keycloak

**Recuperação de senha (fluxo hospedado)** — o usuário acessa a página de login do realm, clica em “Esqueci minha senha”, informa o e-mail; o Keycloak gera um token de ação de uso único, envia o e-mail via SMTP e mostra a página de definição de nova senha, onde a política do realm é aplicada. A aplicação nunca vê a senha nem o token.

**Disparo administrativo** — para uma UI própria de “esqueci minha senha”, a API pode chamar a Admin REST API do Keycloak:

```bash
PUT /admin/realms/orders/users/{id}/execute-actions-email?client_id=orders-web&redirect_uri=http://localhost:3000/reset-password&lifespan=900
Body: ["UPDATE_PASSWORD"]
```

Isso exige um service account com permissão de administração de usuários (mínimo privilégio, de preferência com fine-grained admin permissions) e nunca deve ser exposto sem rate limit e resposta genérica. O fluxo foi validado manualmente neste projeto com Keycloak + Mailpit: o e-mail chegou, o link foi aberto, a nova senha foi aceita, a antiga passou a falhar e a nova autenticou. O assunto padrão (“Update Your Account”) está em inglês e pode ser localizado no tema do Keycloak.

**Login social (Google/GitHub)** — usa **Identity Brokering** do Keycloak: o Keycloak atua como cliente OAuth/OIDC do Google/GitHub e continua sendo o emissor dos tokens para a nossa API. O script `scripts/configure-social-login.sh` usa `kcadm.sh` dentro do container para criar/atualizar os provedores com credenciais vindas de variáveis de ambiente. Callbacks a cadastrar: `http://localhost:8081/realms/orders/broker/google/endpoint` (e `.../github/endpoint`). A API não muda em nada.

Cuidados de segurança: só vincule automaticamente contas com `email_verified=true` do provedor; caso contrário, exija confirmação (evita *account takeover*). Em produção, desabilite Direct Access Grants, use HTTPS em tudo, restrinja redirect URIs e guarde segredos em cofre.

### 6.6 Autenticação própria (trilha didática)

O módulo `auth` só é ativado quando `app.auth.own.enabled=true` (perfil `own-auth` e testes padrão). No modo OIDC, os endpoints `/api/auth/**` respondem `404 AUTH_MODE_DISABLED`.

**Modelo de dados** (`V2` + `V4`):

- `auth_users`: `id`, `email`, `email_normalized` (único), `name`, `password_hash`, `status` (`PENDING_VERIFICATION`, `ACTIVE`, `DISABLED`), `email_verified_at`, `failed_login_attempts`, `locked_until`, `password_changed_at`.
- `auth_user_roles`: `(user_id, role)`.
- `auth_sessions`: `token_hash` (SHA-256 único), `expires_at`, `revoked_at`, `ip_address`, `user_agent`.
- `auth_one_time_tokens`: `purpose` (`EMAIL_VERIFICATION`, `PASSWORD_RESET`), `token_hash`, `expires_at`, `used_at`.
- `customers` continua sendo o perfil de negócio; o vínculo é `auth_provider='own'`, `auth_subject=<id do auth_user>`.

**Senhas: Argon2id**

Senhas nunca são armazenadas em texto puro nem com hash rápido (MD5/SHA). São funções de hash **lentas e com custo de memória** (memory-hard), para dificultar ataques de força bruta com GPU/ASIC. O projeto usa **Argon2id** via BouncyCastle:

```java
// PasswordHasher (parâmetros padrão: 19 MiB, 2 iterações, paralelismo 1)
public String hash(String rawPassword) {
    byte[] salt = new byte[SALT_BYTES];
    random.nextBytes(salt);
    byte[] hash = derive(rawPassword, salt, memoryKb, iterations, parallelism, HASH_BYTES);
    return "$argon2id$v=19$m=%d,t=%d,p=%d$%s$%s".formatted(
            memoryKb, iterations, parallelism, B64.encodeToString(salt), B64.encodeToString(hash));
}

public boolean matches(String rawPassword, String encoded) {
    // ... parse do formato PHC ...
    byte[] actual = derive(rawPassword, salt, m, t, p, expected.length);
    return MessageDigest.isEqual(expected, actual);   // comparação em tempo constante
}
```

- **Salt** aleatório por senha: duas senhas iguais geram hashes diferentes (impede rainbow tables).
- **Formato PHC** (`$argon2id$v=19$m=19456,t=2,p=1$salt$hash`): guarda algoritmo e parâmetros junto ao hash, permitindo migrar parâmetros depois.
- **Comparação em tempo constante** (`MessageDigest.isEqual`): evita *timing attack*.
- **Hash descartável** (`dummyHash`): quando o e-mail não existe, o login ainda executa um `matches` contra um hash falso, para que o tempo de resposta não revele se a conta existe.
- Os parâmetros usados são o mínimo recomendado pelo OWASP (19 MiB, t=2, p=1); em produção, calibre conforme o hardware.

**Sessões opacas e cookies**

No login, a aplicação gera um token aleatório de 256 bits (`SecureRandom`, Base64URL), guarda apenas o **SHA-256** no banco e envia o valor bruto no cookie:

```java
String rawToken = SecureTokens.generate();
Instant expiresAt = now.plus(sessionTtl);
sessions.persist(AuthSession.issue(user, SecureTokens.sha256Hex(rawToken), expiresAt, now,
        truncate(ip, 64), truncate(userAgent, 255)));
```

```java
// AuthResource.sessionCookie (montagem manual do Set-Cookie)
StringBuilder builder = new StringBuilder(cookieName).append('=').append(value)
        .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(maxAge.toSeconds());
if (cookieSecure) {
    builder.append("; Secure");
}
```

- **HttpOnly**: JavaScript da página não lê o cookie (mitiga XSS de roubo de sessão).
- **SameSite=Lax**: o cookie não é enviado em POST/PUT cross-site (mitiga CSRF na maioria dos casos; para produção, adicione token CSRF e verificação de `Origin`).
- **Secure** (`app.auth.cookie-secure=true` em `%prod`): só trafega em HTTPS.
- O banco guarda só o hash: se o banco vazar, os tokens brutos não estão lá.
- Logout revoga a sessão (`revoked_at`); reset e troca de senha revogam **todas** as sessões do usuário.

**Resolução da sessão em cada requisição**

`OwnSessionAuthenticationMechanism` implementa `HttpAuthenticationMechanism` do Quarkus Security:

```java
public Uni<SecurityIdentity> authenticate(RoutingContext context, IdentityProviderManager identityProviderManager) {
    if (!enabled) return Uni.createFrom().nullItem();
    Cookie cookie = context.request().getCookie(cookieName);
    if (cookie == null || cookie.getValue() == null || cookie.getValue().isBlank()) {
        return Uni.createFrom().nullItem();
    }
    String rawToken = cookie.getValue();
    return Uni.createFrom().deferred(() -> sessionService.resolve(rawToken)
                    .map(OwnSessionAuthenticationMechanism::toIdentity)
                    .map(Uni.createFrom()::item)
                    .orElseGet(Uni.createFrom()::nullItem))
            .runSubscriptionOn(Infrastructure.getDefaultWorkerPool());
}

private static SecurityIdentity toIdentity(AuthIdentity user) {
    return QuarkusSecurityIdentity.builder()
            .setPrincipal((java.security.Principal) () -> user.email())
            .addRoles(user.roles())
            .addAttribute("auth_provider", "own")
            .addAttribute("sub", user.id().toString())
            .addAttribute("email", user.email())
            .addAttribute("name", user.name())
            .build();
}
```

- O acesso ao banco é bloqueante; por isso a resolução roda no **worker pool** (`runSubscriptionOn`), não no event loop do Vert.x.
- Se não há cookie/sessão válida, retorna item nulo → a requisição segue anônima; se o endpoint exigir papel, o Quarkus responde 401 com o challenge.
- `AuthSessionService.resolve` retorna `Optional<AuthIdentity>` vazio quando a sessão está expirada, revogada ou o usuário não está `ACTIVE`.

**Cadastro e verificação de e-mail**

```java
@Transactional
public AuthUserResponse register(RegisterRequest request, String ip) {
    String normalized = normalize(request.email());
    if (users.findByEmailNormalized(normalized).isPresent()) {
        throw new ConflictException("EMAIL_ALREADY_REGISTERED", "Já existe uma conta com este e-mail.");
    }
    PasswordPolicy.validate(request.password(), request.email(), request.name().trim());
    AuthUser user = AuthUser.register(UUID.randomUUID(), email, normalized, request.name().trim(),
            passwordHasher.hash(request.password()), "customer", now);
    users.persist(user);
    users.flush();
    issueTokenAndEmail(user, TokenPurpose.EMAIL_VERIFICATION, emailVerificationTtl, now);
    return toResponse(user);
}
```

`issueTokenAndEmail` invalida tokens anteriores do mesmo propósito, gera um token cru, persiste apenas o hash com expiração e envia o e-mail com o link (`AuthEmailService` via Quarkus Mailer). O usuário fica `PENDING_VERIFICATION` e o login é bloqueado (`403 EMAIL_NOT_VERIFIED`) até `/verify-email` consumir o token (`used_at` preenchido, `status=ACTIVE`).

**Login, bloqueio e timing**

```java
@Transactional(dontRollbackOn = {InvalidCredentialsException.class, AccountLockedException.class,
        EmailNotVerifiedException.class, AccountDisabledException.class})
public LoginResult login(LoginRequest request, String ip, String userAgent) {
    rateLimiter.check("login-ip", ip, loginPerIp, rateLimitWindow);
    AuthUser user = users.findByEmailNormalized(normalize(request.email())).orElse(null);
    if (user == null) {
        passwordHasher.matches(request.password(), dummyHash);   // equaliza tempo
        throw new InvalidCredentialsException();
    }
    if (user.isLocked(now)) throw new AccountLockedException(...);
    if (!passwordHasher.matches(request.password(), user.getPasswordHash())) {
        user.recordFailedLogin(maxFailedLogins, lockDuration, now);
        throw new InvalidCredentialsException();
    }
    if (user.getStatus() == AuthUserStatus.PENDING_VERIFICATION) throw new EmailNotVerifiedException();
    user.resetLoginFailures(now);
    // cria sessão e retorna token cru + dados do usuário
}
```

- `recordFailedLogin` incrementa o contador e, ao atingir 5, define `locked_until = now + 15m` e zera o contador.
- `dontRollbackOn` é essencial: sem ele, lançar `InvalidCredentialsException` faria rollback do incremento de tentativas e o bloqueio nunca funcionaria.
- Mensagens de erro são genéricas (`E-mail ou senha inválidos.`), sem distinguir e-mail inexistente de senha errada.

**Recuperação de senha**

```java
@Transactional
public void forgotPassword(String email, String rawIp) {
    rateLimiter.check("forgot-ip", rawIp, forgotPerIp, rateLimitWindow);
    String normalized = normalize(email);
    rateLimiter.check("forgot-email", normalized, forgotPerEmail, rateLimitWindow);
    Instant now = clock.instant();
    users.findByEmailNormalized(normalized)
            .filter(user -> user.getStatus() != AuthUserStatus.DISABLED)
            .ifPresent(user -> {
                issueTokenAndEmail(user, TokenPurpose.PASSWORD_RESET, passwordResetTtl, now);
                audit.record("user", user.getId().toString(), "PASSWORD_RESET_REQUESTED", ...);
            });
    // Sempre 202; não revela se o e-mail está cadastrado.
}

@Transactional
public void resetPassword(String rawToken, String newPassword, String ip) {
    Instant now = clock.instant();
    AuthOneTimeToken token = requireValidToken(rawToken, TokenPurpose.PASSWORD_RESET, now);
    AuthUser user = token.getUser();
    PasswordPolicy.validate(newPassword, user.getEmail(), user.getName());
    if (passwordHasher.matches(newPassword, user.getPasswordHash())) throw new InvalidRequestException("PASSWORD_REUSE", ...);
    user.changePassword(passwordHasher.hash(newPassword), now);
    token.markUsed(now);
    tokens.invalidateActive(user.getId(), TokenPurpose.PASSWORD_RESET, now);
    sessions.revokeAllForUser(user.getId(), now);
    emailService.sendPasswordChanged(user.getEmail(), user.getName());
    audit.record("user", user.getId().toString(), "PASSWORD_RESET_COMPLETED", ...);
}
```

Garantias do fluxo:

1. `forgot` sempre responde `202` com a mesma mensagem, exista ou não a conta (anti-enumeração).
2. O token tem 256 bits, TTL curto (15 min), é de uso único e só o hash é armazenado.
3. Emitir um novo token invalida os anteriores do mesmo propósito.
4. Reset bem-sucedido: troca o hash, marca o token como usado, invalida outros tokens, revoga todas as sessões, envia e-mail de aviso e audita.
5. Troca de senha (`/password/change`) exige a senha atual e também revoga todas as sessões.

**Rate limit no Redis**

```java
public void check(String scope, String identifier, int limit, Duration window) {
    String key = PREFIX + scope + ":" + SecureTokens.sha256Hex(identifier);
    long count = values.incr(key);
    if (count == 1) keys.expire(key, window);
    if (count > limit) throw new TooManyRequestsException("RATE_LIMIT_EXCEEDED", ...);
}
```

- Janela fixa iniciada no primeiro incremento; `INCR` é atômico no Redis.
- O identificador é armazenado como hash (não coloca e-mails em claro nas chaves).
- Em falha do Redis, o limitador **falha aberto** (loga aviso e deixa passar) para não derrubar login/recuperação; é uma escolha de disponibilidade que pode ser revista (fail-closed) em cenários mais sensíveis.

**Auditoria**

`AuditService.record` delega para `AuditWriter`, anotado com `@Transactional(REQUIRES_NEW)`. Assim até um login falho (que lança exceção e sofreria rollback) deixa registro em `audit_events` com ação, ator, IP, `request_id` e metadados JSON. Falhas de auditoria são logadas e não derrubam o fluxo principal.

### 6.7 Fluxos completos em diagramas

**OIDC Authorization Code + PKCE (login de usuário)**

```mermaid
sequenceDiagram
    actor U as Usuário
    participant C as Cliente (SPA/BFF)
    participant K as Keycloak
    participant A as Orders API
    U->>C: acessa o sistema
    C->>C: gera code_verifier, code_challenge=S256(verifier), state
    C->>K: /auth?response_type=code&client_id=orders-web&redirect_uri=...&code_challenge=...&state=...
    U->>K: autentica (senha, Google/GitHub, MFA)
    K-->>C: redirect_uri?code=...&state=...
    C->>C: valida state
    C->>K: /token (code + code_verifier)
    K-->>C: access_token (aud=orders-api) + refresh_token + id_token
    C->>A: GET /api/orders (Authorization: Bearer access_token)
    A->>A: valida assinatura (JWKS), iss, aud, exp e extrai papéis
    A-->>C: 200 (somente pedidos do sub) ou 401/403
```

**Client Credentials (M2M)**

```mermaid
sequenceDiagram
    participant S as Serviço integrador
    participant K as Keycloak
    participant A as Orders API
    S->>K: POST /token grant_type=client_credentials (client_id=orders-service, secret)
    K-->>S: access_token (sub=service-account..., roles=[analyst], aud=orders-api)
    S->>A: GET /api/reports/... (Bearer token)
    A-->>S: 200 relatório (ou 403 se acessar catálogo)
```

**Recuperação de senha na auth própria**

```mermaid
sequenceDiagram
    actor U as Usuário
    participant A as Orders API
    participant DB as PostgreSQL
    participant R as Redis
    participant M as Mailpit/SMTP
    U->>A: POST /api/auth/password/forgot {email}
    A->>R: INCR ratelimit:forgot-email:hash(email) (limite por e-mail/IP)
    A->>DB: se usuário existir: invalida tokens antigos, grava hash do novo token (15 min)
    A->>M: envia link https://app/reset-password?token=token_cru
    A-->>U: 202 mensagem genérica (sempre)
    U->>A: POST /api/auth/password/reset {token, newPassword}
    A->>DB: busca hash do token, valida propósito, expiração, uso e política
    A->>DB: troca password_hash, marca token usado, revoga todas as sessões, audita
    A->>M: e-mail "senha alterada"
    A-->>U: 204
    U->>A: POST /api/auth/login {email, nova senha}
    A->>DB: verifica Argon2id, cria novo token de sessão (hash no banco)
    A-->>U: 200 + Set-Cookie orders_session=token_cru (HttpOnly, SameSite=Lax)
```

### 6.8 Keycloak × auth própria: quando usar cada um

| Critério | Keycloak/OIDC | Auth própria |
|---|---|---|
| Senhas e recuperação | Delegadas ao IdP (testado, maduro) | Implementação própria (estudo) |
| Login social | Identity Brokering pronto | Precisaria implementar federação |
| MFA/WebAuthn | Suportado pelo Keycloak | Não implementado |
| Revogação de sessão | Sessões e refresh no Keycloak | Imediata em cada requisição (sessão opaca) |
| Superfície de ataque | Menor na aplicação; concentrada no IdP | Toda na aplicação |
| Complexidade de operação | Mais um componente (Keycloak + banco) | Menos componentes |
| Uso recomendado | Produção / sistema real | Aprender os mecanismos ou sistemas simples sem IdP |

**Checklist de produção (OIDC)**: HTTPS obrigatório; desligar Direct Access Grants; PKCE obrigatório; access token curto (5–15 min); refresh com rotação; MFA para admin; SMTP real com SPF/DKIM/DMARC; temas/localização; backup do banco do Keycloak; limitar privilégios do client administrativo; monitorar eventos de login; desabilitar `sslRequired=none`.

**Checklist de produção (auth própria)**: CSRF token/verificação de Origin; CSP e headers de segurança; HSTS; rate limit fail-closed ou com degradação controlada; verificação de senhas vazadas (HIBP k-anonymity); MFA; notificação de novo login; rotação de chaves; testes de segurança; limite de tentativas por conta + IP; revisão de logs para não vazar PII; política de retenção de sessões/auditoria (LGPD).

---

## 7. Kafka, mensageria e arquitetura de eventos

### 7.1 Por que mensageria? O problema do dual write

No fluxo de um pedido, precisamos fazer duas coisas: **gravar no PostgreSQL** e **avisar o restante do sistema** (cobrança, estoque, notificação). Se o código fizer:

```java
orders.persist(order);          // banco
kafkaProducer.send(event);      // broker
```

há duas falhas possíveis:

1. O banco confirma e o processo cai antes de enviar ao Kafka → **evento perdido**; o pedido nunca será processado.
2. O Kafka confirma e o banco faz rollback (ou o processo cai antes do commit) → **evento fantasma**; o consumidor processa um pedido que não existe.

Não dá para envolver PostgreSQL e Kafka em uma transação ACID comum (XA/2PC existe, mas é complexo e frágil). O **Transactional Outbox** resolve isso: o evento é gravado **na mesma transação** do dado de negócio, em uma tabela no próprio banco; um publicador separado lê essa tabela e envia ao Kafka, podendo repetir até ter certeza. O resultado é **consistência eventual** com entrega **at-least-once**; o consumidor precisa ser **idempotente**.

### 7.2 Fundamentos do Kafka

Kafka é um **log distribuído e particionado**, não uma fila tradicional (mensagens não “desaparecem” ao serem lidas; ficam retidas até a política de retenção).

| Conceito | Explicação |
|---|---|
| **Broker** | Servidor Kafka. No laboratório há um nó (KRaft, sem ZooKeeper); em produção, pelo menos 3 |
| **Tópico** | Canal lógico, dividido em partições. Ex.: `order-events`, `payment-events` |
| **Partição** | Log ordenado e imutável; cada mensagem tem um **offset** crescente na partição. É a unidade de paralelismo e ordem |
| **Chave (key)** | Define a partição (`hash(key) % partições`). Mensagens com a mesma chave vão para a mesma partição e são entregues **na ordem** |
| **Produtor** | Envia registros. `acks=all` + `enable.idempotence=true` (padrão no Kafka moderno) evitam duplicatas por retry do próprio produtor, mas **não** substituem idempotência do consumidor em um fluxo ponta a ponta |
| **Consumidor** | Lê partições atribuídas ao seu grupo. Cada leitura avança o **offset** |
| **Consumer group** | Grupo de consumidores que divide as partições de um tópico (cada partição é lida por um consumidor do grupo por vez). Escala horizontal |
| **Offset commit** | Marca até onde o grupo processou. Se o consumidor cai antes do commit, a mensagem é reentregue |
| **Retenção** | Tempo/tamanho que o tópico guarda mensagens (ex.: 7 dias). Consumidor parado além disso pode perder mensagens |
| **Rebalance** | Redistribuição de partições quando consumidores entram/saem do grupo |

**Semânticas de entrega**

- **At-most-once**: confirma o offset antes de processar; pode perder em falha.
- **At-least-once**: processa e só então confirma; em falha, reentrega (pode duplicar).
- **Exactly-once**: possível dentro do ecossistema Kafka com transações (EOS) em cenários específicos (Kafka→Kafka, offsets transacionais). **Não** cobre efeitos em bancos externos nem gateways de pagamento. Por isso este projeto **não afirma exactly-once**: usa at-least-once + idempotência no consumidor, o que garante efeito único por evento no banco.

Neste projeto, cada pedido é publicado com **chave = `orderId`**, então os eventos de um mesmo pedido (`order.created`, `payment.requested`, `payment.approved`...) vão para a mesma partição e são processados em ordem. Eventos de pedidos diferentes podem ser processados em paralelo (3 partições). Em testes, uma duplicata é simulada enviando o mesmo payload duas vezes com a mesma chave.

### 7.3 SmallRye Reactive Messaging e a configuração no Quarkus

O Quarkus usa **MicroProfile Reactive Messaging** com a implementação **SmallRye Reactive Messaging** e o conector Kafka. Em vez de usar `KafkaProducer`/`KafkaConsumer` diretamente na lógica de negócio, declaramos **canais** no `application.properties`:

```properties
# saída (produtor) — tópico order-events
mp.messaging.outgoing.order-events-out.connector=smallrye-kafka
mp.messaging.outgoing.order-events-out.topic=order-events
mp.messaging.outgoing.order-events-out.key.serializer=org.apache.kafka.common.serialization.StringSerializer
mp.messaging.outgoing.order-events-out.value.serializer=org.apache.kafka.common.serialization.StringSerializer
mp.messaging.outgoing.order-events-out.max-block-ms=5000

# entrada (consumidor) — mesmo tópico, grupo order-service
mp.messaging.incoming.order-events-in.connector=smallrye-kafka
mp.messaging.incoming.order-events-in.topic=order-events
mp.messaging.incoming.order-events-in.group.id=order-service
mp.messaging.incoming.order-events-in.auto.offset.reset=earliest
mp.messaging.incoming.order-events-in.failure-strategy=dead-letter-queue
mp.messaging.incoming.order-events-in.dead-letter-queue.topic=order-events-dlq

# canal de pagamentos (tópico próprio)
mp.messaging.outgoing.payment-events-out.topic=payment-events
mp.messaging.incoming.payment-events-in.topic=payment-events
mp.messaging.incoming.payment-events-in.group.id=payment-service
mp.messaging.incoming.payment-events-in.failure-strategy=dead-letter-queue
mp.messaging.incoming.payment-events-in.dead-letter-queue.topic=payment-events-dlq
```

O **produtor** é um `MutinyEmitter<String>` injetado com `@Channel`. O `OutboxPublisher` envia com chave e espera o ack do broker:

```java
private final Instance<MutinyEmitter<String>> orderEmitter;
private final Instance<MutinyEmitter<String>> paymentEmitter;

private void send(OutboxEvent event) {
    Message<String> message = Message.of(event.payload())
            .addMetadata(OutgoingKafkaRecordMetadata.<String>builder()
                    .withKey(event.aggregateId())     // chave = id do pedido
                    .build());
    MutinyEmitter<String> emitter = event.eventType().startsWith("payment.")
            ? paymentEmitter.get()
            : orderEmitter.get();
    emitter.sendMessage(message).await().atMost(config.sendTimeout());
}
```

- `sendMessage(message)` retorna `Uni<Void>` que **só completa quando o Kafka confirma (write acknowledgement)**; `await().atMost(timeout)` limita a espera (10 s em produção, 2 s em teste) para o publicador não ficar preso com o broker fora.
- O payload é `String` JSON. Evita-se acoplar o produtor a um serializador específico e mantém o evento legível para depuração. Em sistemas maiores, considere Avro/Protobuf + schema registry.
- `Instance<...>` é resolvido sob demanda (ver seção 4.2): o scheduler pode rodar antes de o canal conectar; sem eventos pendentes, o emissor nem é acessado.

O **consumidor** de pedidos:

```java
@ApplicationScoped
public class OrderEventsConsumer {

    @Incoming("order-events-in")
    @Blocking
    @Retry(maxRetries = 3, delay = 300)
    public void onOrderEvent(String payload) {
        OrderCreatedEvent event = parse(payload);
        SettlementOutcome outcome = settlementService.handle(event);
        LOG.debugf("Evento order.created processado eventId=%s pedidoId=%s resultado=%s",
                event.eventId(), event.orderId(), outcome);
    }

    private OrderCreatedEvent parse(String payload) {
        try {
            OrderCreatedEvent event = objectMapper.readValue(payload, OrderCreatedEvent.class);
            if (event.eventId() == null || event.orderId() == null) {
                throw new IllegalArgumentException("Evento order.created sem eventId ou orderId");
            }
            return event;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Payload de order.created inválido: " + e.getOriginalMessage(), e);
        }
    }
}
```

- `@Incoming("order-events-in")` assina o canal.
- `@Blocking` indica que o método faz I/O bloqueante (JDBC) e deve rodar numa worker thread, não no event loop do Vert.x.
- `@Retry` repete erros transitórios; payload inválido também é retentado (o retry não distingue o tipo) e depois vai para DLQ.
- O método não é transacional de propósito: cada tentativa chama `settlementService.handle`, que abre sua própria transação.

O consumidor de pagamentos usa o mesmo padrão, mas um único método roteia pelo campo `eventType` do JSON:

```java
switch (eventType) {
    case PaymentRequestedEvent.EVENT_TYPE ->
            paymentService.handleRequested(objectMapper.treeToValue(node, PaymentRequestedEvent.class));
    case PaymentResultEvent.APPROVED_EVENT, PaymentResultEvent.DECLINED_EVENT ->
            orderPaymentResultService.handle(objectMapper.treeToValue(node, PaymentResultEvent.class));
    case PaymentCancelRequestedEvent.EVENT_TYPE -> {
        PaymentCancelRequestedEvent event = objectMapper.treeToValue(node, PaymentCancelRequestedEvent.class);
        paymentService.cancelPendingForOrder(event.orderId(), event.reason());
    }
    default -> throw new IllegalArgumentException("Tipo de evento de pagamento desconhecido: " + eventType);
}
```

### 7.4 O padrão Outbox passo a passo

**Tabela `outbox_events`**

| Coluna | Papel |
|---|---|
| `id` (UUID) | ID do evento; vira `eventId` no payload e chave de idempotência do consumidor |
| `aggregate_type` / `aggregate_id` | Tipo e ID do agregado (`Order`, id do pedido). `aggregate_id` vira a chave Kafka |
| `event_type` | `order.created`, `payment.requested`, `payment.approved`, `payment.declined`, `payment.cancel-requested` |
| `payload` (JSONB) | Evento completo serializado |
| `status` | `PENDING`, `PROCESSING`, `PUBLISHED` |
| `attempts` | Tentativas de envio que falharam |
| `available_at` | Quando o evento pode ser reivindicado (para backoff) |
| `locked_until` | Lease de quem está com o evento em `PROCESSING` |
| `last_error` | Último erro (truncado em 1000 caracteres) |
| `created_at` / `published_at` | Auditoria temporal |

**1) Gravação atômica com a regra de negócio**

No `OrderService.create`, depois de `orders.persist(order)`, o evento é inserido pelo `OutboxWriter`, que usa o `EntityManager` da transação corrente (não abre transação própria):

```java
UUID eventId = UUID.randomUUID();
OrderCreatedEvent event = OrderMapper.toCreatedEvent(eventId, order, now);
outboxWriter.enqueue(eventId, OrderCreatedEvent.AGGREGATE_TYPE, orderId.toString(),
        OrderCreatedEvent.EVENT_TYPE, event, now);
```

```java
// OutboxWriter.enqueue
entityManager.createNativeQuery("""
        INSERT INTO outbox_events
            (id, aggregate_type, aggregate_id, event_type, payload, status, attempts, available_at, created_at)
        VALUES
            (:id, :aggregateType, :aggregateId, :eventType, CAST(:payload AS jsonb), 'PENDING', 0, :now, :now)
        """)
        .setParameter(...)
        .executeUpdate();
```

Se o pedido falhar (constraint, validação, erro de banco), o rollback remove o evento também. Se o evento falhar, o pedido também é revertido. **Não existe pedido sem evento nem evento sem pedido.**

**2) Reivindicação (claim) com lease**

O `OutboxPublisher` roda a cada 1 s. Em vez de `SELECT` seguido de `UPDATE` (sujeito a corrida entre instâncias), usa um único comando atômico com `FOR UPDATE SKIP LOCKED` (SQL mostrado na seção 5.5). O resultado:

- eventos `PENDING` com `available_at <= now` **ou** `PROCESSING` com lease expirado são selecionados;
- até `batch-size` (20) por ciclo;
- ficam `PROCESSING` com `locked_until = now + lease` (30 s);
- outra instância do publicador não pega os mesmos eventos (`SKIP LOCKED`).

**3) Envio e confirmação**

Para cada evento do lote, fora de qualquer transação de banco, o publisher envia ao Kafka e aguarda o ack. Depois, em transação curta `REQUIRES_NEW`:

- sucesso: `markPublished` grava `PUBLISHED`, `published_at`, limpa `locked_until` e `last_error`;
- falha: `markFailed` volta para `PENDING`, incrementa `attempts`, grava `last_error` e `available_at = now + backoff`.

O **backoff exponencial com teto** está isolado em `OutboxBackoff` (testado em unidade):

```java
public static Duration delayForFailure(int previousAttempts, Duration base, Duration max) {
    int exponent = Math.min(Math.max(previousAttempts, 0), 20);
    Duration delay;
    try {
        delay = base.multipliedBy(1L << exponent);   // base, 2*base, 4*base...
    } catch (ArithmeticException overflow) {
        return max;
    }
    return delay.compareTo(max) > 0 ? max : delay;
}
```

Com `base=1s` e `max=60s`: 1 s, 2 s, 4 s, 8 s, 16 s, 32 s, 60 s, 60 s…

**4) Falha no meio do lote**

Se um envio falha, é provável que o broker esteja indisponível. Em vez de gastar o timeout de envio em cada evento restante (o que poderia levar mais que o lease), o publisher devolve os eventos restantes do lote para `PENDING` com backoff e encerra o ciclo:

```java
for (int j = i + 1; j < batch.size(); j++) {
    OutboxEvent remaining = batch.get(j);
    Instant remainingNext = clock.instant().plus(OutboxBackoff.delayForFailure(
            remaining.attempts(), config.baseBackoff(), config.maxBackoff()));
    safeMarkFailed(remaining.id(), "Não publicado: falha anterior no lote (" + error + ")", remainingNext);
}
break;
```

**5) Roteamento por tipo de evento**

O publisher decide o canal pelo prefixo do `event_type`: `payment.*` → `payment-events-out`; os demais (`order.created`) → `order-events-out`. O tópico `payment-events` é consumido por `payment-service`, e as DLQs são `order-events-dlq` e `payment-events-dlq`.

**Cenários de falha do publicador**

| Cenário | O que acontece | Resultado |
|---|---|---|
| Processo cai após claim, antes de enviar | Evento fica `PROCESSING` até o lease expirar | Após 30 s, outra instância (ou a mesma ao voltar) reivindica e envia |
| Envio falha (broker fora) | `markFailed` → `PENDING` com backoff | Nova tentativa automática; nada é perdido |
| Broker confirma, processo cai antes de `markPublished` | Lease expira e evento é reenviado | **Duplicata** no Kafka; consumidor idempotente ignora |
| Ack se perde / timeout no cliente | Publisher trata como falha e reenvia | Pode duplicar; idempotência cobre |
| Duas instâncias do publisher | `SKIP LOCKED` distribui os eventos | Sem disputa; cada um publica os seus |
| Broker fica fora por muito tempo | `attempts` cresce, backoff chega a 60 s, eventos acumulam em `PENDING` | Ao voltar, publica o backlog; monitore idade/backlog |

Esse é o motivo de a garantia ser **at-least-once**: o publisher prefere reenviar a perder.

### 7.5 Catálogo de eventos e contrato JSON

| Evento | Tópico | Produtor | Consumidor | Efeito |
|---|---|---|---|---|
| `order.created` | `order-events` | `OrderService` (transação do pedido) | `OrderEventsConsumer` → `OrderSettlementService` | Reserva estoque e cria `payment.requested`, ou rejeita por falta de estoque |
| `payment.requested` | `payment-events` | `OrderSettlementService` (transação da reserva) | `PaymentEventsConsumer` → `PaymentService.handleRequested` | Cria cobrança; se autoapprove, publica `payment.approved` |
| `payment.approved` | `payment-events` | `PaymentService` (webhook ou gateway simulado) | `PaymentEventsConsumer` → `OrderPaymentResultService` | Consome reserva e confirma o pedido |
| `payment.declined` | `payment-events` | `PaymentService` | `OrderPaymentResultService` | Libera reserva e rejeita o pedido |
| `payment.cancel-requested` | `payment-events` | `OrderService.cancel` / `OrderExpiryService` | `PaymentService.cancelPendingForOrder` | Cancela cobrança ainda `PENDING` |

Exemplo de `order.created`:

```json
{
  "eventId": "9f2c1a7e-4b3d-4c6a-9f10-2d7e8a1b6c42",
  "orderId": "3dbbab25-399c-4712-b811-4ff9087dd3dd",
  "region": "SUDESTE",
  "totalAmount": 4059.90,
  "items": [
    {"productId": "f532e2b2-...", "quantity": 1, "unitPrice": 3899.90},
    {"productId": "a91c1d2e-...", "quantity": 2, "unitPrice": 80.00}
  ],
  "occurredAt": "2026-12-30T00:39:16Z"
}
```

Exemplo de `payment.approved`:

```json
{
  "eventType": "payment.approved",
  "eventId": "d1e4b0d2-...",
  "orderId": "3dbbab25-...",
  "paymentId": "fc1822b0-...",
  "status": "APPROVED",
  "reason": null,
  "occurredAt": "2026-12-30T00:39:18Z"
}
```

Conceitos de contrato:

- **`eventId`** é o ID da linha no Outbox; é a chave de idempotência do consumidor. Não confundir com `orderId`/`paymentId` (IDs de negócio).
- **`eventType`** identifica o tipo (nos eventos de pagamento ele está dentro do JSON; no `order.created`, o tipo é conhecido pelo canal/tópico).
- **Compatibilidade evolutiva**: consumidores usam `@JsonIgnoreProperties(ignoreUnknown = true)` para tolerar campos novos. Em um sistema maior, use versionamento explícito (`eventVersion`) e schema registry. Campos só devem ser adicionados; remover/renomear exige transição.
- **Chave Kafka = `orderId`**: mantém ordem por pedido. No Outbox, `aggregate_id` é o `orderId` para todos os eventos do pedido (inclusive os de pagamento), então `order.created`, `payment.requested` e `payment.approved` do mesmo pedido vão para a mesma partição.

### 7.6 Consumidor idempotente: o coração da confiabilidade

Como o publisher pode reenviar, o consumidor precisa garantir que processar o mesmo evento duas vezes não duplique efeitos. O projeto usa a tabela:

```sql
CREATE TABLE processed_events (
    event_id      UUID         NOT NULL,
    consumer_name VARCHAR(100) NOT NULL,
    processed_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (event_id, consumer_name)
);
```

```java
// ProcessedEventRepository — chamado DENTRO da transação da regra de negócio
public boolean tryMarkProcessed(UUID eventId, String consumerName, Instant now) {
    int inserted = entityManager.createNativeQuery("""
            INSERT INTO processed_events (event_id, consumer_name, processed_at)
            VALUES (:eventId, :consumerName, :now)
            ON CONFLICT (event_id, consumer_name) DO NOTHING
            """)
            .setParameter("eventId", eventId)
            .setParameter("consumerName", consumerName)
            .setParameter("now", now)
            .executeUpdate();
    return inserted == 1;   // true = primeiro processamento; false = duplicata
}
```

O `OrderSettlementService.handle` mostra o padrão completo:

```java
@Transactional
public SettlementOutcome handle(OrderCreatedEvent event) {
    Instant now = clock.instant();

    // 1. Idempotência: registra o evento na MESMA transação do efeito
    if (!processedEvents.tryMarkProcessed(event.eventId(), CONSUMER_NAME, now)) {
        LOG.infof("Evento duplicado ignorado eventId=%s pedidoId=%s", event.eventId(), event.orderId());
        return SettlementOutcome.DUPLICATE;
    }

    // 2. Trava a linha do pedido e verifica estado
    Order order = orders.findByIdForUpdate(event.orderId())
            .orElseThrow(() -> new IllegalStateException("Pedido não encontrado para o evento: " + event.orderId()));
    if (order.getStatus() != OrderStatus.PENDING) {
        return SettlementOutcome.ALREADY_SETTLED;   // evento diferente para pedido já processado
    }

    // 3. Regra de negócio: reservar estoque (tudo ou nada)
    ReservationResult reservation = inventoryService.tryReserve(
            order.getId(), requested, now.plus(reservationTtl), now);
    if (!reservation.reserved()) {
        order.reject(reason, "system:settlement", now);
        emailOutboxWriter.enqueue(...);
        return SettlementOutcome.REJECTED;
    }

    // 4. Reservou: pedido vai para PAYMENT_PENDING e grava payment.requested no Outbox
    order.beginPayment("system:settlement", now);
    UUID paymentEventId = UUID.randomUUID();
    PaymentRequestedEvent paymentEvent = PaymentRequestedEvent.create(
            paymentEventId, order.getId(), order.getCustomerId(),
            customer == null ? null : customer.getEmail(), order.getTotalAmount(), now);
    outboxWriter.enqueue(paymentEventId, "Payment", order.getId().toString(),
            PaymentRequestedEvent.EVENT_TYPE, paymentEvent, now);
    return SettlementOutcome.PAYMENT_PENDING;
}
```

Por que isso funciona:

- **Atomicidade**: o `INSERT` em `processed_events` e as mudanças de negócio (status, estoque, reservas, novo evento no Outbox) commitam juntos. Se algo falha no meio, rollback desfaz tudo — inclusive o registro de processamento — e o evento pode ser reprocessado.
- **Duplicata sequencial**: a segunda execução encontra a chave e retorna `false` → `DUPLICATE`, sem tocar no estoque.
- **Duplicata concorrente**: duas instâncias processando o mesmo `eventId` ao mesmo tempo — o segundo `INSERT ... ON CONFLICT` **espera** a transação do primeiro terminar. Se o primeiro fizer commit, o segundo não insere nada e retorna `false`; se o primeiro fizer rollback, o segundo insere e processa. O índice único é o ponto de serialização.
- **Evento diferente para o mesmo pedido** (novo `eventId`, mesmo `orderId`): passa pela idempotência, mas a verificação de estado (`status != PENDING`, ou `!= PAYMENT_PENDING` no resultado de pagamento) faz o evento ser registrado e ignorado (`ALREADY_SETTLED`/`IGNORED`). Isso protege contra reprocessamentos gerados por outros caminhos.
- **Cada consumidor tem seu próprio `consumer_name`**: `order-settlement`, `payment-requested`, `order-payment-result`. O mesmo evento pode ser processado por consumidores diferentes (cada um com sua regra), mas nunca duas vezes pelo mesmo consumidor.

O `OrderPaymentResultService.handle` segue a mesma estrutura para `payment.approved`/`payment.declined`:

```java
if (!processedEvents.tryMarkProcessed(event.eventId(), CONSUMER_NAME, now)) return DUPLICATE;
Order order = orders.findByIdForUpdate(event.orderId()).orElseThrow(...);
if (order.getStatus() != OrderStatus.PAYMENT_PENDING) return IGNORED;

if ("APPROVED".equals(event.status())) {
    inventoryService.consumeReservations(order.getId(), now);   // baixa física + reservada
    order.confirm("system:payment", now);
    emailOutboxWriter.enqueue(..., "Pagamento aprovado — pedido confirmado", ...);
    return CONFIRMED;
}
inventoryService.releaseReservations(order.getId(), "Pagamento recusado", now);
order.reject(reason, "system:payment", now);
return REJECTED;
```

**O que a idempotência cobre e o que não cobre**

- Cobre: reentrega do mesmo `eventId` pelo Kafka, retry do `@Retry`, reenvio pelo Outbox após queda, duplicatas concorrentes.
- Não cobre: dois eventos com `eventId` diferentes representando a mesma intenção de negócio (ex.: dois `payment.approved` emitidos pelo gateway com IDs diferentes) — para isso existe a verificação de estado do pedido/pagamento e, no webhook, a idempotência pelo estado do pagamento (`APPROVED`/`DECLINED`).
- Efeitos fora do banco (e-mail, chamada a gateway) não participam da transação. Por isso: o e-mail é enfileirado em `email_outbox` na mesma transação (o envio real é depois), e o gateway simulado é local. Em integração real com PSP, use chaves de idempotência no provedor e webhooks idempotentes.

### 7.7 Saga: o fluxo ponta a ponta

Não há transação distribuída (2PC) entre banco, Kafka e pagamento. O fluxo é uma **saga orquestrada por eventos**, com **compensações**:

```mermaid
sequenceDiagram
    actor C as Cliente
    participant API as Orders API
    participant DB as PostgreSQL
    participant OP as OutboxPublisher
    participant K1 as Kafka order-events
    participant S as OrderSettlementService
    participant K2 as Kafka payment-events
    participant P as PaymentService
    participant R as OrderPaymentResultService

    C->>API: POST /api/orders
    API->>DB: transação: orders(PENDING) + itens + histórico + outbox(order.created)
    API-->>C: 201 PENDING
    OP->>DB: claim (FOR UPDATE SKIP LOCKED, lease)
    OP->>K1: order.created (key=orderId)
    OP->>DB: markPublished
    K1->>S: order.created
    S->>DB: transação: processed_events + reserva estoque + order(PAYMENT_PENDING) + outbox(payment.requested)
    OP->>K2: payment.requested
    K2->>P: payment.requested
    P->>DB: transação: processed_events + payments(PENDING) + (mock) APPROVED + outbox(payment.approved)
    OP->>K2: payment.approved
    K2->>R: payment.approved
    R->>DB: transação: processed_events + consome reserva + order(CONFIRMED) + email_outbox
    Note over R,DB: se recusado: libera reserva + order(REJECTED) + email_outbox
```

**Por que não reservar e confirmar numa única transação síncrona?** Poderíamos: o `POST /api/orders` reservaria estoque e confirmaria na hora. Mas o objetivo é desacoplar o processamento (pagamento, notificação, antifraude) e permitir que cada etapa escale e falhe de forma independente. A contrapartida é a consistência eventual: a resposta inicial é `PENDING` e o cliente precisa consultar o status (ou receber notificação). O código faz uma **pré-checagem** síncrona de estoque para dar feedback rápido (`409`), sem substituir a reserva autoritativa.

**Compensações**

- Estoque insuficiente na reserva → `REJECTED` (nenhuma reserva criada).
- Pagamento recusado → libera reserva (`RELEASE`) e `REJECTED`.
- Cancelamento em `PAYMENT_PENDING` → libera reserva, `CANCELLED`, publica `payment.cancel-requested` para cancelar a cobrança pendente.
- Expiração do prazo de pagamento (job periódico) → libera reserva, `EXPIRED`, cancela cobrança pendente.
- **Limitação conhecida**: se o pagamento já foi aprovado no gateway e o pedido é cancelado/expirado antes de o evento `payment.approved` ser processado, o resultado é ignorado (`IGNORED`) e não há estorno automático — em produção, isso exigiria um fluxo de refund.

### 7.8 Retry, DLQ e replay

**Retry**: `@Retry(maxRetries = 3, delay = 300)` no consumidor (em memória, por entrega). Cada tentativa tem transação nova. Esgotadas as tentativas, a exceção sobe para o SmallRye.

**DLQ**: `failure-strategy=dead-letter-queue` publica o registro original no tópico de DLQ configurado e **confirma o offset** da mensagem original (o consumidor não fica preso na mensagem venenosa). O registro na DLQ leva o payload original e headers como `dead-letter-reason`, `dead-letter-cause`, `dead-letter-topic` e `dead-letter-offset`. O teste `OrderSettlementTest.payloadInvalidoVaiParaDlqAposAsTentativas` envia um texto inválido e consome a DLQ com um `KafkaConsumer`, verificando payload e headers.

**Replay administrativo**: `POST /api/admin/dlq/replay?sourceTopic=order-events-dlq&limit=10` (`admin`). O `DlqReplayService`:

1. Valida o tópico de origem (`order-events-dlq` → `order-events`; `payment-events-dlq` → `payment-events`) e o limite (1..100).
2. Cria um `KafkaConsumer` com grupo único, faz `assign` das partições existentes, `seekToBeginning` e consulta `endOffsets` (para não reler mensagens que chegarem durante o replay).
3. Para cada registro ainda não replayed: republica no tópico original (preservando a chave) e grava `(source_topic, partition, record_offset)` em `dlq_replays`.
4. Uma segunda chamada não reenvia os mesmos offsets. Se o processo cair entre publicar e gravar, pode duplicar — o consumidor idempotente absorve.
5. Mensagens venenosas (payload inválido) voltam para a DLQ ao serem reprocessadas; o endpoint não corrige o conteúdo. Para um evento válido que caiu na DLQ por falha transitória, o replay conclui o fluxo normalmente (`DlqReplayTest` cobre isso com um broker isolado).

### 7.9 O que acontece quando Kafka ou o consumidor fica indisponível

- **Kafka fora na criação do pedido**: a API não precisa do Kafka. Pedido + Outbox commitam no PostgreSQL e a resposta é `201 PENDING`. O publisher tenta enviar, falha, agenda backoff e fica em `PENDING` com `attempts`/`last_error`. Quando o broker volta, o backlog é publicado e o fluxo continua. Nenhum pedido é perdido.
- **Kafka fora por muito tempo**: o backlog em `outbox_events` cresce e o readiness fica `DOWN`. Monitore a idade do evento pendente mais antigo e o tamanho do backlog (alertas em `infra/prometheus/alerts.yml`). O outbox não tem expurgo automático implementado (limitação documentada).
- **Consumidor fora**: mensagens ficam retidas no tópico (retenção padrão do broker). Pedidos ficam em `PENDING`/`PAYMENT_PENDING`/`PENDING` de pagamento. Quando o consumidor volta, o grupo retoma do offset confirmado. Se a parada exceder a retenção, mensagens podem ser descartadas pelo broker — em produção, dimensione retenção e alerte lag.
- **Queda do consumidor no meio do processamento**: o offset ainda não foi confirmado; o Kafka reentrega. O `processed_events` garante que, se a transação já tinha commitado, a reentrega é ignorada; se não commitou, é reprocessada.
- **Mensagem venenosa**: retries → DLQ; o consumo continua.
- **Webhook do pagamento**: se o gateway reenviar o webhook, `Payment.applyResult` é idempotente para o mesmo resultado e retorna `200`; resultado divergente para pagamento finalizado retorna `409 PAYMENT_ALREADY_FINAL`; assinatura inválida retorna `401`.

### 7.10 Depurando o fluxo na prática

```bash
# Ver eventos no tópico (dentro do container; Ctrl+C para sair)
docker exec -it orders-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic order-events --from-beginning \
  --property print.key=true --property key.separator=' | '

docker exec -it orders-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic payment-events --from-beginning \
  --property print.key=true

# Consultar o Outbox e o processamento
docker exec orders-postgres psql -U orders -d orders -c \
  "select id, aggregate_id, event_type, status, attempts, available_at, published_at from outbox_events order by created_at desc limit 10;"
docker exec orders-postgres psql -U orders -d orders -c \
  "select event_id, consumer_name, processed_at from processed_events order by processed_at desc limit 10;"
docker exec orders-postgres psql -U orders -d orders -c \
  "select id, status, total_amount, rejection_reason from orders order by created_at desc limit 5;"
```

**Exercício de resiliência (manual)**: com a aplicação rodando, execute `docker compose stop kafka`, crie um pedido (deve retornar `201 PENDING`), observe em `outbox_events` o evento `order.created` com `status=PENDING`, `attempts` crescendo e `available_at` no futuro (backoff), e o readiness da aplicação `DOWN`. Depois `docker compose start kafka` e acompanhe o evento virar `PUBLISHED`, o pedido `PAYMENT_PENDING` e depois `CONFIRMED`. Esse comportamento é explicado no README e no teste `OutboxRepositoryTest`; a execução manual com o broker parado é um ótimo exercício.

---

## 8. Pedidos e estoque: estratégias e decisões

### 8.1 O problema central: evitar overselling

Considere estoque 5 e dois pedidos simultâneos de 4 unidades. A implementação ingênua:

```java
int saldo = repo.buscarSaldo(produto);      // pedido A lê 5, pedido B lê 5
if (saldo >= quantidade) {                  // ambos passam
    repo.baixar(produto, quantidade);       // ambos gravam 5-4=1
}
```

resultado: 8 unidades vendidas com estoque de 5. Esse é um **check-then-act** clássico, sujeito a corrida. Estratégias possíveis:

| Estratégia | Como funciona | Prós | Contras |
|---|---|---|---|
| Checagem simples (ingênua) | Lê saldo, decide, grava | Simples | **Overselling**; não usar |
| Lock pessimista (`SELECT ... FOR UPDATE`) | Trava a linha antes de ler/decidir/gravar | Correto e simples de raciocinar; permite validar múltiplos itens juntos | Transações seguram lock; menor throughput em hotspots |
| Lock otimista (`@Version`) | Lê versão, atualiza condicionalmente (`where version=?`), repete em conflito | Bom para baixa contenção | Requer retry; múltiplos itens ficam mais complexos |
| `UPDATE` condicional atômico | `UPDATE inventory SET quantity = quantity - :q WHERE product_id = :id AND quantity >= :q`; verifica linhas afetadas | Rápido e atômico para 1 item | Vários itens exigem compensação manual se o segundo falhar (ou transação com rollback) |
| Lock distribuído (Redis) | `SET lock NX PX` antes de reservar | Útil entre sistemas | Complexidade, expiração, fencing, risco de perder o lock; não substitui constraint do banco |
| Isolamento `SERIALIZABLE` | Banco detecta conflitos e aborta | Correto | Mais abortos/retries; custo de desempenho |

**Escolha do projeto:** lock pessimista no PostgreSQL, bloqueando as linhas de estoque em ordem determinística, validando todos os itens antes de alterar qualquer um, tudo dentro da transação do consumidor. Motivos:

- o PostgreSQL já é a fonte de verdade e participa da mesma transação de `orders`, `stock_reservations` e `stock_movements` — não há coordenação extra;
- a operação é “tudo ou nada” com vários itens, o que o lock por linha torna natural;
- a contenção real é por produto; o volume deste domínio é moderado;
- `CHECK (quantity >= 0)` e `CHECK (reserved_quantity <= quantity)` são a rede de segurança final.

### 8.2 Máquina de estados do pedido

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /api/orders (PENDING + outbox order.created)
    PENDING --> PAYMENT_PENDING: reserva de estoque OK
    PENDING --> REJECTED: estoque insuficiente
    PENDING --> CANCELLED: cliente cancela antes da reserva
    PAYMENT_PENDING --> CONFIRMED: payment.approved + consumo da reserva
    PAYMENT_PENDING --> REJECTED: payment.declined + liberação da reserva
    PAYMENT_PENDING --> CANCELLED: cancelamento + liberação + cancela cobrança
    PAYMENT_PENDING --> EXPIRED: prazo da reserva vencido + liberação + cancela cobrança
    CONFIRMED --> [*]
    REJECTED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
```

As transições são métodos da entidade `Order`, que centralizam a validação e registram o histórico (`OrderStatusHistory`) na mesma chamada:

```java
// Order.java (trecho)
public void confirm(String changedBy, Instant now) {
    transition(Set.of(OrderStatus.PAYMENT_PENDING), OrderStatus.CONFIRMED, null, changedBy, now);
    this.confirmedAt = now;
}

public void reject(String reason, String changedBy, Instant now) {
    String safeReason = normalizeReason(reason, "Estoque insuficiente");
    transition(Set.of(OrderStatus.PENDING, OrderStatus.PAYMENT_PENDING), OrderStatus.REJECTED,
            safeReason, changedBy, now);
    this.rejectionReason = safeReason;
}

public void cancel(String reason, String changedBy, Instant now) {
    transition(Set.of(OrderStatus.PENDING, OrderStatus.PAYMENT_PENDING), OrderStatus.CANCELLED,
            normalizeReason(reason, "Cancelado"), changedBy, now);
}

public void expire(String reason, String changedBy, Instant now) {
    transition(Set.of(OrderStatus.PAYMENT_PENDING), OrderStatus.EXPIRED,
            normalizeReason(reason, "Prazo de pagamento expirado"), changedBy, now);
}

private void transition(Set<OrderStatus> allowedFrom, OrderStatus target, String reason,
                        String changedBy, Instant now) {
    if (!allowedFrom.contains(this.status)) {
        throw new IllegalStateException("Transição inválida de " + this.status + " para " + target
                + " no pedido " + id);
    }
    OrderStatus previous = this.status;
    this.status = target;
    this.updatedAt = now;
    this.history.add(new OrderStatusHistory(this, previous, target, reason, changedBy, now));
}
```

Por que isso é melhor do que `order.setStatus(CONFIRMED)` espalhado pelo código?

- **Invariantes em um só lugar**: não existe transição inválida (ex.: `REJECTED → CONFIRMED`); qualquer tentativa lança `IllegalStateException`.
- **Histórico garantido**: toda transição registra `from`, `to`, motivo, autor (`system:settlement`, `system:payment`, `customer:<id>`, `system:expiry`) e instante.
- **Testabilidade**: `OrderDomainTest` testa a máquina de estados sem banco.
- **Concorrência**: os serviços que chamam essas transições carregam o pedido com `findByIdForUpdate` (lock pessimista na linha do pedido), serializando pagamento × cancelamento × expiração. A ordem de aquisição de locks é sempre **pedido → estoque (ordenado por product_id)**, evitando deadlocks entre transações.

### 8.3 Estoque em três dimensões, reservas e ledger

O estoque não é só um número. O projeto separa:

- **`quantity`**: saldo físico (on hand).
- **`reserved_quantity`**: parte do físico já prometida para pedidos aguardando pagamento.
- **`available = quantity - reserved_quantity`**: o que pode ser reservado agora.

E mantém duas tabelas de apoio:

- **`stock_reservations`**: uma linha por `(order_id, product_id)` com `quantity`, `status` (`ACTIVE`, `CONSUMED`, `RELEASED`) e `expires_at`. A reserva é a “promessa” enquanto o pagamento não é decidido.
- **`stock_movements`**: ledger imutável de movimentos (`RESTOCK`, `ADJUST`, `RESERVE`, `CONSUME`, `RELEASE`), com quantidade, pedido relacionado (quando houver), observação e instante. O saldo atual é o estado; o ledger é o histórico auditável.

A entidade `InventoryItem` implementa as transições de saldo:

```java
public int available() { return quantity - reservedQuantity; }

public void reserve(int amount, Instant now) {
    if (amount <= 0) throw new IllegalArgumentException(...);
    if (amount > available()) throw new IllegalStateException(...);
    this.reservedQuantity += amount;
    this.updatedAt = now;
}

public void consumeReserved(int amount, Instant now) {
    if (amount > reservedQuantity || amount > quantity) throw new IllegalStateException(...);
    this.quantity -= amount;
    this.reservedQuantity -= amount;
    this.updatedAt = now;
}

public void releaseReserved(int amount, Instant now) {
    if (amount > reservedQuantity) throw new IllegalStateException(...);
    this.reservedQuantity -= amount;
    this.updatedAt = now;
}
```

Observe que **reservar não baixa o físico**. Isso é essencial para o fluxo com pagamento: o estoque fica separado para aquele pedido (ninguém mais consegue reservar a mesma unidade), mas só é baixado de verdade quando o pagamento é aprovado. Se o pagamento for recusado, cancelado ou expirar, basta liberar a reserva — o saldo físico permanece intacto.

**Reserva autoritativa (`InventoryService.tryReserve`)**:

```java
@Transactional
public ReservationResult tryReserve(UUID orderId, Map<UUID, Integer> requestedByProduct,
                                    Instant expiresAt, Instant now) {
    List<UUID> orderedIds = requestedByProduct.keySet().stream().sorted().toList();

    // 1. bloqueia todas as linhas em ordem determinística
    Map<UUID, InventoryItem> locked = new LinkedHashMap<>();
    for (UUID productId : orderedIds) {
        InventoryItem item = inventory.lockByProductId(productId);  // SELECT ... FOR UPDATE
        if (item == null) throw new IllegalStateException("Estoque não encontrado...");
        locked.put(productId, item);
    }

    // 2. valida TODOS antes de alterar qualquer um
    for (UUID productId : orderedIds) {
        int wanted = requestedByProduct.get(productId);
        int available = locked.get(productId).available();
        if (available < wanted) {
            return ReservationResult.insufficient(productId, wanted, available);
        }
    }

    // 3. só então reserva todos, cria as reservas e registra o ledger
    for (UUID productId : orderedIds) {
        int quantity = requestedByProduct.get(productId);
        locked.get(productId).reserve(quantity, now);
        reservations.persist(StockReservation.active(orderId, productId, quantity, expiresAt, now));
        movements.persist(StockMovement.of(productId, MovementType.RESERVE, quantity, orderId,
                "Reserva para pedido", now));
    }
    return ReservationResult.success();
}
```

Por que ordenar por `product_id`? Se o pedido A tem produtos `[X, Y]` e o pedido B tem `[Y, X]`, sem ordem fixa A poderia travar X e esperar Y, enquanto B travaria Y e esperaria X — deadlock. Com ordem crescente de UUID, todos adquirem locks na mesma ordem; um espera pelo outro sem ciclo.

**Consumo e liberação**:

```java
@Transactional
public void consumeReservations(UUID orderId, Instant now) {
    for (StockReservation reservation : reservations.findActiveByOrderId(orderId)) {
        InventoryItem item = inventory.lockByProductId(reservation.getProductId());
        item.consumeReserved(reservation.getQuantity(), now);
        reservation.consume(now);   // ACTIVE -> CONSUMED
        movements.persist(StockMovement.of(..., MovementType.CONSUME, ...));
    }
}

@Transactional
public int releaseReservations(UUID orderId, String reason, Instant now) {
    List<StockReservation> active = reservations.findActiveByOrderId(orderId);
    for (StockReservation reservation : active) {
        InventoryItem item = inventory.lockByProductId(reservation.getProductId());
        item.releaseReserved(reservation.getQuantity(), now);
        reservation.release(now);   // ACTIVE -> RELEASED
        movements.persist(StockMovement.of(..., MovementType.RELEASE, ...));
    }
    return active.size();
}
```

Ambos são chamados dentro da transação do caso de uso (consumo no `OrderPaymentResultService`, liberação em cancelamento/expiração/recusa). A idempotência vem do estado: só reservas `ACTIVE` são processadas; uma segunda chamada encontra lista vazia.

**Ajuste manual de estoque** (`PUT /api/products/{id}/stock`): bloqueia a linha, recusa com `409 STOCK_BELOW_RESERVED` se o novo saldo físico for menor que o reservado, e registra `RESTOCK` (aumento) ou `ADJUST` (redução) no ledger. Isso mostra que o saldo físico não pode “atropelar” reservas existentes.

### 8.4 Pré-checagem × reserva autoritativa

Há duas validações de estoque, com papéis diferentes:

1. **Pré-checagem na criação do pedido** (`OrderService` → `InventoryService.assertAvailable`): leitura sem lock, para dar feedback rápido. Se não houver saldo, retorna `409 INSUFFICIENT_STOCK` e nem cria o pedido. É uma otimização de UX; **não é autoritativa**, pois o estoque pode mudar entre a leitura e a reserva.
2. **Reserva autoritativa no consumidor** (`tryReserve`): com locks, é a decisão final.

Por que manter as duas? Sem a pré-checagem, um pedido de 1 milhão de unidades seria aceito como `PENDING` e só depois rejeitado, gerando eventos e ruído. Com ela, o caso comum de falta de estoque é rejeitado na hora. A corrida real (dois pedidos passam na pré-checagem e disputam a última unidade) é resolvida pelo consumidor: um vira `PAYMENT_PENDING` e o outro `REJECTED`. O teste `OrderSettlementTest.reservasConcorrentesNaoVendemMaisDoQueOEstoqueDisponivel` dispara duas threads com 4 unidades sobre estoque 5 e verifica exatamente esse resultado.

### 8.5 Criação do pedido e idempotência de requisição

O `OrderService.create` executa, em uma única transação:

1. resolve o cliente autenticado (`CurrentCustomerService.requireCurrent()`);
2. se veio `Idempotency-Key`, tenta reservar a chave (`IdempotencyService.beginOrReplay`); se já existir com o mesmo corpo e resposta, devolve a resposta original;
3. valida produtos repetidos (`400 DUPLICATE_PRODUCT_ITEM`);
4. busca os produtos e valida existência (`404`) e situação ativa (`422`);
5. faz a pré-checagem de estoque (`409`);
6. cria `Order` (`PENDING`) com preço snapshot, itens, total e histórico inicial;
7. grava `order.created` no Outbox;
8. completa a chave de idempotência com a resposta `201`;
9. registra auditoria e métrica `orders.created`.

**Idempotência de requisição × idempotência de evento**: são problemas diferentes.

- **Requisição** (`Idempotency-Key`): o cliente (ou um gateway) repete um `POST` porque deu timeout e não sabe se o pedido foi criado. A chave evita criar dois pedidos.
- **Evento** (`eventId` + `processed_events`): o Kafka reentrega uma mensagem já processada. O consumidor ignora.

A tabela `idempotency_keys` tem PK `(customer_id, idempotency_key)`, `request_hash`, `response_status`, `response_body` (JSONB) e `expires_at`. O fluxo usa `INSERT ... ON CONFLICT DO NOTHING`:

```java
int inserted = entityManager.createNativeQuery("""
        INSERT INTO idempotency_keys (customer_id, idempotency_key, request_hash, created_at, expires_at)
        VALUES (:customerId, :key, :hash, :now, :expiresAt)
        ON CONFLICT (customer_id, idempotency_key) DO NOTHING
        """).executeUpdate();
if (inserted == 1) {
    return new BeginResult(false, null);   // chave nova: prossegue com a criação
}
// chave já existia: compara hash do corpo e devolve a resposta gravada
```

- O `INSERT` e a criação do pedido estão na mesma transação: se a criação falhar, a chave também sofre rollback e o cliente pode tentar de novo.
- Se duas requisições com a mesma chave chegam ao mesmo tempo, a segunda fica bloqueada no índice único até a primeira commitar; depois lê a resposta gravada e devolve o mesmo pedido com `Idempotent-Replayed: true`.
- Mesma chave com corpo diferente → `409 IDEMPOTENCY_KEY_REUSED` (hash SHA-256 do DTO serializado).
- O header é opcional; sem ele, o comportamento é o `POST` comum (pode duplicar em retry do cliente).

### 8.6 Cancelamento, expiração e notificações

**Cancelamento** (`POST /api/orders/{id}/cancel`): permitido em `PENDING` ou `PAYMENT_PENDING`, pelo cliente dono ou por `admin`/`support`. O serviço trava o pedido, verifica o status e a permissão e então:

- se `PENDING`: apenas `order.cancel(...)` (o evento `order.created`, se ainda chegar, verá status diferente de `PENDING` e será ignorado);
- se `PAYMENT_PENDING`: libera reservas, `order.cancel(...)` e grava `payment.cancel-requested` no Outbox para cancelar a cobrança pendente;
- enfileira e-mail de cancelamento, audita e retorna o pedido.

Depois de `CONFIRMED`/`REJECTED`/`CANCELLED`/`EXPIRED`, retorna `409 ORDER_NOT_CANCELLABLE`.

**Expiração**: `OrderExpiryJob` roda a cada `app.payment.reservation-sweep-interval` (30 s em dev; 1 h em teste para não interferir). `OrderExpiryService.expireOverdue` busca pedidos com reservas ativas vencidas, e para cada um: trava o pedido, confirma que ainda está `PAYMENT_PENDING`, libera reservas, marca `EXPIRED`, grava `payment.cancel-requested`, enfileira e-mail e audita. É idempotente: reservas já liberadas não aparecem mais na busca.

**Notificações**: em vez de enviar e-mail dentro da transação (SMTP é lento e falha), o projeto grava uma linha em `email_outbox` na mesma transação e um dispatcher agendado envia depois:

```java
// EmailOutboxWriter.enqueue (participa da transação do chamador)
entityManager.createNativeQuery("""
        INSERT INTO email_outbox
            (id, to_email, subject, body, status, attempts, available_at, created_at)
        VALUES (:id, :to, :subject, :body, 'PENDING', 0, :now, :now)
        """)...;
```

O `EmailOutboxDispatcher` busca `PENDING` com `available_at <= now`, envia via `Mailer`, marca `SENT` ou falha com backoff até `email-max-attempts` (5), quando vira `FAILED`. Em testes, `MockMailbox` captura os e-mails; em dev, o Mailpit. É o mesmo padrão Outbox, porém para e-mail e sem Kafka (a fila é drenada pelo próprio banco).

### 8.7 Paginação: offset × cursor

- **Offset** (`GET /api/orders?page=&size=`): simples, permite pular páginas, mas fica lento em páginas profundas (`OFFSET` grande) e pode duplicar/omitir itens se novos pedidos forem inseridos entre uma página e outra.
- **Cursor/keyset** (`GET /api/orders/feed?limit=&cursor=`): ordena por `(created_at DESC, id DESC)` e a próxima página busca estritamente o que vem depois do último item:

```java
where.append(" and (o.createdAt < :cursorCreatedAt or (o.createdAt = :cursorCreatedAt and o.id < :cursorId))");
```

O cursor é o par `(createdAt, id)` em Base64URL. Vantagens: estável sob inserções concorrentes e usa o índice composto de forma eficiente. O `id` no critério de desempate garante ordem total mesmo quando dois pedidos têm o mesmo `created_at`. O projeto mantém os dois endpoints: offset para telas administrativas simples, cursor para feed/exportações.

### 8.8 Decisões e trade-offs (resumo)

| Decisão | Alternativa | Por que escolhemos |
|---|---|---|
| Reserva no consumidor, não na API | Reservar já no `POST` | Desacopla o processamento e permite compensação; a API responde rápido |
| Pré-checagem sem lock + reserva com lock | Só lock no `POST` | Melhor UX para o caso comum sem perder correção |
| Lock pessimista ordenado | `UPDATE` condicional por item | “Tudo ou nada” multi-item na mesma transação, sem compensação manual |
| Saldo físico + reservado + ledger | Só um campo `quantity` | Permite pagamento assíncrono, liberação e auditoria |
| Máquina de estados na entidade | `setStatus` livre | Invariantes e histórico centralizados, testes unitários |
| Outbox + consumidores idempotentes | Publicar direto no Kafka | Evita dual write, perda e efeitos duplicados |
| Mock payment com autoapprove em dev | Gateway real | Testa a saga completa sem depender de credenciais externas |
| `Idempotency-Key` opcional | Obrigatório | Compatibilidade com clientes simples; clientes críticos enviam |
| Notificação por `email_outbox` | Enviar e-mail na transação | Não bloqueia a transação nem perde notificação em falha de SMTP |

---

## 9. Redis: cache e rate limit

### 9.1 Fundamentos

Redis é um armazenamento em memória do tipo chave-valor, com estruturas (strings, hashes, listas, sets, sorted sets) e comandos atômicos. É frequentemente usado como **cache**, **controle de rate limit**, **sessões** e **filas leves**. No projeto, o PostgreSQL continua sendo a **fonte de verdade**; o Redis é descartável e pode ser perdido/reiniciado sem perda de dados de negócio.

Comandos usados: `GET`, `SET chave valor EX segundos`, `DEL`, `INCR`, `EXPIRE`.

### 9.2 Cache-aside do catálogo

O padrão **cache-aside** (lazy loading):

1. Aplicação tenta ler no cache.
2. **Hit** → devolve o valor cacheado.
3. **Miss** → busca no banco, devolve ao cliente e grava no cache com TTL.
4. Escritas atualizam o banco e invalidam (ou atualizam) o cache.

Chaves em `ProductCache`:

- `orders:catalog:product:{id}` → JSON de `ProductResponse` (TTL `app.cache.product-ttl`, padrão 5 min).
- `orders:catalog:version` → contador incrementado a cada escrita no catálogo.
- `orders:catalog:list:v{versao}:p{pagina}:s{tamanho}:{hash}` → JSON de uma página do catálogo. O `hash` é um SHA-256 curto da consulta normalizada (página, tamanho, categoria em minúsculas, `active`).

```java
public Optional<ProductResponse> getProduct(UUID id) {
    String key = productKey(id);
    try {
        String json = values.get(key);
        if (json == null) {
            missCounter.increment();
            return Optional.empty();
        }
        hitCounter.increment();
        return Optional.of(objectMapper.readValue(json, ProductResponse.class));
    } catch (JsonProcessingException e) {
        safeDelete(key);            // entrada inválida é descartada
        missCounter.increment();
        return Optional.empty();
    } catch (RuntimeException e) {
        // Redis indisponível: degrada para o PostgreSQL
        missCounter.increment();
        return Optional.empty();
    }
}

public void invalidateCatalog() {
    values.incr(VERSION_KEY);       // invalida todas as listagens de uma vez
}
```

Fluxo no `ProductService`:

```java
public ProductResponse findById(UUID id) {
    return cache.getProduct(id).orElseGet(() -> {
        Product product = products.findById(id);
        if (product == null) throw productNotFound(id);
        ProductResponse response = ProductMapper.toResponse(product);
        cache.putProduct(response);   // preenche com TTL
        return response;
    });
}
```

**Por que versionar as listagens?** Invalidate por padrão (`DEL` em todas as páginas) exigiria `KEYS`/`SCAN`, que é caro e bloqueante. Com um contador de versão, `PUT`/`DELETE`/`POST` incrementam a versão; as próximas leituras usam chaves novas (`vN+1`) e as antigas simplesmente expiram pelo TTL. É uma invalidação lógica O(1).

**Invalidação em update/desativação**: `ProductService.update` e `deactivate` chamam `cache.evictProduct(id)` (remove `product:{id}`) e `cache.invalidateCatalog()` (incrementa versão). O `create` só incrementa a versão (não há chave individual para remover).

**O que não está no cache?** O estoque. `ProductResponse` não contém `quantity`/`available`. O estoque é sempre lido do PostgreSQL em `/api/products/{id}/stock`. Isso evita que uma baixa de estoque (que acontece em outro fluxo) deixe o catálogo desatualizado e mostra uma decisão de design: **cachear apenas dados cuja invalidação é simples e cujo frescor é aceitável**.

**Trade-offs e limitações** (documentadas no README e aqui):

- **Cache stampede**: muitos requests simultâneos em um miss consultam o banco ao mesmo tempo. Não há lock distribuído/single-flight — é um exercício sugerido (`SET chave NX PX` com fencing/TTL).
- **Invalidação antes do commit**: se o banco falhar depois de invalidar, o pior caso é um cache vazio (sem dado incorreto). Se o Redis estiver indisponível na invalidação, uma entrada antiga pode sobreviver até o TTL — por isso o TTL é a rede de segurança.
- **Sem métricas de hit ratio por chave**: há contadores globais `cache_requests_total{cache="catalog",result="hit|miss"}`.
- **Redis como acelerador**: toda operação de cache captura falhas de Redis e segue para o banco; o cache nunca derruba o catálogo.

**Como os testes provam cada comportamento**:

| Comportamento | Teste |
|---|---|
| Miss → popula com TTL | `ProductApiTest`: chave não existe após `POST`; primeiro `GET` cria a chave; `TTL` entre 1 e 300 s |
| Hit | altera o nome direto no PostgreSQL (sem invalidar) e o `GET` ainda devolve o nome antigo |
| Invalidação em update/delete | após `PUT`/`DELETE`, a chave do produto some e o próximo `GET` traz o valor novo; listagens mudam |
| Expiração real | `ProductCacheExpiryTest` (perfil com TTL 2 s) espera a chave sumir com Awaitility e confirma que o `GET` relê o banco |

### 9.3 Rate limit no Redis

Usado na auth própria (`RateLimiterService`). A chave é `ratelimit:{scope}:{sha256(identificador)}`; `INCR` incrementa atomicamente; na primeira ocorrência (`count == 1`), `EXPIRE` define a janela. Se `count > limite`, lança `429 RATE_LIMIT_EXCEEDED`.

- Escopos: `forgot-ip`, `forgot-email`, `login-ip`.
- Vantagem: barato, atômico e distribuído (qualquer instância compartilha o contador).
- Limitações: é uma **janela fixa** (rajadas na virada da janela são possíveis; uma janela deslizante usaria sorted sets ou script Lua); a política é **fail-open** se o Redis cair; em produção, considere limites por conta + IP + dispositivo e CAPTCHA progressivo.

---

## 10. Relatórios com SQL nativo e `EXPLAIN ANALYZE`

### 10.1 Por que SQL nativo?

JPQL/HQL é ótimo para consultas de entidades, mas os relatórios precisam de:

- `date_trunc(:granularity, confirmed_at AT TIME ZONE 'UTC')` para agrupar por dia/mês;
- `COUNT(DISTINCT ...)` e subconsultas para contagem de períodos;
- `AVG`/`SUM` com `COALESCE` para tratar períodos vazios;
- `LIMIT ... OFFSET` com contagem separada;
- projeções enxutas (só colunas agregadas), sem carregar entidades.

O projeto usa `EntityManager.createNativeQuery(sql)` (API padrão JPA/Hibernate) com **parâmetros vinculados** e mapeamento explícito de `Object[]` para records.

### 10.2 Consultas do projeto

**Top produtos** (`ReportQueries.TOP_PRODUCTS_SQL`):

```sql
SELECT oi.product_id,
       p.name AS product_name,
       SUM(oi.quantity) AS quantity_sold,
       SUM(oi.line_total) AS revenue
FROM order_items oi
JOIN orders o ON o.id = oi.order_id
JOIN products p ON p.id = oi.product_id
WHERE o.status = 'CONFIRMED'
  AND o.confirmed_at >= :from
  AND o.confirmed_at < :to
GROUP BY oi.product_id, p.name
ORDER BY SUM(oi.line_total) DESC, oi.product_id ASC
LIMIT :limit OFFSET :offset
```

**Faturamento por dia/mês**:

```sql
SELECT period, SUM(total_amount) AS revenue, COUNT(*) AS order_count
FROM (
    SELECT CAST(date_trunc(:granularity, (o.confirmed_at AT TIME ZONE 'UTC')) AS date) AS period,
           o.total_amount
    FROM orders o
    WHERE o.status = 'CONFIRMED'
      AND o.confirmed_at >= :from
      AND o.confirmed_at < :to
) confirmed
GROUP BY period
ORDER BY period ASC
LIMIT :limit OFFSET :offset
```

**Ticket médio** (geral ou por região):

```sql
SELECT COALESCE(AVG(o.total_amount), 0) AS average_ticket,
       COALESCE(SUM(o.total_amount), 0) AS total_revenue,
       COUNT(*) AS order_count
FROM orders o
WHERE o.status = 'CONFIRMED'
  AND o.confirmed_at >= :from
  AND o.confirmed_at < :to
-- e, na variante por região (outra constante SQL, sem concatenação de valor):
  AND o.region = :region
```

Mapeamento explícito:

```java
List<Object[]> rows = entityManager.createNativeQuery(TOP_PRODUCTS_SQL)
        .setParameter("from", from)
        .setParameter("to", to)
        .setParameter("limit", limit)
        .setParameter("offset", offset)
        .getResultList();
return rows.stream()
        .map(row -> new TopProductReport(
                asUuid(row[0]),
                (String) row[1],
                ((Number) row[2]).longValue(),
                asMoney(row[3])))
        .toList();
```

### 10.3 Regras de negócio dos relatórios

- **Somente `status = 'CONFIRMED'`**: pedidos `PENDING`, `PAYMENT_PENDING`, `REJECTED`, `CANCELLED` e `EXPIRED` não entram. O fato gerador da receita é a confirmação (`confirmed_at`).
- **Período `[from, to)`**: `from` inclusivo, `to` exclusivo. `from` e `to` são obrigatórios, ISO-8601 com offset, e `from < to` (senão `400 INVALID_PERIOD`).
- **Agrupamento em UTC**: `confirmed_at AT TIME ZONE 'UTC'` remove o fuso antes de `date_trunc`; para `month`, `period` é o dia 1 do mês.
- **Paginação + contagem**: `top-products` e `revenue` usam `LIMIT/OFFSET` e uma consulta de `COUNT` correspondente (`COUNT(*)` de subconsulta agrupada; `COUNT(DISTINCT date_trunc(...))` de períodos).
- **Determinismo**: top produtos desempata por `product_id ASC`; faturamento ordena por `period ASC`. Sem desempate, a ordem poderia variar entre execuções e quebrar paginação/testes.
- **Período vazio**: listas vazias com `totalElements=0`/`totalPages=0`; ticket médio com `orderCount=0`, `totalRevenue=0.00`, `averageTicket=0.00` (via `COALESCE`).
- **Arredondamento**: `asMoney` normaliza para escala 2 com `HALF_UP` (ex.: `115.00/3 = 38.333... → 38.33`).

**Detalhe importante sobre UUID no PostgreSQL**: o tipo `uuid` é comparado como 16 bytes **sem sinal**, o que equivale à ordem lexicográfica da representação hexadecimal (`a...` < `b...`), mas é diferente de `java.util.UUID.compareTo`, que compara os bits como `long` com sinal. O teste de desempate em `ReportingApiTest` usa `productId.toString().compareTo(...)` para refletir a ordenação do banco — uma pegadinha real que apareceu durante o desenvolvimento.

### 10.4 Injeção de SQL e parâmetros vinculados

Nenhum valor recebido do usuário é concatenado no SQL. `:from`, `:to`, `:limit`, `:offset`, `:granularity` e `:region` são parâmetros JDBC. A granularidade é convertida para um enum `DAY`/`MONTH` antes de virar parâmetro de `date_trunc`; para `region`, existem duas consultas estáticas (com e sem filtro), escolhidas por um `if`.

O teste `ReportingApiTest` envia `region="SUL' OR '1'='1"` e verifica que o banco a trata como **valor literal** (retorna zero pedidos), não como SQL. O mesmo vale para `X-Request-Id`, categorias, etc. — nunca há interpolação de entrada em texto SQL.

### 10.5 Lendo um plano com `EXPLAIN ANALYZE`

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

Plano observado neste ambiente com dados mínimos:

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

Como interpretar:

- **`EXPLAIN`** mostra o plano estimado; **`EXPLAIN ANALYZE`** executa de verdade e mostra tempo/linhas reais. **`BUFFERS`** mostra páginas lidas do cache (`shared hit`) e do disco (`read`).
- **Nós**: `Scan` (Index/Bitmap/Seq), `Join` (Nested Loop/Hash/Merge), `Aggregate` (GroupAggregate/HashAggregate), `Sort`, `Limit`.
- **Estimativa × real**: `rows=2` no plano vs `rows` reais; grande diferença indica estatísticas desatualizadas (`ANALYZE`) ou correlação entre colunas.
- **Sinais de alerta**: `Seq Scan` em tabela grande com filtro seletivo; `Sort` com `external merge Disk` (derramando para disco); `Nested Loop` com muitas linhas externas; filtros aplicados tarde.
- **Índices parciais**: `idx_orders_confirmed_at` e `idx_orders_region_confirmed_at` têm predicado `WHERE status = 'CONFIRMED'`; o planejador só os usa quando a consulta garante esse status (como nos relatórios).
- Com poucos dados, o planejador escolhe caminhos baratos (às vezes `Seq Scan`); índices fazem diferença com volume. Meça com dados representativos antes de concluir algo.

**SQL nativo não é automaticamente mais rápido que JPQL**: ambos acabam virando SQL no PostgreSQL. A vantagem aqui é o controle sobre recursos específicos do banco e a projeção enxuta; o ganho real vem de consulta e índices adequados, verificados com `EXPLAIN ANALYZE`.

Para inspecionar o SQL gerado pelo Hibernate, rode `QUARKUS_HIBERNATE_ORM_LOG_SQL=true ./mvnw quarkus:dev`. `EXPLAIN ANALYZE` executa a consulta; para comandos de escrita, faça dentro de `BEGIN ... ROLLBACK`.

---

## 11. Padrões de arquitetura e princípios aplicados

### 11.1 Padrões táticos e de integração

| Padrão | Onde está no projeto | Problema que resolve |
|---|---|---|
| **Monólito modular** | pacotes por domínio + `ArchitectureTest` | Baixo custo operacional com fronteiras explícitas |
| **Repository** | `ProductRepository`, `OrderRepository`, `InventoryRepository`... | Isola acesso a dados e permite trocar consultas sem afetar serviços |
| **Service Layer** | `OrderService`, `InventoryService`, `PaymentService`... | Casos de uso e transações em um lugar; recursos REST ficam finos |
| **DTO / Mapper** | requests/responses `record`, `OrderMapper`, `ProductMapper` | Desacopla contrato HTTP do modelo JPA |
| **State Machine** | métodos de transição em `Order` + histórico | Impede estados inválidos e registra auditoria |
| **Transactional Outbox** | `outbox_events`, `OutboxWriter`, `OutboxPublisher` | Evita dual write entre PostgreSQL e Kafka |
| **Idempotent Consumer** | `processed_events`, `tryMarkProcessed` | Reentrega at-least-once sem duplicar efeitos |
| **Saga (coreografia por eventos)** | `order.created → payment.requested → payment.approved/declined` | Consistência entre pedido, estoque e pagamento sem 2PC |
| **Compensação** | liberar reserva em recusa/cancelamento/expiração | Desfaz efeitos parciais sem rollback distribuído |
| **Cache-aside** | `ProductCache` + `ProductService` | Reduz leitura no banco mantendo-o como fonte de verdade |
| **Versioned cache keys** | `orders:catalog:version` | Invalidação lógica de listagens sem `KEYS`/`SCAN` |
| **Rate limiter** | `RateLimiterService` no Redis | Mitiga força bruta/abuso em login e recuperação |
| **Dead Letter Queue + Replay** | DLQs do Kafka, `DlqReplayService`, `dlq_replays` | Isola mensagens venenosas sem travar o consumo |
| **Idempotency Key** | `idempotency_keys`, `IdempotencyService` | Retry de cliente não duplica pedidos |
| **Audit Log** | `audit_events`, `AuditWriter` (`REQUIRES_NEW`) | Rastreabilidade mesmo em falhas/rollback |
| **Health Check / Readiness** | SmallRye Health + checks de DB, Redis, Kafka | Orquestradores sabem quando enviar tráfego |
| **Mensuração (Metrics)** | Micrometer, `/q/metrics` | Visibilidade de pedidos, Outbox, cache, pagamentos |
| **Adapter** | `AuthEmailService`/`Mailer`, `WebhookSignatures`, gateway mock | Isola detalhes de infraestrutura atrás de classes pequenas |
| **Feature toggle por perfil** | `own-auth`, `app.payment.mock-auto-approve` | Trilhas didáticas e modos de execução no mesmo código |

### 11.2 Princípios (SOLID, DRY, KISS, YAGNI) na prática

- **SRP (Single Responsibility)**: `OrderResource` só lida com HTTP; `OrderService` com o caso de uso; `OrderRepository` com persistência; `Order` com invariantes; `OutboxPublisher` com publicação. Quando uma classe acumulava duas responsabilidades (ex.: `AuditService` com lógica de transação), ela foi dividida (`AuditService` + `AuditWriter`) para respeitar o proxy transacional do CDI.
- **OCP (Open/Closed)**: adicionar um novo tipo de evento de pagamento é estender o contrato e o switch do consumidor; as regras de estoque ficam encapsuladas em `InventoryService`. Novos meios de pagamento podem entrar como novas implementações de gateway sem mudar o pedido.
- **DIP (Dependency Inversion)**: o projeto **não** cria interfaces para tudo (YAGNI). A inversão aparece onde há uma fronteira real: eventos compartilhados em `messaging.event`, DTOs entre módulos (`ProductSnapshot` em vez da entidade `Product`), e pontos de extensão como o gateway simulado. Se você plugar um PSP real, o próximo passo natural é extrair `PaymentGateway` (interface) com implementações `MockPaymentGateway` e `StripePaymentGateway`, injetadas por configuração.
- **DRY**: `OutboxBackoff` é usado tanto pelo publisher quanto pelo dispatcher de e-mail (que tem sua própria cópia simples de cálculo, podendo ser extraído para reutilização); `PageRequest`/`PageResponse` padronizam paginação; `ErrorResponses` padroniza erros; `ClockProducer` evita `Instant.now()` espalhado.
- **KISS**: sem mensageria reativa em excesso; os consumidores usam `@Blocking` e código imperativo simples; JSON em vez de Avro para manter o laboratório legível; um único banco.
- **YAGNI**: não há abstração de “multi-tenant”, “multi-moeda” ou “microsserviços” sem requisito; o que não é necessário agora está na lista de exercícios, não no código.

### 11.3 Monólito modular × Clean/Hexagonal Architecture

Clean/Hexagonal propõe que o domínio não conheça frameworks e que dependências apontem para dentro (portas e adaptadores). O projeto é **pragmaticamente inspirado** nisso, sem cerimônia excessiva:

- O domínio (`Order`, `InventoryItem`) tem regras e não conhece HTTP nem Kafka.
- Entidades JPA são usadas diretamente pelos serviços (não há mapeamento domínio ⇄ persistência separado), uma simplificação assumida.
- Serviços dependem de repositórios concretos (Panache/`EntityManager`), não de interfaces — menos indireção, mais legibilidade.
- As fronteiras entre módulos são protegidas por DTOs, snapshots e eventos, e verificadas por ArchUnit.

Se o objetivo fosse trocar o banco ou expor o domínio como biblioteca, valeria extrair interfaces de repositório e separar o modelo de persistência. Para este contexto, o custo adicional não se justifica; saber **por que** não foi feito também é maturidade de arquitetura.

### 11.4 Consistência: ACID local + consistência eventual entre etapas

- **Dentro de uma transação PostgreSQL**, tudo é ACID: pedido + itens + histórico + Outbox; reserva + reservas + movimentos; pagamento + resultado + Outbox; consumed events + efeitos.
- **Entre etapas da saga**, há **consistência eventual**: logo após o `POST`, o pedido está `PENDING`; algum tempo depois `PAYMENT_PENDING`; depois `CONFIRMED`/`REJECTED`. O cliente precisa consultar o status (ou aguardar notificação). Isso é uma escolha explícita, não um bug.
- **Invariantes que nunca quebram** (graças a constraints + transações): saldo físico ≥ 0; reservado ≤ físico; pedido `CONFIRMED` tem `confirmed_at`; `REJECTED` tem motivo; não existe pedido sem cliente; não existe item sem pedido/produto; um evento é processado no máximo uma vez por consumidor; uma `Idempotency-Key` pertence a um único pedido por cliente.
- **Invariantes que são eventualmente verdadeiras**: “todo pedido `PENDING` acaba em estado final se o sistema ficar saudável” depende do Outbox ser drenado, do Kafka reter mensagens e dos consumidores processarem/DLQ. Monitoramento de backlog/idade do Outbox, lag do consumidor e DLQ são parte da operação (ver seção 12).

### 11.5 API e contrato

- **Versionamento**: a API está em `/api/...` sem versão explícita (`/v1`). Em produção, versionar desde cedo (path ou header) evita quebras.
- **Paginação consistente**: offset (`page`, `size` ≤ 100, `PageResponse`) e cursor (feed).
- **Erros**: envelope único com `code`, `message`, `path`, `requestId`, `details`.
- **Validação em camadas**: formato no DTO (`400`), regras de negócio no serviço (`404/409/422`), constraints no banco (última defesa).
- **Idempotência**: `Idempotency-Key` em criação de pedido; webhook idempotente por estado; consumidores idempotentes por `eventId`.
- **Segurança**: autenticação delegada (OIDC) ou própria; autorização por papel + ownership; webhook assinado; headers de segurança em produção (HSTS, CSP) são responsabilidade do proxy/ingress.
- **Observabilidade no contrato**: `X-Request-Id` aceito/gerado e ecoado; logs correlacionáveis.

### 11.6 Doze fatores (12-Factor App) no projeto

| Fator | Como aparece |
|---|---|
| Configuração no ambiente | `DB_URL`, `OIDC_AUTH_SERVER_URL`, `PAYMENT_WEBHOOK_SECRET`, etc.; `.env.example`; sem credenciais reais no repositório |
| Dependências explícitas | `pom.xml` + BOM + Maven Wrapper |
| Processos sem estado | sessões no banco/Redis; instâncias podem escalar horizontalmente (o lock/`SKIP LOCKED` e idempotência suportam múltiplas instâncias) |
| Portas | serviço HTTP na porta `HTTP_PORT` (8080); health em `/q/health` |
| Logs como fluxo | logs no stdout; `requestId` no MDC |
| Processos administrativos | jobs (`OutboxPublisher`, `OrderExpiryJob`, dispatcher) como processos internos; em produção, avaliar execução separada/leader election |
| Paridade dev/prod | mesmas imagens de dependências; Compose local; Dev Services em teste; diferenças (Keycloak dev, H2, autoapprove) documentadas |
| Desligamento gracioso | `ShutdownEvent`, `preStop` no Kubernetes, `terminationGracePeriodSeconds` |

---

## 12. Observabilidade, segurança e operação

### 12.1 Os três pilares da observabilidade

- **Métricas**: números agregados ao longo do tempo (contadores, gauges, histogramas). Baratos de armazenar e ideais para alertas.
- **Logs**: eventos discretos com contexto. O projeto usa logs estruturados por mensagem (`LOG.infof("Pedido confirmado id=%s paymentId=%s", ...)`) e `requestId` no MDC; nunca loga senha, token, e-mail ou payload completo de cliente.
- **Tracing**: trilha de uma requisição através de serviços (spans). A extensão `quarkus-opentelemetry` está presente, mas o exportador fica desligado por padrão (`quarkus.opentelemetry.enabled=${OTEL_ENABLED:false}`); pode ser ativado com `OTEL_ENABLED=true` e `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT`. Em dev, `OBSERVABILITY_DEV_ENABLED=true` habilita o Dev Service Grafana LGTM do Quarkus (testado apenas o start; não foi usada uma stack externa de traces).

**Métricas de negócio instrumentadas** (via `MeterRegistry`):

| Métrica | Onde é incrementada | Uso |
|---|---|---|
| `orders_created_total` | `OrderService.create` | Volume de pedidos |
| `orders_confirmed_total` | `OrderPaymentResultService` | Pedidos confirmados |
| `orders_rejected_total{reason="stock"\|"payment"}` | settlement / payment result | Taxa de rejeição por causa |
| `orders_expired_total` | `OrderExpiryService` | Reservas vencidas |
| `outbox_published_total` / `outbox_failed_total` | `OutboxPublisher` | Saúde da publicação |
| `cache_requests_total{cache="catalog",result="hit"\|"miss"}` | `ProductCache` | Hit ratio do catálogo |
| `auth_login_total{result="success"\|"failure"}` | `AuthService` | Tentativas de login |
| `auth_password_reset_completed_total` | `AuthService` | Resets concluídos |
| `payments_processed_total{result="approved"\|"declined"}` | `PaymentService` | Resultados de pagamento |
| `dlq_replayed_total` | `DlqReplayService` | Replays de DLQ |

Além dessas, o Quarkus expõe métricas JVM, HTTP server (`http_server_requests_seconds_*`), pool de conexões, Kafka client etc. `infra/prometheus/alerts.yml` traz exemplos de alertas (aumento de falhas do Outbox, volume de pagamentos recusados, replay de DLQ, 5xx > 2%, aplicação indisponível). Eles não foram executados contra um Prometheus real neste ambiente — são um ponto de partida para produção.

**O que monitorar em produção** (além dos contadores):

- idade do evento `PENDING` mais antigo no Outbox e tamanho do backlog;
- consumer lag por partição e tópico;
- contagem de mensagens nas DLQs;
- latência p95/p99 e taxa de erro por endpoint;
- taxa de hit do cache e latência do Redis;
- conexões ativas no pool do PostgreSQL e locks aguardando.

### 12.2 Health checks e probes

- `/q/health/live`: a aplicação está viva (não depende de serviços externos).
- `/q/health/ready`: pronta para tráfego — inclui banco, Redis e canais Kafka. Se o Kafka cair, o pod sai do balanceamento; quando voltar, volta a receber tráfego.
- `/q/health/started`: usada como `startupProbe` no Kubernetes, para dar tempo à inicialização antes de liveness/readiness.
- Em Kubernetes (`deploy/k8s/deployment.yaml`), há `startupProbe`, `livenessProbe`, `readinessProbe`, `preStop` com `sleep 5` e `terminationGracePeriodSeconds: 45` para permitir que o load balancer retire o pod antes do desligamento. Os manifests foram validados sintaticamente, mas não aplicados em um cluster.

### 12.3 Segurança: ameaças e mitigações no projeto

| Ameaça | Mitigação no projeto | Limite / próximo passo |
|---|---|---|
| Acesso sem token | `@RolesAllowed` em recursos; OIDC valida assinatura/exp/aud | — |
| Token de outro cliente/serviço | `quarkus.oidc.token.audience=orders-api`; mapper de audiência no Keycloak | — |
| Escalada de privilégio | papéis no realm; testes 403 para customer/operator | — |
| IDOR (acessar pedido de outro) | ownership no serviço; 404 em vez de 403 | — |
| Enumeração de contas | forgot/resend sempre 202; login genérico; timing equalizado | `409 EMAIL_ALREADY_REGISTERED` no cadastro ainda revela existência (trade-off de UX; em produção, avalie resposta genérica + e-mail) |
| Força bruta | bloqueio após 5 falhas + rate limit por IP/e-mail no Redis | fail-open; CAPTCHA/MFA recomendados em produção |
| Roubo de sessão (XSS) | cookie `HttpOnly` | CSP no frontend/proxy |
| CSRF | `SameSite=Lax` | adicionar token CSRF/Origin check para produção com cookies |
| Fixação de sessão | novo token aleatório a cada login; revogação em reset/troca | — |
| Token de reset vazado | TTL curto, uso único, só hash no banco, invalidação de tokens anteriores | — |
| Força bruta em senha | Argon2id (memory-hard), política de senha | verificação HIBP não implementada |
| Webhook forjado | HMAC-SHA256 do corpo bruto em tempo constante | em produção, incluir timestamp/nonce para anti-replay e rotação de segredo |
| Replay de webhook | idempotência por estado (mesmo resultado → 200; divergente → 409) | — |
| Injeção de SQL | parâmetros vinculados em JPQL e SQL nativo; teste com `' OR '1'='1` | — |
| Mass assignment | DTOs de entrada explícitos; nada de `@RequestBody` direto em entidade | — |
| Vazamento de dados em logs | logs sem e-mail/token/senha/payload; auditoria separada | revisar novos logs em code review |
| Segredos no repositório | `.env` no `.gitignore`; `.env.example`; `secret.example.yaml` só com placeholders; prod sem defaults | usar Vault/External Secrets em produção |
| Dependências vulneráveis | BOM Quarkus atualizado; CI sugerida com build | adicionar OWASP Dependency-Check/Trivy ao CI |
| DDoS / abuso | rate limit em auth; limites de validação (50 itens, quantidade 100k, size 100) | rate limit global no gateway |
| CORS | não configurado (API sem navegador) | configurar origens permitidas ao expor para SPA |

### 12.4 LGPD e dados pessoais

O sistema trata e-mail e nome (clientes/usuários). Boas práticas já presentes: minimização (não há CPF, endereço, cartão), hash de senha/token, logs sem PII, auditoria. O que falta para conformidade plena: política de retenção e expurgo (auditoria, e-mails, idempotência, sessões, tokens, Outbox), fluxo de acesso/eliminação/anonimização de dados do titular, registro de base legal e contrato de operadores (Keycloak, SMTP, banco). A tabela `customers` pode ser anonimizada mantendo pedidos para obrigações fiscais/auditoria.

### 12.5 Operação local, imagem e deploy

- **Docker Compose**: PostgreSQL, Redis, Kafka KRaft, Mailpit e Keycloak com healthchecks; credenciais e `start-dev` apenas para laboratório. Kafka local usa 1 nó, replication factor 1 e auto-criação de tópicos — inadequado para produção (use 3 brokers, RF 3, `min.insync.replicas=2`, criação por IaC, TLS/SASL).
- **Dockerfile multi-stage**: build com Maven/JDK 21 e runtime `eclipse-temurin:21-jre`, usuário `appuser` (uid 1001), `MaxRAMPercentage=75`, `ExitOnOutOfMemoryError`, `quarkus.http.host=0.0.0.0`. A imagem foi construída localmente; o jar em `prod` foi executado contra o Compose e validado (OIDC, Mailpit, saga completa).
- **CI** (`.github/workflows/ci.yml`): setup JDK 21, cache Maven, `./mvnw -B verify` (testes com Dev Services) e `docker build`. Não foi executado no GitHub neste ambiente.
- **Kubernetes** (`deploy/k8s`): Namespace, ConfigMap, Secret de exemplo, Deployment (2 réplicas, probes, securityContext non-root/read-only rootfs, preStop), Service, Ingress e HPA. Validados sintaticamente; não aplicados em cluster.
- **Carga** (`load/order-burst.js`): script k6 com `shared-iterations` para disputa de estoque; não executado neste ambiente.

---

## 13. Testes: como o projeto prova o que afirma

### 13.1 Estratégia

- **Unitários rápidos (sem Quarkus)**: regras puras de domínio (`OrderDomainTest`, `InventoryItemTest`, `OutboxBackoffTest`, `RevenueGranularityTest`, `PaginationTest`) + regras de arquitetura (`ArchitectureTest`).
- **Integração com serviços reais**: `@QuarkusTest` sobe a aplicação e usa **PostgreSQL, Redis, Kafka e Keycloak reais** via Dev Services/Testcontainers. Não há mocks de infraestrutura nos testes de integração.
- **Pirâmide adaptada**: 34 testes unitários/arquitetura e 42 de integração (total **76** na última execução). A base unitária cobre lógica; a integração cobre transações, locks, SQL nativo, Kafka, cache e segurança — coisas que mock não prova.
- **Sem “testar implementação”**: os testes verificam comportamento observável (status HTTP, corpo, estado no banco/estoque, mensagens na DLQ, e-mails no MockMailbox), não detalhes internos.

### 13.2 Ferramentas e técnicas usadas

| Técnica | Onde | Para que serve |
|---|---|---|
| `@QuarkusTest` | testes de integração | sobe a aplicação em porta aleatória (`quarkus.http.test-port=0`) |
| Dev Services + imagens fixadas | `application.properties` `%test` | PostgreSQL 17, Redis 8.4, Kafka nativo 4.2.0, Keycloak 26.8.4 reais |
| `@TestSecurity(user=..., roles=...)` | testes de negócio | injeta identidade sem passar pelo login, mantendo `@RolesAllowed` ativo |
| `@QuarkusTestProfile` | `ProductCacheExpiryTest`, `OrderSettlementTest`, `ManualPaymentTest`, `DlqReplayTest`, `OidcKeycloakTest` | sobrescreve configuração por classe (TTL, publisher desligado, autoapprove, broker isolado, OIDC ligado) |
| `RestAssured` | todos os testes de API | DSL para requisições e asserções HTTP |
| `Awaitility` | fluxos assíncronos | espera com timeout e polling até uma condição (pedido `CONFIRMED`, e-mail enviado, chave expirada) |
| `MockMailbox` | `AuthApiTest`, `OrderFlowTest` | captura e-mails em vez de enviar SMTP; permite extrair tokens de verificação/reset |
| `KafkaConsumer`/`KafkaProducer` “crus” | `OrderSettlementTest`, `DlqReplayTest` | ler DLQ e semear mensagens para testar o consumidor |
| `ExecutorService` + `CountDownLatch` | `OrderSettlementTest` | disparar duas reservas concorrentes e provar ausência de overselling |
| `TestDataFixture` | `src/test/java/.../support` | prepara estados não alcançáveis pela API (pedido `PENDING` sem pré-checagem, pedidos em datas específicas, leituras diretas) |
| `@Transactional` em fixture | idem | insere dados diretamente via SQL/`EntityManager` em transação própria |
| ArchUnit | `ArchitectureTest` | impede ciclos e dependências proibidas entre módulos |

### 13.3 Exemplos comentados

**Concorrência de reservas** (`OrderSettlementTest.reservasConcorrentesNaoVendemMaisDoQueOEstoqueDisponivel`):

```java
UUID productId = createProduct("7.00", 5);
UUID order1 = fixture.seedPendingOrder(productId, new BigDecimal("7.00"), 4, "SUL");
UUID order2 = fixture.seedPendingOrder(productId, new BigDecimal("7.00"), 4, "SUL");
OrderCreatedEvent event1 = eventFor(order1, productId, new BigDecimal("7.00"), 4);
OrderCreatedEvent event2 = eventFor(order2, productId, new BigDecimal("7.00"), 4);

ExecutorService pool = Executors.newFixedThreadPool(2);
CountDownLatch ready = new CountDownLatch(2);
CountDownLatch start = new CountDownLatch(1);
// duas tasks chamam settlementService.handle(eventX) ao mesmo tempo, após start.countDown()
SettlementOutcome outcome1 = future1.get(20, TimeUnit.SECONDS);
SettlementOutcome outcome2 = future2.get(20, TimeUnit.SECONDS);

assertEquals(Set.of(SettlementOutcome.PAYMENT_PENDING, SettlementOutcome.REJECTED), Set.of(outcome1, outcome2));
assertEquals(4, reservedOf(productId));       // apenas um pedido reservou 4
assertEquals(5, quantityOf(productId));       // reserva não altera o saldo físico
assertEquals(1, availableOf(productId));      // disponível = 5 - 4
assertEquals(Set.of("PAYMENT_PENDING", "REJECTED"), Set.of(orderStatus(order1), orderStatus(order2)));
```

O teste usa `@TestProfile(NoPublisherProfile.class)` (`app.outbox.publisher-enabled=false`) para que o fluxo pare em `PAYMENT_PENDING` e não avance para pagamento/confirmação durante as asserções. As duas threads disputam o lock da linha de estoque; uma reserva, a outra vê o disponível atualizado após o lock e é rejeitada.

**Duplicata via Kafka** (`OrderSettlementTest.duplicataEntreguePeloKafkaEhIdempotente`): envia o mesmo payload duas vezes para `order-events` com a mesma chave (`orderId`), aguarda `PAYMENT_PENDING` com `reservedQuantity == 4`, dorme 1,5 s e verifica que a reserva continua 4 e `processedEventCount(eventId) == 1`. Como o publisher está desligado, o pagamento não avança; o foco é o consumidor de `order.created`.

**Webhook e pagamento manual** (`ManualPaymentTest`): `@TestProfile` com `app.payment.mock-auto-approve=false`; cria pedido via API, faz polling até `PAYMENT_PENDING` e cobrança `PENDING`, assina o corpo do webhook com HMAC (usando `WebhookSignatures.sign`), testa assinatura inválida (401), aprovação (200 → `CONFIRMED`, estoque baixado), recusa (`REJECTED`, reserva liberada), cancelamento (`CANCELLED`, cobrança cancelada via evento) e expiração (força `expires_at` no passado com o fixture e chama `expiryService.expireOverdue`).

**OIDC real** (`OidcKeycloakTest`): sobe Keycloak com o realm importado; obtém tokens por `password grant` (client público `orders-web`) e `client_credentials` (`orders-service`); valida 401 sem token, 403 por papel, 404 para pedido/pagamento de outro cliente, listagem filtrada, acesso M2M a relatórios, qualquer cliente negando M2M em catálogo, e endpoints `/api/auth/**` retornando `404 AUTH_MODE_DISABLED`.

**Auth própria real** (`AuthApiTest`, sem `@TestSecurity`): usa HTTP real e cookie; MockMailbox fornece tokens de verificação/reset. Cobre registro, verificação, login, sessão, logout, reset com revogação de todas as sessões, reutilização de token, política de senha, rate limit, bloqueio após 5 falhas, troca de senha. O teste de logout/rotas usa o cookie explicitamente porque o cookie jar do Postman também foi desabilitado na coleção pelo mesmo motivo.

**Idempotência de requisição e cursor** (`OrderFeaturesTest`): replay da mesma `Idempotency-Key` devolve o mesmo pedido com `Idempotent-Replayed: true`; corpo diferente gera 409; verifica que só existe um `order.created` para o pedido. O feed por cursor cria pedidos em 2100 (para ficarem no topo) e verifica duas páginas sem sobreposição.

**DLQ e replay** (`DlqReplayTest`, broker isolado via `quarkus.kafka.devservices.shared=false`): envia um `order.created` válido direto para `order-events-dlq` com um `KafkaProducer`, chama `POST /api/admin/dlq/replay`, aguarda o pedido ser confirmado e verifica que uma segunda chamada retorna `replayed=0`.

### 13.4 Isolamento de dados entre testes

Os testes compartilham o mesmo banco/containers por perfil de aplicação. Para não depender de ordem de execução:

- produtos e categorias usam UUID/`Date.now()` no nome;
- relatórios semeiam pedidos em janelas de tempo fixas (2001) e consultam apenas essas janelas;
- o teste de paginação usa status `EXPIRED` com datas em 2099; o feed usa `PENDING` em 2100;
- `OrderFlowTest` tira uma “foto” da contagem de e-mails antes de criar o pedido e compara com `antes + 1`;
- o teste de expiração usa um perfil com `reservation-sweep-interval=1h` para o job não interferir.

### 13.5 O que os testes **não** cobrem

- queda real de broker/consumidor durante o fluxo (o comportamento de claim/lease/backoff é testado no repositório; o caos manual está sugerido na seção 14);
- expiração real aguardando 15 minutos (o teste força `expires_at` e chama o serviço);
- imagem nativa, carga (k6), Kubernetes, pipeline no GitHub, Prometheus/Grafana/OTel externos;
- handshake OAuth real com Google/GitHub (script validado com credenciais fictícias);
- fluxo de reset de senha do Keycloak é validado manualmente (o automatizado cobre o módulo próprio);
- segurança ofensiva (ZAP/pen test), dependências vulneráveis (SCA), MFA.

### 13.6 Executando e lendo os testes

```bash
./mvnw test                                   # todos (Docker necessário)
./mvnw test -Dtest=OrderFlowTest              # fluxo completo + pagamento + e-mail
./mvnw test -Dtest=OrderSettlementTest        # reservas, duplicatas, concorrência, DLQ
./mvnw test -Dtest=ManualPaymentTest          # webhook, cancelamento, expiração
./mvnw test -Dtest=OidcKeycloakTest           # Keycloak real
./mvnw test -Dtest=AuthApiTest                # auth própria real
./mvnw test -Dtest=ProductCacheExpiryTest     # expiração Redis (perfil TTL 2 s)
./mvnw test -Dtest=ArchitectureTest           # regras ArchUnit
```

Dica de estudo: leia primeiro o nome do teste e tente prever o que ele verifica; depois leia as asserções e, por fim, o código de produção que ele exercita. Para entender um fluxo, rode um teste isolado com `-Dtest=...` e acompanhe os logs `INFO` (pedido criado, reservado, pagamento aprovado, pedido confirmado).

---

## 14. Roteiro prático de estudo

### 14.1 Explorando o fluxo feliz manualmente

```bash
docker compose up -d
./mvnw quarkus:dev
```

Em outro terminal, obtenha tokens do Keycloak:

```bash
KC=http://localhost:8081/realms/orders/protocol/openid-connect/token
token() {
  curl -s -X POST "$KC" -H 'Content-Type: application/x-www-form-urlencoded' \
    --data-urlencode grant_type=password --data-urlencode client_id=orders-web \
    --data-urlencode "username=$1" --data-urlencode "password=$2" \
    | jq -r .access_token
}
ADMIN=$(token admin@orders.local 'Admin@123456')
CUSTOMER=$(token customer@orders.local 'Customer@123456')
```

Crie o produto e o pedido:

```bash
PRODUCT=$(curl -s -X POST http://localhost:8080/api/products \
  -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' \
  -d '{"name":"Notebook Estudo","category":"informatica","price":3500.00,"initialStock":10}' | jq -r .id)

ORDER=$(curl -s -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer $CUSTOMER" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: estudo-1' \
  -d "{\"region\":\"SUDESTE\",\"items\":[{\"productId\":\"$PRODUCT\",\"quantity\":2}]}")
echo "$ORDER" | jq
ORDER_ID=$(echo "$ORDER" | jq -r .id)

# acompanhe a transição
watch -n 1 "curl -s http://localhost:8080/api/orders/$ORDER_ID -H 'Authorization: Bearer $CUSTOMER' | jq '{status, confirmedAt, rejectionReason}'"
```

Enquanto observa, inspecione:

```bash
# Estoque (físico, reservado, disponível)
curl -s http://localhost:8080/api/products/$PRODUCT/stock | jq
# Histórico de transições
curl -s http://localhost:8080/api/orders/$ORDER_ID/history -H "Authorization: Bearer $CUSTOMER" | jq
# Cobrança
curl -s http://localhost:8080/api/orders/$ORDER_ID/payment -H "Authorization: Bearer $CUSTOMER" | jq
# Outbox e eventos processados
docker exec orders-postgres psql -U orders -d orders -c \
  "select event_type, status, attempts, published_at from outbox_events where aggregate_id='$ORDER_ID' order by created_at;"
docker exec orders-postgres psql -U orders -d orders -c \
  "select pe.consumer_name, pe.event_id, pe.processed_at from processed_events pe
   join outbox_events oe on oe.id = pe.event_id where oe.aggregate_id='$ORDER_ID';"
```

Pergunte-se: por que o status inicial é `PENDING`? Quais eventos foram publicados e em que ordem? Quem mudou o estoque de 10 para 8? Em que momento a reserva existiu?

### 14.2 Simulando indisponibilidade do Kafka

1. Com a aplicação rodando, `docker compose stop kafka`.
2. Crie um pedido: a resposta deve ser `201 PENDING`.
3. Observe `outbox_events`: `order.created` em `PENDING`, `attempts` aumentando e `available_at` no futuro (backoff); `/q/health/ready` deve ficar `DOWN`.
4. `docker compose start kafka` e acompanhe o evento ficar `PUBLISHED`, o pedido `PAYMENT_PENDING` e depois `CONFIRMED`.
5. Reflita: por que o pedido não foi perdido? Qual a garantia de entrega? O que aconteceria se o publisher morresse depois do ack e antes de `markPublished`?

### 14.3 Explorando o cache e o rate limit no Redis

```bash
docker exec orders-redis redis-cli --scan --pattern 'orders:*'
docker exec orders-redis redis-cli TTL orders:catalog:product:$PRODUCT
docker exec orders-redis redis-cli GET orders:catalog:version
# altere o produto direto no banco e veja o cache servir o valor antigo até o TTL/invalidação
```

No perfil `own-auth`, após 3 chamadas de `/api/auth/password/forgot` para o mesmo e-mail (limite 5 em dev; em teste é 2), observe as chaves `ratelimit:*` e o `TTL`.

### 14.4 Exercitando a auth própria e o Mailpit

```bash
./mvnw quarkus:dev -Dquarkus.profile=own-auth
# use a pasta 07 da coleção Postman ou o roteiro do README; abra http://localhost:8025 para ver os e-mails
```

Observe no banco:

```sql
select email, status, email_verified_at, failed_login_attempts, locked_until from auth_users;
select token_hash, expires_at, used_at, revoked_at from auth_sessions;
select purpose, token_hash, expires_at, used_at from auth_one_time_tokens;
select action, actor_type, target_id, occurred_at from audit_events order by id desc limit 20;
```

Note que você **não consegue** ver o token cru da sessão nem o hash da senha em texto puro — apenas hashes. No Mailpit, veja o link com o token cru (que só existe no e-mail).

### 14.5 Exercitando pagamentos manuais e webhook

```bash
APP_PAYMENT_MOCK_AUTO_APPROVE=false ./mvnw quarkus:dev
```

Use a pasta `08` da coleção Postman (ou assine manualmente):

```bash
BODY='{"paymentId":"<id>","status":"DECLINED","gatewayTransactionId":null,"reason":"Teste"}'
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac 'dev-webhook-secret-change-me' -hex | sed 's/^.* //')
curl -s -X POST http://localhost:8080/api/payments/webhook \
  -H 'Content-Type: application/json' -H "X-Signature: $SIG" -d "$BODY"
```

Altere um caractere do corpo sem recalcular a assinatura e veja o `401 INVALID_SIGNATURE`.

### 14.6 Exercícios de implementação (do mais simples ao mais avançado)

1. **Adicionar `eventVersion` aos eventos** (`record` + `@JsonIgnoreProperties(ignoreUnknown = true)`) e um teste de compatibilidade com payload sem o campo.
2. **Expurgar `outbox_events` publicados** com mais de X dias: criar job agendado, repositório com `DELETE ... WHERE status='PUBLISHED' AND published_at < :cutoff LIMIT ...` (ou `ctid`) e teste com dados antigos. Fazer o mesmo para `processed_events`, `audit_events`, `idempotency_keys`, sessões/tokens expirados.
3. **Cursor pagination em produtos** (mesma técnica de `(name, id)`), mantendo a paginação offset.
4. **Optimistic locking em `Product`** (`@Version`) e tratamento de `OptimisticLockException` → `409`.
5. **Endpoint administrativo de consulta de DLQ** (listarheaders e payloads com paginação) antes do replay.
6. **Interface `PaymentGateway`** com implementações `MockPaymentGateway` e um gateway fake via WireMock, escolhidas por configuração; idempotência por `paymentId` no gateway.
7. **Reembolso (refund)**: ao receber `payment.approved` para pedido já `CANCELLED`/`EXPIRED`, publicar `payment.refund-requested`, consumir e registrar `payments.status = REFUNDED`; adicionar `REFUND` ao ledger de estoque quando o pedido confirmado for cancelado.
8. **Single-flight/lock distribuído no cache** com `SET chave NX PX` + liberação por script Lua e comparação com o lock pessimista do banco.
9. **Idempotência também no webhook por `eventId` do gateway** (tabela `webhook_events`), além da idempotência por estado do pagamento.
10. **Outbox com CDC (Debezium)**: subir Debezium/Connect no Compose e publicar a partir do WAL, comparando com o polling; discutir prós/contras (latência, complexidade, ordenação).
11. **Métricas de backlog** (`Gauge` com contagem de `outbox_events` pendentes e idade do mais antigo; lag do consumidor) e alertas no Prometheus.
12. **BFF/SPA** com Authorization Code + PKCE e cookie de sessão; configurar CORS e CSRF.
13. **MFA (TOTP)** no módulo próprio (segredo criptografado, códigos de recuperação) ou habilitar MFA no Keycloak.
14. **Teste de caos automatizado**: Testcontainers para Kafka com `pause`/`stop` do container durante o fluxo.
15. **Relatórios com materialized view** e comparação de `EXPLAIN ANALYZE` antes/depois com volume.

---

## 15. Perguntas de revisão, glossário e mapa de arquivos

### 15.1 Perguntas de revisão (responda antes de abrir as respostas)

1. Qual a diferença entre autenticação e autorização? Dê um exemplo de cada no projeto.
2. Por que a API não guarda senhas no modo OIDC? O que ela guarda na tabela `customers`?
3. O que é PKCE e por que ele é importante para SPAs e apps móveis?
4. Por que `quarkus.oidc.token.audience` é importante? O que aconteceria se não fosse configurado?
5. Qual a diferença entre Client Credentials e Authorization Code? Onde cada um é usado?
6. Por que o reset de senha sempre retorna 202, mesmo para e-mail inexistente?
7. Explique por que o token de sessão é armazenado como hash no banco.
8. Por que `AuthService.login` usa `dontRollbackOn`? O que quebraria sem isso?
9. O que é Argon2id e por que não usar SHA-256 para senhas?
10. O que faz o `OwnSessionAuthenticationMechanism` e por que ele usa `runSubscriptionOn(workerPool)`?
11. O que é o problema do dual write e como o Outbox o resolve?
12. Por que o `claimBatch` usa `FOR UPDATE SKIP LOCKED` e `locked_until`?
13. Qual a garantia de entrega do publisher? E do consumidor? O projeto oferece exactly-once? Justifique.
14. Como o consumidor lida com duplicatas concorrentes do mesmo `eventId`?
15. Por que reservar estoque não baixa o saldo físico? Quando o físico é baixado?
16. Por que as linhas de estoque são bloqueadas em ordem crescente de `product_id`?
17. Qual a diferença entre a pré-checagem de estoque e a reserva autoritativa?
18. Como o cache de listagens é invalidado sem usar `KEYS`/`SCAN`?
19. Por que o relatório usa `confirmed_at` e não `created_at`? Por que o período é `[from, to)`?
20. Por que o teste de desempate de UUID não usa `UUID.compareTo` do Java?
21. Por que o método do consumidor Kafka não é `@Transactional`, mas o serviço que ele chama é?
22. O que acontece se o Kafka ficar indisponível durante a criação de um pedido? E se o consumidor ficar indisponível por horas?

<details>
<summary>Respostas resumidas</summary>

1. Autenticação = quem é você (validar JWT do Keycloak ou sessão própria); autorização = o que pode fazer (`@RolesAllowed`, ownership de pedidos).
2. Porque a identidade é delegada ao Keycloak; a API guarda apenas o vínculo `(auth_provider, auth_subject)` com e-mail/nome para fins de negócio.
3. Proof Key for Code Exchange: o cliente gera `code_verifier`, envia o hash (`code_challenge`) na autorização e prova posse do verificador na troca do code; impede que um code interceptado seja trocado por um atacante.
4. Garante que um token emitido para outro cliente/serviço não seja aceito pela API; sem isso, tokens com `aud` diferente poderiam ser usados (confused deputy).
5. Client Credentials autentica o próprio cliente (M2M, ex.: `orders-service` acessando relatórios); Authorization Code autentica um usuário via navegador e devolve tokens em nome dele.
6. Para não revelar se o e-mail está cadastrado (anti-enumeração de contas).
7. Se o banco vazar, o atacante não consegue usar os hashes como tokens de sessão; o token cru só existe no cookie do cliente.
8. Porque sem `dontRollbackOn` a exceção de credencial inválida faria rollback do incremento de tentativas e do `locked_until`, desativando o bloqueio por força bruta.
9. É uma função de hash memory-hard recomendada para senhas; SHA-256 é rápida e projetada para integridade, permitindo bilhões de tentativas por segundo em GPUs.
10. Lê o cookie `orders_session`, resolve o hash no banco e monta a `SecurityIdentity` com papéis e atributos; a consulta ao banco é bloqueante, então roda no worker pool para não travar o event loop do Vert.x.
11. Dual write = gravar no banco e publicar no Kafka em operações separadas, sujeitas a perda ou evento fantasma. O Outbox grava o evento na mesma transação do dado; um publicador lê e envia depois, com retry.
12. `SKIP LOCKED` permite que múltiplas instâncias reivindiquem lotes diferentes sem esperar umas às outras; `locked_until` é o lease que recupera eventos de um publicador que caiu e impede reenvio enquanto outro está processando.
13. Publisher: at-least-once (pode reenviar após queda/ack perdido). Consumidor: at-least-once (offset após processamento). Não há exactly-once fim a fim; há efeito no máximo uma vez por `eventId` via `processed_events` na mesma transação.
14. O `INSERT ... ON CONFLICT DO NOTHING` no índice único bloqueia a segunda transação até a primeira commitar; se a primeira commitou, a segunda não insere e retorna `false` (duplicata); se a primeira fez rollback, a segunda processa.
15. Reservar aumenta `reserved_quantity` sem mexer em `quantity`; o físico e o reservado diminuem juntos no consumo (`consumeReservations`), que ocorre quando o pagamento é aprovado.
16. Evita deadlock: todas as transações adquirem locks na mesma ordem global, então duas reservas com produtos em comum não formam ciclo de espera.
17. A pré-checagem é leitura sem lock para feedback rápido (pode sofrer corrida); a reserva autoritativa ocorre no consumidor com lock pessimista e é a decisão final.
18. Um contador `orders:catalog:version` é incrementado a cada escrita; as chaves de listagem incluem a versão (`vN`), então versões antigas deixam de ser consultadas e expiram pelo TTL.
19. A receita só existe quando o pedido é confirmado; `created_at` poderia incluir pedidos que nunca foram pagos. `[from, to)` evita sobreposição/omissão entre períodos consecutivos e é o padrão para intervalos de tempo.
20. Porque o PostgreSQL compara UUID como 16 bytes sem sinal (ordem do hexadecimal), enquanto `UUID.compareTo` do Java compara os bits como `long` com sinal; os resultados podem diferir.
21. Para que cada tentativa do `@Retry` tenha uma transação nova; se a transação estivesse no método do consumidor, ficaria aberta durante o delay entre tentativas ou marcada para rollback, impedindo o retry de funcionar.
22. Na criação, o pedido e o evento ficam no PostgreSQL e a resposta é `201 PENDING`; o publisher tenta depois com backoff. Com o consumidor fora, as mensagens ficam retidas no Kafka e os pedidos ficam pendentes até o consumo retomar (se a retenção não expirar antes).

</details>

### 15.2 Glossário

| Termo | Definição curta |
|---|---|
| **ACID** | Atomicidade, Consistência, Isolamento e Durabilidade de transações |
| **Argon2id** | Função de hash de senha memory-hard, vencedora do Password Hashing Competition |
| **At-least-once** | Entrega garantida pelo menos uma vez; pode duplicar |
| **Audience (`aud`)** | Destinatário pretendido de um token (a API) |
| **Cache-aside** | Aplicação consulta cache e, em miss, busca na fonte e popula o cache |
| **Claim / lease** | Reserva temporária de um evento (`PROCESSING` + `locked_until`) para envio |
| **Consumer group** | Conjunto de consumidores que dividem as partições de um tópico |
| **DLQ** | Dead Letter Queue: tópico para mensagens que falharam após retries |
| **Dual write** | Escrita em dois sistemas sem atomicidade (ex.: banco + Kafka) |
| **Exactly-once** | Semântica de processamento exatamente uma vez; não é o que o projeto promete ponta a ponta |
| **Flyway** | Ferramenta de versionamento de schema via migrations SQL |
| **HMAC** | Código de autenticação com chave (usado no webhook) |
| **Idempotência** | Repetir a mesma operação produz o mesmo efeito/resultado |
| **JIT provisioning** | Criar o registro de cliente na primeira requisição autenticada |
| **JWT** | Token JSON assinado; no OIDC carrega `sub`, `aud`, `exp`, papéis etc. |
| **Keyset pagination** | Paginação por cursor baseada na última chave ordenada (em vez de OFFSET) |
| **KRaft** | Modo do Kafka sem ZooKeeper (controller quorum interno) |
| **OIDC** | OpenID Connect: camada de identidade sobre OAuth2 |
| **Outbox** | Tabela transacional de eventos pendentes, publicados depois |
| **Partição** | Subdivisão ordenada de um tópico Kafka |
| **PKCE** | Extensão do Authorization Code para clientes públicos |
| **Processed events / inbox** | Tabela que registra eventos já processados por consumidor |
| **Saga** | Transação de negócio distribuída em passos locais com compensações |
| **SKIP LOCKED** | Cláusula do PostgreSQL que ignora linhas já bloqueadas |
| **Snapshot (preço)** | Cópia do preço no momento do pedido, imune a mudanças futuras |
| **Testcontainers / Dev Services** | Containers reais efêmeros para testes/dev |
| **TTL** | Tempo de vida de uma chave no cache/token |

### 15.3 Mapa de arquivos para estudo

| Arquivo | O que estudar |
|---|---|
| `pom.xml` | BOM Quarkus, extensões, plugins, Java 21 |
| `src/main/resources/application.properties` | perfis, OIDC, auth própria, Kafka, pagamentos, e-mail, observabilidade |
| `src/main/resources/db/migration/V1..V4` | schema, constraints, índices, expand/backfill/contract |
| `src/main/resources/keycloak/realm-orders.json` | realm, clients, papéis, mappers, SMTP, políticas |
| `docker-compose.yml` | infra local, healthchecks, Keycloak/Mailpit |
| `product/ProductResource.java` + `ProductService.java` + `ProductCache.java` | REST, cache-aside, invalidação versionada |
| `inventory/InventoryItem.java` + `InventoryService.java` | saldo/reserva/ledger, locks ordenados |
| `order/Order.java` | máquina de estados e histórico |
| `order/OrderService.java` + `IdempotencyService.java` | criação transacional, idempotência, cancelamento |
| `order/OrderSettlementService.java` | consumidor idempotente, reserva, rejeição |
| `order/OrderPaymentResultService.java` | confirmação/recusa, consumo/liberação |
| `outbox/OutboxWriter.java` + `OutboxRepository.java` + `OutboxPublisher.java` | Outbox, claim, lease, backoff |
| `messaging/ProcessedEventRepository.java` + `messaging/DlqReplayService.java` | idempotência, replay de DLQ |
| `payment/PaymentService.java` + `PaymentResource.java` + `WebhookSignatures.java` | cobrança, webhook HMAC, idempotência |
| `notification/*` | fila de e-mail e dispatcher |
| `auth/AuthService.java` + `PasswordHasher.java` + `OwnSessionAuthenticationMechanism.java` + `AuthResource.java` | autenticação própria de ponta a ponta |
| `customer/CurrentCustomerService.java` | vínculo identidade → cliente, ownership |
| `reporting/ReportQueries.java` | SQL nativo, paginação/contagem, `date_trunc` |
| `common/*` | erros, mapeadores, paginação, `X-Request-Id` |
| `src/test/java/...` | 18 classes de teste: leia em conjunto com o código que exercitam |
| `postman/` | coleção executável de todos os endpoints nos três modos |
| `deploy/k8s`, `infra/prometheus`, `Dockerfile`, `.github/workflows/ci.yml` | operação, probes, métricas, entrega |

---

> **Dica final:** a melhor forma de consolidar é alterar o código e ver os testes quebrarem/voltarem a passar. Escolha um exercício da seção 14.6, escreva primeiro o teste que expressa o comportamento desejado e só depois implemente. Se algo parecer mágica (um `@Transactional`, um `@RolesAllowed`, um `@Incoming`), volte à seção correspondente e pergunte: “quem é o proxy/interceptor? qual é a transação? qual é a garantia?”. Esse hábito de questionar mecanismos é o que transforma o estudo de um projeto completo em capacidade de projetar sistemas novos.

# SpringStock Architecture Guide

This guide describes the architecture that is implemented in this repository, including how requests, data, and events move between services. It is intended as a source for creating an architecture diagram. Where code and configuration do not line up, the discrepancy is called out rather than silently presenting the intended behavior as working behavior.

## 1. System overview

SpringStock is organized as a set of independently runnable Spring Boot services, with an API gateway as the client-facing HTTP/WebSocket entry point. The services use synchronous HTTP for request/response work and Kafka for selected asynchronous events. MySQL stores service-owned relational data; Redis is used by the market-data service as a price cache.

There is no frontend in the tracked project.

### High-level communication diagram

```mermaid
%%{init: {
  "theme": "base",
  "themeVariables": {
    "background": "#0B1120",
    "primaryColor": "#1E293B",
    "primaryTextColor": "#E2E8F0",
    "secondaryTextColor": "#E2E8F0",
    "tertiaryTextColor": "#E2E8F0",
    "lineColor": "#94A3B8",
    "edgeLabelBackground": "#0B1120",
    "fontFamily": "Inter, system-ui, sans-serif",
    "fontSize": "14px"
  },
  "flowchart": {
    "curve": "basis",
    "nodeSpacing": 30,
    "rankSpacing": 65,
    "padding": 18
  }
}}%%
flowchart LR

    subgraph Board["SpringStock — Event-Driven Microservices Architecture"]
        direction LR

        %% 1. CLIENT
        Client("<b>Client</b><br/>REST · WebSocket")

        %% 2. EDGE
        Gateway("<b>API Gateway</b><br/>:8080 · JWT · WS Proxy")

        %% 3. MICROSERVICES
        subgraph Services["Spring Boot Microservices"]
            direction TB
            User("<b>User Service</b><br/>:8081 · Auth & Wallet")
            Order("<b>Order Service</b><br/>:8083 · Trade Engine")
            Market("<b>Market Data</b><br/>:8082 · Prices & STOMP")
            Portfolio("<b>Portfolio Service</b><br/>:8084 · Holdings & P&L")
            Notify("<b>Notification</b><br/>:8085 · Event Alerts")
        end

        %% 4. INFRASTRUCTURE
        subgraph Infra["Infrastructure (Docker)"]
            direction TB
            MySQL[("<b>MySQL 8</b><br/>4 Isolated Schemas")]
            Redis[("<b>Redis 7</b><br/>Live Price Cache")]
            Kafka(["<b>Apache Kafka</b><br/>Event Bus"])
        end

        %% CLIENT <-> GATEWAY
        Client -->|"REST + JWT"| Gateway
        Client <==>|"STOMP /ws"| Gateway

        %% GATEWAY -> SERVICES
        Gateway -->|"HTTP"| User
        Gateway -->|"HTTP"| Order
        Gateway <==>|"HTTP & STOMP"| Market
        Gateway -->|"HTTP"| Portfolio

        %% INTER-SERVICE SYNC (OPENFEIGN)
        Order -->|"Feign: Wallet"| User
        Order -->|"Feign: Price"| Market
        Portfolio -->|"Feign: Price"| Market

        %% DATA & CACHE
        User -->|"user_db"| MySQL
        Order -->|"order_db"| MySQL
        Market -->|"market_db"| MySQL
        Portfolio -->|"portfolio_db"| MySQL
        Market -->|"Cache"| Redis

        %% ASYNC EVENTS (KAFKA)
        User -.->|"user.registered"| Kafka
        Order -.->|"order.executed / failed"| Kafka
        Market -.->|"stock.price.updated"| Kafka
        Kafka -.->|"order.executed"| Portfolio
        Kafka -.->|"user & order events"| Notify
    end

    %% DARK MODE STYLING
    classDef client fill:#1E1B4B,stroke:#818CF8,stroke-width:2px,color:#E0E7FF
    classDef gateway fill:#2E1065,stroke:#C084FC,stroke-width:2px,color:#F3E8FF
    classDef service fill:#064E3B,stroke:#34D399,stroke-width:2px,color:#ECFDF5
    classDef mysql fill:#172554,stroke:#60A5FA,stroke-width:2px,color:#DBEAFE
    classDef redis fill:#4C0519,stroke:#FB7185,stroke-width:2px,color:#FFE4E6
    classDef kafka fill:#431407,stroke:#FB923C,stroke-width:2px,color:#FFEDD5

    class Client client
    class Gateway gateway
    class User,Order,Market,Portfolio,Notify service
    class MySQL mysql
    class Redis redis
    class Kafka kafka

    style Board fill:#0B1120,stroke:#1E293B,stroke-width:2px,color:#F8FAFC
    style Services fill:#111827,stroke:#334155,stroke-width:1.5px,color:#CBD5E1
    style Infra fill:#111827,stroke:#334155,stroke-width:1.5px,color:#CBD5E1

```

In the diagram, draw the Kafka connections as asynchronous/eventual-consistency paths. Draw the Feign calls as synchronous HTTP calls. The client WebSocket path is routed through the gateway to the market-data service; market-data publishes STOMP messages on its own connection to subscribed clients.

## 2. Services and responsibilities

| Component | Port / protocol | Responsibilities | Direct dependencies |
|---|---|---|---|
| **API Gateway** (`api-gateway`) | HTTP `8080`; WebSocket forwarding | Routes user, market, order, portfolio, and WebSocket traffic. Applies the custom JWT filter to configured protected HTTP routes. | User service, market-data service, order service, portfolio service |
| **User Service** (`user-service`) | HTTP `8081` | Registration/login, user profile, wallet balance operations, JWT issuance, password hashing. | MySQL logical database `user_db`; Kafka producer |
| **Market Data Service** (`market-data-service`) | HTTP and STOMP/SockJS `8082` | Stock catalog, simulated price updates, REST price queries, live price broadcasts. | MySQL logical database `market_db`; Redis; Kafka producer |
| **Order Service** (`order-service`) | HTTP `8083` | Creates and reads orders; gets a price and synchronously debits/credits the user's wallet; publishes order outcome events. | MySQL logical database `order_db`; Market Data Service; User Service; Kafka producer |
| **Portfolio Service** (`portfolio-service`) | HTTP `8084` | Serves portfolio/P&L queries and asynchronously updates holdings from executed-order events. | MySQL logical database `portfolio_db`; Market Data Service; Kafka consumer |
| **Notification Service** (`notification-service`) | Kafka consumer; configured HTTP port `8085` | Consumes user/order events and writes notification text to application logs. No email, push, or other external notification delivery is implemented. | Kafka consumer |
| **MySQL** | `3306` | Shared database server. Services configure separate logical database names and persist their own entities. | User, market-data, order, portfolio services |
| **Redis** | `6379` | Market-price cache written during scheduled price updates and checked for single-symbol lookups. | Market-data service |
| **Kafka** | Host `9092`, Compose-internal `29092` | Event transport for user registration, order outcomes, and market price updates. | User, market-data, order, portfolio, notification services |

There is no service registry or dynamic discovery in the current implementation. The Order and Portfolio services use OpenFeign clients with explicit URLs from configuration. Gateway routes are also configured with fixed `localhost` URLs.

## 3. Synchronous REST and WebSocket paths

### API Gateway route map

The gateway is configured with these destination paths:

| Incoming path | Destination | Gateway authentication |
|---|---|---|
| `/api/v1/users/register`, `/api/v1/users/login` | User Service `http://localhost:8081` | No JWT filter on the dedicated registration/login route |
| `/api/v1/users/**` | User Service `http://localhost:8081` | `JwtAuthFilter` |
| `/api/v1/market/**` | Market Data Service `http://localhost:8082` | `JwtAuthFilter` |
| `/api/v1/orders/**` | Order Service `http://localhost:8083` | `JwtAuthFilter` |
| `/api/v1/portfolio/**` | Portfolio Service `http://localhost:8084` | `JwtAuthFilter` |
| `/ws/**` | WebSocket destination `ws://localhost:8082` | No JWT filter configured |

The market-data service exposes:

- `GET /api/v1/market/stocks` — all current prices from the in-memory price map.
- `GET /api/v1/market/stocks/list` — active stock catalog entries from MySQL.
- `GET /api/v1/market/stocks/{symbol}` — one price, checking Redis first and then the in-memory map.

The WebSocket endpoint is `/ws` using SockJS and STOMP. The service enables a simple broker under `/topic`, and price updates are broadcast to `/topic/prices/{symbol}`. The application destination prefix is `/app`; no client-to-server STOMP handlers are defined in the tracked source.

The User Service exposes:

- `POST /api/v1/users/register` and `POST /api/v1/users/login`.
- `GET /api/v1/users/me` (expects gateway-added `X-User-Id`).
- `GET /api/v1/users/{userId}`.
- `POST /api/v1/users/{userId}/funds/add?amount=...`.
- `POST /api/v1/users/{userId}/funds/remove?amount=...`.
- `POST /api/v1/users/{userId}/funds/credit?amount=...`.

The Order Service controller mappings currently resolve to:

- `POST /api/v1/orders/` — place an order.
- `GET /api/v1/orders/orders` — list the authenticated user's orders.
- `GET /api/v1/orders/orders/{orderId}` — fetch one order.

The doubled `orders` segment on the two GET mappings is present in the controller's mapping declarations and should be represented as-is if documenting the current API.

The Portfolio Service exposes:

- `GET /api/v1/portfolio/me` — portfolio for `X-User-Id`.
- `GET /api/v1/portfolio/{userId}` — portfolio for a supplied user ID.

The gateway proxies paths without a configured path rewrite. Service-to-service Feign traffic does not pass through the gateway.

## 4. Authentication and identity propagation

1. A user registers or logs in directly through the gateway's unfiltered user route.
2. The User Service stores the user and returns an access JWT and refresh JWT along with user data.
3. For configured protected gateway routes, `JwtAuthFilter` expects `Authorization: Bearer <token>`, verifies the token signature with the configured shared secret, and requires a `userId` claim and non-empty subject (email).
4. The gateway forwards the request with `X-User-Id` and `X-User-Email` headers. The User, Order, and Portfolio controllers use `X-User-Id` for relevant operations.

Identity and trust boundaries to show:

- JWT verification is implemented at the gateway; service-to-service HTTP calls from Order/Portfolio use direct configured URLs and do not go through that filter.
- The User Service fund endpoints themselves do not show an authentication check. Order Service calls them directly with user ID in the URL.
- The configured WebSocket route has no JWT filter.
- User Service and Gateway each configure the JWT secret; they must remain aligned for issuance and verification.
- The gateway's filter checks token signature and the required claims, but the code shown does not query user status or implement token revocation.
- The JWT values in application configuration are development values; diagram documentation should identify a shared signing-secret dependency, not copy the secret.

## 5. Main end-to-end flows

### A. Registration and login

**Registration**

1. Client sends registration details to `POST /api/v1/users/register`.
2. User Service checks for an existing email, BCrypt-hashes the password, creates a user with the configured initial wallet balance, and persists the user in `user_db`.
3. User Service publishes `user.registered` to Kafka with `userId`, `email`, `firstName`, `lastName`, and `walletBalance`.
4. User Service creates access and refresh JWTs and returns an authentication response.
5. Notification Service consumes `user.registered` and logs a welcome notification. It does not send an email.

**Login**

1. Client sends credentials to `POST /api/v1/users/login`.
2. User Service reads the user by email and compares the submitted password with the stored BCrypt hash.
3. On success, it creates and returns JWTs and user information. Login does not publish an event.

### B. Market-price simulation and streaming

1. Market Data Service seeds the stock catalog in `market_db` if the table is empty.
2. At startup, it loads active stocks into a process-local concurrent map, initializing price/high/low/open from each stock's initial price.
3. Every configured interval (currently `2000 ms`), it changes each in-memory price by a random amount in approximately the `-5%` to `+5%` range, prevents prices below `1`, and updates change/high/low/timestamp fields.
4. For each updated symbol, it writes a `StockPrice` value to Redis using key prefix `stock:price:`, broadcasts the price to the symbol's STOMP topic, and publishes a `stock.price.updated` Kafka event keyed by symbol.
5. REST reads for all prices use the in-memory map. A single-symbol REST lookup checks Redis first, falling back to the in-memory map.

The `stock.price.updated` event currently has `symbol`, `price`, and `timestamp`. No consumer for this topic is present in the tracked services. Redis is a cache, not the source of the stock catalog or of the process's in-memory price simulation.

### C. Buy or sell order

1. Client submits an order to `POST /api/v1/orders/`; the gateway validates the JWT and adds `X-User-Id`.
2. Order Controller overwrites any `userId` in the request body with that gateway header.
3. Order Service synchronously calls Market Data Service through Feign for the symbol's current price, calculates `totalAmount = price × quantity`, and persists a `PENDING` order in `order_db`.
4. For a `BUY`, Order Service calls User Service's `funds/remove` endpoint. For a `SELL`, it calls `funds/credit`.
5. If the wallet call succeeds, it marks the order `EXECUTED`, sets `executedAt`, and publishes `order.executed`. Otherwise, it marks the order `FAILED`, records the failure reason, and publishes `order.failed`.
6. The final order state is saved in `order_db`. The controller returns the Order object; handled wallet failures are represented as a `FAILED` order and are not rethrown by `createOrder`.
7. Portfolio Service and Notification Service consume `order.executed` independently. Notification Service also consumes `order.failed`.

This is not a single atomic transaction across the order database, user database, and Kafka. The order is initially persisted before the wallet operation; event delivery and portfolio updates are asynchronous. There is no outbox or distributed transaction implementation in the tracked code.

### D. Portfolio query and projection

1. Client calls `/api/v1/portfolio/me`; gateway authentication supplies `X-User-Id`.
2. Portfolio Service loads that user's holdings from `portfolio_db`.
3. For each holding, it makes a synchronous Feign request to Market Data Service to get a current price.
4. It calculates holding value, P&L, and P&L percentage, then returns aggregate totals.
5. Holding records are populated asynchronously by Portfolio Service's `order.executed` consumer, not synchronously as part of the order response.

If a current-price lookup throws while processing a holding, the current implementation logs the error and omits that holding from the returned calculations. An empty portfolio is returned as zero totals and an empty holdings list.

## 6. Kafka topics and event relationships

| Topic | Producer | Consumers | Current message fields / purpose |
|---|---|---|---|
| `user.registered` | User Service | Notification Service | `userId`, `email`, `firstName`, `lastName`, `walletBalance`; welcome notification logging |
| `order.executed` | Order Service | Portfolio Service; Notification Service | `orderId`, `userId`, `stockSymbol`, `type`, `quantity`, `price`, `totalAmount`, `status`; portfolio projection and executed-order notification |
| `order.failed` | Order Service | Notification Service | Same order details plus `failureReason`; failed-order notification |
| `stock.price.updated` | Market Data Service | No consumer found | Key is the symbol; payload has `symbol`, `price`, `timestamp` |

Portfolio and Notification consumers use distinct configured consumer-group IDs, so each service independently receives its subscribed events. Kafka is configured as a single-node KRaft broker in Docker Compose with automatic topic creation enabled. The Compose comments identify this as a development setup, not a highly available production cluster.

### Event contract discrepancy

Order Service publishes the field `stockSymbol`. Notification Service reads `symbol` from both order event payloads. As implemented, the notification text's symbol value will therefore be missing/null unless the event contract or consumer is corrected. The Portfolio Service reads `stockSymbol`, which matches the producer.

## 7. Data ownership

The services connect to one MySQL server but configure separate logical schemas:

| Logical database | Owning service | Main persisted entity |
|---|---|---|
| `user_db` | User Service | `users`: UUID, email, password hash, names, wallet balance, status, creation time |
| `market_db` | Market Data Service | `stocks`: symbol, company, initial price, exchange, currency, active flag |
| `order_db` | Order Service | `orders`: user ID, symbol, type, status, quantity, execution price, total, failure reason, timestamps |
| `portfolio_db` | Portfolio Service | `holdings`: user ID, symbol, quantity, average buy price, total invested, update time |

There are no cross-database foreign-key relationships in the shown entities. User and stock references in orders/holdings are stored as IDs/symbol strings.

Market prices have three distinct representations:

- **MySQL catalog:** stock metadata and initial prices.
- **Market Data Service process memory:** active current price map and source for the all-prices REST endpoint.
- **Redis:** serialized per-symbol `StockPrice` snapshots written on scheduled updates and preferred by the single-symbol lookup.

The order-event-based holdings store is a projection of executed orders. On buys it increases quantity and recalculates average buy price and total invested. On sells it reduces quantity and removes a holding when quantity reaches zero.

## 8. Runtime and deployment topology

`docker-compose.yml` starts only infrastructure:

- MySQL 8 with a named persistent volume.
- Redis 7.
- A single Kafka KRaft broker with a named persistent volume.
- A shared Docker bridge network.

The Spring services are not declared as Compose services. Their application configuration points to `localhost` for MySQL, Kafka, Redis, and inter-service URLs, which is consistent with running those apps on the host while the infrastructure containers publish host ports. If applications are moved into containers, these addresses need to be changed to reachable Compose service names and ports.

### Configuration mismatch to resolve before treating Compose as runnable app topology

The Compose MySQL initialization creates a database/user using one set of development defaults, while the Spring service configurations use different database credentials and connect to four separate schema names (`user_db`, `market_db`, `order_db`, `portfolio_db`). The MySQL server may not accept the configured application connections as-is, and Compose's initial database name does not provision all four schemas. This is a configuration/deployment gap; draw the intended separate logical schemas, but label the current Compose provisioning separately.

Kafka advertises `localhost:9092` for host-run clients and `kafka:29092` for clients on the Compose network. Redis and MySQL are also published on host ports. All Compose services are development-oriented; the Kafka broker is single-node and plaintext, and no application containers, external price provider, or production secrets-management component are configured.

The service application configs expose actuator `health` and `info` endpoints. No centralized monitoring, tracing, or log aggregation service is defined in Compose.

## 9. Diagram-building checklist

For a readable architecture diagram, consider drawing these layers:

1. **Clients:** REST client and a separate STOMP/WebSocket client connection.
2. **Edge:** API Gateway, with a JWT validation boundary on protected HTTP routes. Show registration/login and WebSocket routes without the configured JWT filter.
3. **Application services:** User, Market Data, Order, Portfolio, and Notification. Label ports and indicate that Notification has no configured gateway HTTP route.
4. **Synchronous links:** Gateway-to-service HTTP routing; Order-to-Market price lookup; Order-to-User wallet call; Portfolio-to-Market valuation lookup.
5. **Messaging:** Kafka in the center with separate topic arrows:
   - User Service → `user.registered` → Notification Service.
   - Order Service → `order.executed` → Portfolio Service and Notification Service.
   - Order Service → `order.failed` → Notification Service.
   - Market Data Service → `stock.price.updated` (no current consumer).
6. **Persistence/infrastructure:** One MySQL server containing four logical service databases; Redis connected only to Market Data; Kafka with persistent volume in the development Compose topology.
7. **Market streaming:** Market Data → STOMP `/topic/prices/{symbol}` → clients, via the gateway's `/ws/**` WebSocket route.
8. **Implementation status callouts:** Notification delivery is log-only; prices are simulated; no stock-price event consumer exists; portfolio updates are eventually consistent.

Use solid arrows for synchronous HTTP/data access, dashed arrows for Kafka events, and a distinct bidirectional or client-directed line for the WebSocket session. Add a note that the runtime addresses and MySQL credentials/schemas need alignment for a fully Compose-based deployment.

## 10. Source map

- Gateway routes and ports: [`api-gateway/src/main/resources/application.yaml`](./api-gateway/src/main/resources/application.yaml)
- Gateway JWT forwarding: [`api-gateway/src/main/java/com/springtrade/apigateway/filter/JwtAuthFilter.java`](./api-gateway/src/main/java/com/springtrade/apigateway/filter/JwtAuthFilter.java)
- User API and business logic: [`user-service/src/main/java/com/springtrade/userservice/controller/UserController.java`](./user-service/src/main/java/com/springtrade/userservice/controller/UserController.java), [`user-service/src/main/java/com/springtrade/userservice/service/UserService.java`](./user-service/src/main/java/com/springtrade/userservice/service/UserService.java)
- Market catalog, cache, price simulation, and broadcasts: [`market-data-service/src/main/java/com/springtrade/marketdataservice/service/MarketDataService.java`](./market-data-service/src/main/java/com/springtrade/marketdataservice/service/MarketDataService.java), [`market-data-service/src/main/java/com/springtrade/marketdataservice/config/WebSocketConfig.java`](./market-data-service/src/main/java/com/springtrade/marketdataservice/config/WebSocketConfig.java)
- Order REST and orchestration: [`order-service/src/main/java/com/springtrade/orderservice/controller/OrderController.java`](./order-service/src/main/java/com/springtrade/orderservice/controller/OrderController.java), [`order-service/src/main/java/com/springtrade/orderservice/service/OrderService.java`](./order-service/src/main/java/com/springtrade/orderservice/service/OrderService.java)
- Portfolio query and Kafka projection: [`portfolio-service/src/main/java/com/springtrade/portfolioservice/service/PortfolioService.java`](./portfolio-service/src/main/java/com/springtrade/portfolioservice/service/PortfolioService.java), [`portfolio-service/src/main/java/com/springtrade/portfolioservice/service/PortfolioEventConsumer.java`](./portfolio-service/src/main/java/com/springtrade/portfolioservice/service/PortfolioEventConsumer.java)
- Notification event consumers: [`notification-service/src/main/java/com/springtrade/notificationservice/service/NotificationService.java`](./notification-service/src/main/java/com/springtrade/notificationservice/service/NotificationService.java)
- Infrastructure definitions: [`docker-compose.yml`](./docker-compose.yml)

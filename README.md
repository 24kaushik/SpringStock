# SpringStock

SpringStock is a stock-trading backend built as a set of Spring Boot services. An API Gateway provides the client-facing entry point. Services communicate over synchronous HTTP where a request needs an immediate result and use Kafka for order, registration, and market-price events.

The market-data service currently simulates prices from a seeded stock catalog; it is not connected to an external exchange or market-data provider. There is no frontend in this repository.

For detailed service relationships, data ownership, event contracts, and end-to-end flows, see the [Architecture Guide](./arch.md).

## Services

| Service | Port | Responsibility |
|---|---:|---|
| API Gateway | 8080 | Routes HTTP and WebSocket traffic; validates JWTs on configured protected routes |
| User Service | 8081 | Registration, login, profiles, wallet balances, and JWT issuance |
| Market Data Service | 8082 | Stock catalog, simulated prices, REST lookups, and STOMP price streaming |
| Order Service | 8083 | Places orders, gets prices, updates wallets, and publishes order outcomes |
| Portfolio Service | 8084 | Serves portfolio/P&L queries and projects executed orders into holdings |
| Notification Service | 8085 | Consumes Kafka events and logs notification text; external delivery is not implemented |

Infrastructure is provided by Docker Compose: MySQL, Redis, and a single-node Kafka broker. The Spring services are run separately and are not Compose containers.

## Architecture at a glance

```mermaid
flowchart LR
    Client[Client] --> Gateway[API Gateway :8080]
    Gateway -->|HTTP routes| User[User Service :8081]
    Gateway -->|HTTP routes| Market[Market Data :8082]
    Gateway -->|HTTP routes| Order[Order Service :8083]
    Gateway -->|HTTP routes| Portfolio[Portfolio Service :8084]
    Gateway <-->|WebSocket proxy| Market

    Order -->|price lookup| Market
    Order -->|wallet debit / credit| User
    Portfolio -->|current price lookup| Market

    User -->|user.registered| Kafka[(Kafka)]
    Order -->|order.executed / order.failed| Kafka
    Market -->|stock.price.updated| Kafka
    Kafka --> Portfolio
    Kafka --> Notify[Notification Service :8085]

    User --> MySQL[(MySQL)]
    Market --> MySQL
    Order --> MySQL
    Portfolio --> MySQL
    Market --> Redis[(Redis)]
```

Kafka consumers update portfolio holdings and log notifications asynchronously. Portfolio queries retrieve current prices from the Market Data Service over HTTP. The market-data service streams prices over STOMP topics through the gateway's WebSocket proxy.

## Requirements

- Java 25 (as configured by the Maven projects)
- Docker with Docker Compose

## Local development

### 1. Start infrastructure

From the repository root:

```bash
docker compose up -d mysql redis kafka
```

### 2. Align MySQL settings

The Compose MySQL initialization defaults do not match the database credentials configured in the Spring services. The services also use separate logical databases: `user_db`, `market_db`, `order_db`, and `portfolio_db`. Before starting the services, align the credentials in the service `application.yaml` files with the MySQL instance, or change the Compose configuration to match the application settings. Ensure the configured database user can create/access all four schemas.

Service configuration files:

- `user-service/src/main/resources/application.yaml`
- `market-data-service/src/main/resources/application.yaml`
- `order-service/src/main/resources/application.yaml`
- `portfolio-service/src/main/resources/application.yaml`

Do not use the development credentials or JWT secrets in production.

### 3. Run the services

Open a terminal for each service and run:

```bash
cd user-service && ./mvnw spring-boot:run
cd market-data-service && ./mvnw spring-boot:run
cd order-service && ./mvnw spring-boot:run
cd portfolio-service && ./mvnw spring-boot:run
cd notification-service && ./mvnw spring-boot:run
cd api-gateway && ./mvnw spring-boot:run
```

The service URLs and Kafka/Redis/MySQL addresses are configured for host-run applications (using `localhost`). If you containerize the applications, update those addresses to use reachable container/network hostnames.

### Build and test a service

Run Maven from the relevant service directory:

```bash
./mvnw test
```

The existing Java test classes are Spring application context-load smoke tests.

## API overview

Use the gateway at `http://localhost:8080`:

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/v1/users/register` | Register a user |
| `POST` | `/api/v1/users/login` | Authenticate and receive JWTs |
| `GET` | `/api/v1/users/me` | Get the authenticated user's profile |
| `GET` | `/api/v1/market/stocks` | Get current simulated prices |
| `GET` | `/api/v1/market/stocks/list` | Get active stock catalog |
| `GET` | `/api/v1/market/stocks/{symbol}` | Get a price by symbol |
| `POST` | `/api/v1/orders/` | Place an order |
| `GET` | `/api/v1/orders/orders` | List the authenticated user's orders |
| `GET` | `/api/v1/orders/orders/{orderId}` | Get an order |
| `GET` | `/api/v1/portfolio/me` | Get the authenticated user's portfolio |

Protected HTTP routes expect `Authorization: Bearer <access-token>`. The gateway validates the token and forwards the user's ID in `X-User-Id`. Registration and login are configured as unfiltered gateway routes. The WebSocket endpoint is `/ws`; clients subscribe to `/topic/prices/{symbol}` for live price updates.

The Order Service also exposes wallet-related User Service endpoints internally. Notification Service has no configured API Gateway route.

## Kafka topics

| Topic | Producer | Consumer(s) |
|---|---|---|
| `user.registered` | User Service | Notification Service |
| `order.executed` | Order Service | Portfolio Service, Notification Service |
| `order.failed` | Order Service | Notification Service |
| `stock.price.updated` | Market Data Service | No consumer currently implemented |

## Current implementation notes

- Prices are simulated and held in the Market Data Service's in-memory map; Redis caches individual price snapshots.
- Order execution spans separate database writes and Kafka events; it is not implemented as one distributed transaction.
- Portfolio holdings update asynchronously from `order.executed` events.
- Notification messages are written to logs only. There is no email or push integration.
- The order event producer sends `stockSymbol`, while Notification Service currently reads `symbol`; notification text may therefore omit the stock symbol.
- See [arch.md](./arch.md) for additional behavior and deployment caveats.

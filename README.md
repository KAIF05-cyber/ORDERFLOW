# OrderFlow

OrderFlow is a Java 17 / Spring Boot 3 product catalog backed by MySQL and Redis. Product reads use a cache-aside flow with a 300-second TTL. Product detail entries use `product:{id}`; paginated catalog results use `products:list:page={page}:size={size}`. Successful create/update/delete operations invalidate affected cache entries.

## Requirements

- Java 17+
- Maven 3.8+
- MySQL 8 and Redis 6 or later

## Configure and run

1. Create a MySQL account/database, and start MySQL and Redis.
2. Copy `.env.example` to `.env` and set connection credentials, a private JWT secret of at least 32 bytes, and admin credentials. Spring Boot does not load `.env` automatically, so export these variables in your shell or use your IDE's environment-variable run configuration.
3. Start the app with `mvn spring-boot:run` (or package with `mvn clean package` and run the jar).

The default local datasource points at `orderflow` on localhost and the default Redis host is localhost. Hibernate creates/updates the schema; no sample products are inserted.

## Authentication

Get a JWT using the configured admin credentials:

```http
POST /api/auth/login
Content-Type: application/json

{"username":"admin","password":"your-configured-password"}
```

Send `Authorization: Bearer <accessToken>` on product requests. The token is an admin token; product creation additionally enforces the `ADMIN` role. This starter provides a single environment-configured admin account.

## Product endpoints

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/products` | Create (admin only) |
| GET | `/api/products?page=0&size=20` | Paginated catalog (size 1–100) |
| GET | `/api/products/{id}` | Product detail |
| PUT | `/api/products/{id}` | Replace product fields; include the current `version` |
| DELETE | `/api/products/{id}` | Delete |

Example create body:

```json
{"name":"Desk lamp","description":"Adjustable LED lamp","price":39.95,"stockQuantity":12}
```

Update uses the same fields plus the version returned by GET:

```json
{"name":"Desk lamp","description":"Adjustable LED lamp","price":34.95,"stockQuantity":12,"version":0}
```

The API returns `409 Conflict` for stale versions. Redis detail keys are `product:{id}` and list pages are keyed by page and size. After a create/update/delete, every list-page key is evicted; update/delete also evict the affected detail key. GET responses include `X-Cache: MISS` on the database load and `X-Cache: HIT` when served from Redis. Inspect Redis with `GET product:{id}` or `KEYS products:list:*` to observe populated cache entries.

## Place an order

`POST /api/orders` accepts an `items` array. Send the JWT bearer token and a UUID `Idempotency-Key` for every order attempt. The header is required; requests without it or with a non-UUID value return `400 Bad Request`. Keys are scoped to the authenticated user and retained for 24 hours. Repeating a key with the same request returns the saved response and status without creating another order or decrementing stock; reusing it with a different request returns `409 Conflict`.

```http
POST /api/orders
Authorization: Bearer <accessToken>
Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000
Content-Type: application/json

{"items":[{"productId":1,"quantity":2},{"productId":4,"quantity":1}]}
```

The order and its lines are written in one database transaction. Product rows are locked in ID order, stock is checked before any decrement, and insufficient stock returns `409 Conflict`; an unknown product returns `404 Not Found`. Failed orders leave all stock unchanged. Prices and the total are taken from the locked product rows. Successful orders evict affected product and catalog cache entries after commit.

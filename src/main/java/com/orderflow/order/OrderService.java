package com.orderflow.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderflow.product.Product;
import com.orderflow.product.ProductRepository;
import com.orderflow.product.ProductService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);
    private static final long IDEMPOTENCY_LOCK_LEASE_MILLIS = 60_000;
    private static final long IDEMPOTENCY_LOCK_WAIT_MILLIS = 60_000;
    private static final long LOCK_LEASE_MILLIS = 10_000;
    private static final long LOCK_WAIT_MILLIS = 10_000;
    private static final DefaultRedisScript<Long> RELEASE_LOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end", Long.class);
    private final ProductRepository products;
    private final OrderRepository orders;
    private final IdempotencyKeyRepository idempotencyKeys;
    private final ProductService productService;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;

    public OrderService(ProductRepository products, OrderRepository orders, IdempotencyKeyRepository idempotencyKeys,
                        ProductService productService, StringRedisTemplate redis, ObjectMapper mapper,
                        org.springframework.transaction.PlatformTransactionManager txManager) {
        this.products = products; this.orders = orders; this.idempotencyKeys = idempotencyKeys;
        this.productService = productService; this.redis = redis; this.mapper = mapper;
        this.transactions = new TransactionTemplate(txManager);
    }

    public ResponseEntity<OrderResponse> placeOrder(String userId, String requestedKey, PlaceOrderRequest request) {
        String idempotencyKey = validateIdempotencyKey(requestedKey);
        String requestHash = hashRequest(request);
        StoredResult previous = findStoredResult(userId, idempotencyKey, requestHash);
        if (previous != null) return response(previous);

        String lockOwner = acquireIdempotencyLock(idempotencyKey);
        try {
            previous = findStoredResult(userId, idempotencyKey, requestHash);
            if (previous != null) return response(previous);

            Map<Long, Integer> quantities = new LinkedHashMap<>();
            for (var line : request.items()) quantities.merge(line.productId(), line.quantity(), Math::addExact);
            List<Long> ids = new ArrayList<>(quantities.keySet());
            Collections.sort(ids);
            Map<Long, String> owners = acquireLocks(ids);
            try {
                for (int attempt = 1; ; attempt++) {
                    try {
                        StoredResult result = transactions.execute(status ->
                                placeOrderTransaction(userId, idempotencyKey, requestHash, request, quantities));
                        if (result == null) throw new IllegalStateException("Order transaction returned no result");
                        cacheResult(userId, idempotencyKey, result);
                        return response(result);
                    } catch (OptimisticLockingFailureException ex) {
                        if (attempt >= MAX_ATTEMPTS)
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "Product changed after 3 attempts; retry the order", ex);
                    } catch (DataIntegrityViolationException ex) {
                        StoredResult concurrent = findStoredResult(userId, idempotencyKey, requestHash);
                        if (concurrent != null) return response(concurrent);
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key is already in use", ex);
                    }
                }
            } finally {
                ids.forEach(id -> redis.execute(RELEASE_LOCK, List.of(lockKey(id)), owners.get(id)));
            }
        } finally {
            redis.execute(RELEASE_LOCK, List.of(idempotencyLockKey(idempotencyKey)), lockOwner);
        }
    }

    private StoredResult placeOrderTransaction(String userId, String idempotencyKey, String requestHash,
                                               PlaceOrderRequest request, Map<Long, Integer> quantities) {
        var existing = idempotencyKeys.findById(idempotencyKey);
        if (existing.isPresent()) return storedResult(existing.get(), userId, requestHash);

        Map<Long, Product> lockedProducts = new LinkedHashMap<>();
        for (Long productId : new TreeSet<>(quantities.keySet())) {
            Product product = products.findById(productId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Product " + productId + " not found"));
            lockedProducts.put(productId, product);
        }
        quantities.forEach((id, quantity) -> {
            if (lockedProducts.get(id).getStockQuantity() < quantity) throw new InsufficientStockException(id);
        });
        Order order = new Order(userId, idempotencyKey);
        BigDecimal total = BigDecimal.ZERO;
        for (var line : request.items()) {
            Product product = lockedProducts.get(line.productId());
            total = total.add(product.getPrice().multiply(BigDecimal.valueOf(line.quantity())));
            order.addItem(new OrderItem(product.getId(), line.quantity(), product.getPrice()));
        }
        quantities.forEach((id, quantity) -> lockedProducts.get(id).decreaseStock(quantity));
        order.setTotalAmount(total);
        Order saved = orders.saveAndFlush(order);
        OrderResponse response = OrderResponse.from(saved);
        Instant createdAt = Instant.now();
        Instant expiresAt = createdAt.plus(IDEMPOTENCY_TTL);
        StoredResult result = new StoredResult(requestHash, serialize(response), HttpStatus.CREATED.value(), expiresAt);
        idempotencyKeys.saveAndFlush(new IdempotencyKey(idempotencyKey, userId, requestHash,
                result.responseBody(), result.statusCode(), createdAt, expiresAt));
        Set<Long> changedIds = new LinkedHashSet<>(quantities.keySet());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { changedIds.forEach(productService::evictProductAndLists); }
        });
        return result;
    }

    private StoredResult findStoredResult(String userId, String key, String requestHash) {
        String redisKey = resultKey(userId, key);
        String cached = redis.opsForValue().get(redisKey);
        if (cached != null) {
            CachedResult result = deserialize(cached, CachedResult.class);
            ensureRequestMatches(result.requestHash(), requestHash);
            return new StoredResult(result.requestHash(), result.responseBody(), result.statusCode(), Instant.now().plus(IDEMPOTENCY_TTL));
        }

        Optional<IdempotencyKey> stored = idempotencyKeys.findById(key);
        if (stored.isEmpty()) return null;
        IdempotencyKey record = stored.get();
        if (!record.getExpiresAt().isAfter(Instant.now())) {
            idempotencyKeys.delete(record);
            return null;
        }
        StoredResult result = storedResult(record, userId, requestHash);
        cacheResult(userId, key, result);
        return result;
    }

    private StoredResult storedResult(IdempotencyKey record, String userId, String requestHash) {
        if (!record.getUserId().equals(userId))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key is already in use");
        ensureRequestMatches(record.getRequestHash(), requestHash);
        return new StoredResult(record.getRequestHash(), record.getResponseBody(), record.getStatusCode(), record.getExpiresAt());
    }

    private void ensureRequestMatches(String savedHash, String requestHash) {
        if (!savedHash.equals(requestHash))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key was already used with a different request");
    }

    private void cacheResult(String userId, String key, StoredResult result) {
        Duration remaining = Duration.between(Instant.now(), result.expiresAt());
        if (remaining.isNegative() || remaining.isZero()) return;
        CachedResult cached = new CachedResult(result.requestHash(), result.responseBody(), result.statusCode());
        redis.opsForValue().set(resultKey(userId, key), serialize(cached), remaining);
    }

    private ResponseEntity<OrderResponse> response(StoredResult result) {
        return ResponseEntity.status(result.statusCode()).body(deserialize(result.responseBody(), OrderResponse.class));
    }

    private String validateIdempotencyKey(String requestedKey) {
        try {
            UUID parsed = UUID.fromString(requestedKey);
            if (!parsed.toString().equalsIgnoreCase(requestedKey))
                throw new IllegalArgumentException("Idempotency-Key must be a UUID");
            return parsed.toString();
        } catch (NullPointerException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Idempotency-Key must be a UUID", ex);
        }
    }

    private String hashRequest(PlaceOrderRequest request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(request)));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Could not hash order request", ex);
        }
    }

    private String serialize(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Could not serialize idempotency response", ex); }
    }

    private <T> T deserialize(String value, Class<T> type) {
        try { return mapper.readValue(value, type); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Could not deserialize idempotency response", ex); }
    }

    private String acquireIdempotencyLock(String key) {
        String owner = UUID.randomUUID().toString();
        String redisKey = idempotencyLockKey(key);
        long deadline = System.nanoTime() + Duration.ofMillis(IDEMPOTENCY_LOCK_WAIT_MILLIS).toNanos();
        while (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(redisKey, owner,
                Duration.ofMillis(IDEMPOTENCY_LOCK_LEASE_MILLIS)))) {
            if (System.nanoTime() >= deadline)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Timed out waiting for idempotency key lock");
            try { Thread.sleep(10); }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Interrupted waiting for idempotency key lock", ex);
            }
        }
        return owner;
    }

    private String resultKey(String userId, String key) { return "order:idempotency:" + userId + ":" + key; }
    private String idempotencyLockKey(String key) { return "order:idempotency:lock:" + key; }

    private Map<Long, String> acquireLocks(List<Long> ids) {
        Map<Long, String> owners = new LinkedHashMap<>();
        long deadline = System.nanoTime() + Duration.ofMillis(LOCK_WAIT_MILLIS).toNanos();
        try {
            for (Long id : ids) {
                String owner = UUID.randomUUID().toString();
                while (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lockKey(id), owner, Duration.ofMillis(LOCK_LEASE_MILLIS)))) {
                    if (System.nanoTime() >= deadline)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Timed out waiting for product lock");
                    try { Thread.sleep(10); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new ResponseStatusException(HttpStatus.CONFLICT, "Interrupted waiting for product lock", ex); }
                }
                owners.put(id, owner);
            }
            return owners;
        } catch (RuntimeException ex) {
            owners.forEach((id, owner) -> redis.execute(RELEASE_LOCK, List.of(lockKey(id)), owner));
            throw ex;
        }
    }

    private String lockKey(Long id) { return "product:lock:" + id; }

    private record StoredResult(String requestHash, String responseBody, int statusCode, Instant expiresAt) {}
    private record CachedResult(String requestHash, String responseBody, int statusCode) {}
}

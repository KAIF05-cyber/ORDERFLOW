package com.orderflow.order;

import com.orderflow.product.Product;
import com.orderflow.product.ProductRepository;
import com.orderflow.product.ProductService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

@Service
public class OrderService {
    private static final int MAX_ATTEMPTS = 3;
    private static final long LOCK_LEASE_MILLIS = 10_000;
    private static final long LOCK_WAIT_MILLIS = 10_000;
    private static final DefaultRedisScript<Long> RELEASE_LOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end", Long.class);
    private final ProductRepository products;
    private final OrderRepository orders;
    private final ProductService productService;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transactions;

    public OrderService(ProductRepository products, OrderRepository orders, ProductService productService,
                        StringRedisTemplate redis, org.springframework.transaction.PlatformTransactionManager txManager) {
        this.products = products; this.orders = orders; this.productService = productService;
        this.redis = redis; this.transactions = new TransactionTemplate(txManager);
    }

    public OrderResponse placeOrder(String userId, String requestedKey, PlaceOrderRequest request) {
        String idempotencyKey = requestedKey == null || requestedKey.isBlank()
                ? UUID.randomUUID().toString() : requestedKey.trim();
        if (idempotencyKey.length() > 120) throw new IllegalArgumentException("Idempotency-Key must be at most 120 characters");
        Map<Long, Integer> quantities = new LinkedHashMap<>();
        for (var line : request.items()) quantities.merge(line.productId(), line.quantity(), Math::addExact);
        List<Long> ids = new ArrayList<>(quantities.keySet());
        Collections.sort(ids);
        Map<Long, String> owners = acquireLocks(ids);
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    return transactions.execute(status -> placeOrderTransaction(userId, idempotencyKey, request, quantities));
                } catch (OptimisticLockingFailureException ex) {
                    if (attempt >= MAX_ATTEMPTS)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Product changed after 3 attempts; retry the order", ex);
                }
            }
        } finally {
            ids.forEach(id -> redis.execute(RELEASE_LOCK, List.of(lockKey(id)), owners.get(id)));
        }
    }

    private OrderResponse placeOrderTransaction(String userId, String idempotencyKey, PlaceOrderRequest request,
                                                Map<Long, Integer> quantities) {
        var previous = orders.findByIdempotencyKey(idempotencyKey);
        if (previous.isPresent()) {
            if (!previous.get().getUserId().equals(userId))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key is already in use");
            return OrderResponse.from(previous.get());
        }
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
        Order saved;
        try { saved = orders.saveAndFlush(order); }
        catch (DataIntegrityViolationException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key is already in use", ex);
        }
        Set<Long> changedIds = new LinkedHashSet<>(quantities.keySet());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { changedIds.forEach(productService::evictProductAndLists); }
        });
        return OrderResponse.from(saved);
    }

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
}

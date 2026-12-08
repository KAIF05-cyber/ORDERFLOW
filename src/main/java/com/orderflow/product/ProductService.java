package com.orderflow.product;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

@Service
public class ProductService {
    private static final Duration TTL = Duration.ofSeconds(300);
    private final ProductRepository repository;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public ProductService(ProductRepository repository, StringRedisTemplate redis, ObjectMapper mapper) {
        this.repository = repository; this.redis = redis; this.mapper = mapper;
    }

    public ProductResponse create(CreateProductRequest request) {
        ProductResponse created = ProductResponse.from(repository.saveAndFlush(new Product(request.name(), request.description(), request.price(), request.stockQuantity())));
        evictLists();
        return created;
    }

    public Cached<ProductPageResponse> list(int page, int size) {
        String key = "products:list:page=" + page + ":size=" + size;
        return cached(key, ProductPageResponse.class, () -> {
            Page<Product> result = repository.findAll(PageRequest.of(page, size, Sort.by("id").ascending()));
            List<ProductResponse> items = result.getContent().stream().map(ProductResponse::from).toList();
            return new ProductPageResponse(items, result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
        });
    }

    public Cached<ProductResponse> get(Long id) {
        return cached("product:" + id, ProductResponse.class, () -> ProductResponse.from(find(id)));
    }

    public ProductResponse update(Long id, ProductRequest request) {
        Product product = find(id);
        if (!product.getVersion().equals(request.version()))
            throw new ObjectOptimisticLockingFailureException(Product.class, id);
        product.update(request.name(), request.description(), request.price(), request.stockQuantity());
        ProductResponse updated = ProductResponse.from(repository.saveAndFlush(product));
        evict(id);
        return updated;
    }

    public void delete(Long id) {
        Product product = find(id);
        repository.delete(product);
        evict(id);
    }

    private Product find(Long id) {
        return repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Product not found"));
    }

    public void evictProductAndLists(Long id) {
        redis.delete("product:" + id);
        evictLists();
    }

    private void evict(Long id) { evictProductAndLists(id); }

    private void evictLists() {
        var keys = redis.keys("products:list:*");
        if (keys != null && !keys.isEmpty()) redis.delete(keys);
    }

    private <T> Cached<T> cached(String key, Class<T> type, Supplier<T> loader) {
        ValueOperations<String, String> values = redis.opsForValue();
        String json = values.get(key);
        if (json != null) {
            try { return new Cached<>(mapper.readValue(json, type), true); }
            catch (JsonProcessingException ignored) { redis.delete(key); }
        }
        T result = loader.get();
        try { values.set(key, mapper.writeValueAsString(result), TTL); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Could not serialize product cache", e); }
        return new Cached<>(result, false);
    }

    public record Cached<T>(T value, boolean hit) {}
}

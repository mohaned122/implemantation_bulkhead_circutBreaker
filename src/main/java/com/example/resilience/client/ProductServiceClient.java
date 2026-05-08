package com.example.resilience.client;

import com.example.resilience.dto.ProductResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * Declarative Feign HTTP client that calls the downstream Product Service.
 *
 * Design notes
 * ─────────────
 * • The `name` attribute is used as the logical service name for load balancing
 *   (Spring Cloud LoadBalancer). Without a load balancer on the classpath,
 *   `url` is the fallback address (set via application.yml).
 *
 * • Fault tolerance is applied in ProductService, NOT here.  That separation is
 *   intentional: the @CircuitBreaker / @Bulkhead annotations live on the service
 *   layer so they protect ALL callers of that service, not just HTTP calls.
 *
 * • In production you would also configure a FeignClient-level timeout via:
 *     feign.client.config.product-service.connect-timeout: 2000
 *     feign.client.config.product-service.read-timeout: 5000
 */
@FeignClient(
        name = "product-service",
        url  = "${clients.product-service.url:http://localhost:9090}"
)
public interface ProductServiceClient {

    @GetMapping("/api/products/{id}")
    ProductResponse getProduct(@PathVariable("id") Long id);

    @GetMapping("/api/products")
    java.util.List<ProductResponse> getAllProducts();
}

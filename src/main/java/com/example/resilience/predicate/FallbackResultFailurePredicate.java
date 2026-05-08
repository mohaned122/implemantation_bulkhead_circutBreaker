package com.example.resilience.predicate;

import com.example.resilience.dto.ProductResponse;

import java.util.List;
import java.util.function.Predicate;

/**
 * Counts degraded fallback results as failures for CircuitBreaker metrics.
 */
public class FallbackResultFailurePredicate implements Predicate<Object> {

    @Override
    public boolean test(Object result) {
        if (result instanceof ProductResponse response) {
            return response.fromCache();
        }

        if (result instanceof List<?> list) {
            return list.stream()
                    .filter(ProductResponse.class::isInstance)
                    .map(ProductResponse.class::cast)
                    .anyMatch(ProductResponse::fromCache);
        }

        return false;
    }
}

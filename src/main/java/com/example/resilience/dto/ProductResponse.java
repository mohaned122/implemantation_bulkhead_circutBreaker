package com.example.resilience.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;

import java.time.Instant;

/**
 * Represents a product fetched from the downstream Product Service.
 */
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ProductResponse(
        Long id,
        String name,
        String category,
        Double price,
        boolean fromCache,       // true when response is a fallback/cached value
        String degradedReason    // non-null only when circuit is OPEN or bulkhead full
) {}

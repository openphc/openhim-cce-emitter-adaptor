package org.openphc.cce.emitter.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * Turns on Spring Framework's own {@code @Retryable} support.
 *
 * <p>{@code CollectorForwardingService} uses it to retry a Collector call that failed for a
 * passing reason (5xx, timeout), waiting longer before each new try.
 */
@Configuration
@EnableResilientMethods
public class RetryConfig {
}

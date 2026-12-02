package org.openphc.cce.emitter.integration;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Sends the tests' HTTP requests with {@link RestTestClient} and returns a {@link ResponseEntity},
 * the shape the assertions use. RestTestClient replaces TestRestTemplate, which Spring Boot 4.2
 * deprecates.
 */
final class HttpCalls {

    private HttpCalls() {
    }

    static ResponseEntity<String> get(RestTestClient client, String path) {
        return toEntity(client.get().uri(path).exchange().returnResult(String.class));
    }

    static ResponseEntity<String> post(RestTestClient client, String path, String body, HttpHeaders headers) {
        return toEntity(client.post().uri(path).headers(h -> h.addAll(headers)).body(body)
                .exchange().returnResult(String.class));
    }

    private static ResponseEntity<String> toEntity(EntityExchangeResult<String> result) {
        return new ResponseEntity<>(result.getResponseBody(), result.getResponseHeaders(), result.getStatus());
    }
}

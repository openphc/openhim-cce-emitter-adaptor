package org.openphc.cce.emitter.config;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The RestClients send and read the same JSON bytes as before the move to Jackson 3.
 *
 * <p>A plain {@code RestClient.builder()} would use Jackson 3 defaults (properties sorted
 * alphabetically). A wrongly configured converter list would send a String body as a quoted
 * JSON string. These tests check the bytes WireMock receives.
 */
class RestClientConfigTest {

    private static WireMockServer server;

    private final RestClient client = RestClientConfig
            .newBuilder(JsonMapper.builderWithJackson2Defaults().build())
            .requestFactory(new SimpleClientHttpRequestFactory())
            .baseUrl("http://localhost:" + server.port())
            .build();

    @BeforeAll
    static void start() {
        server = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        server.start();
        server.stubFor(post(anyUrl()).willReturn(okJson("{\"zeta\":1,\"alpha\":2}")));
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    /** Fields declared out of alphabetical order, as in the real request bodies. */
    public static class Body {
        public String zeta = "z";
        public String alpha = "a";
    }

    @Test
    void stringBodyIsSentAsIs() {
        client.post().uri("/string").contentType(MediaType.APPLICATION_JSON)
                .body("{\"b\":1,\"a\":2}").retrieve().toBodilessEntity();

        assertThat(server.findAll(postRequestedFor(urlEqualTo("/string"))).get(0).getBodyAsString())
                .isEqualTo("{\"b\":1,\"a\":2}");
    }

    @Test
    void objectBodyKeepsDeclaredPropertyOrder() {
        client.post().uri("/object").contentType(MediaType.APPLICATION_JSON)
                .body(new Body()).retrieve().toBodilessEntity();

        assertThat(server.findAll(postRequestedFor(urlEqualTo("/object"))).get(0).getBodyAsString())
                .isEqualTo("{\"zeta\":\"z\",\"alpha\":\"a\"}");
    }

    @Test
    void jsonResponseCanBeReadAsString() {
        String body = client.post().uri("/read").retrieve().body(String.class);

        assertThat(body).isEqualTo("{\"zeta\":1,\"alpha\":2}");
    }
}

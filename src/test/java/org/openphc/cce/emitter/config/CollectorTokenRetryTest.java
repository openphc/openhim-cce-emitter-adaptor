package org.openphc.cce.emitter.config;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.emitter.service.CollectorTokenService;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Checks what the Collector client does when the Collector rejects the token with a 401.
 */
class CollectorTokenRetryTest {

    private static final String EVENTS_PATH = "/v1/events";
    private static final String TOKEN_PATH = "/realms/cce/protocol/openid-connect/token";
    private static final String EVENT = "{\"id\":\"evt-1\"}";

    private WireMockServer server;

    @BeforeEach
    void startServer() {
        server = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        server.start();
        stubToken("Started", "old-token");
        stubToken("second", "new-token");
        server.stubFor(post(EVENTS_PATH).willReturn(aResponse().withStatus(401).withBody("Unauthorized")));
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void on401_getsNewTokenAndRetriesWithSameBody() {
        server.stubFor(post(EVENTS_PATH)
                .withHeader("Authorization", equalTo("Bearer new-token"))
                .willReturn(aResponse().withStatus(202).withBody("ok")));
        RestClient client = oauthClient();

        assertThat(send(client)).isEqualTo("ok");
        assertThat(send(client)).isEqualTo("ok");

        server.verify(1, postRequestedFor(urlEqualTo(EVENTS_PATH))
                .withHeader("Authorization", equalTo("Bearer old-token")));
        server.verify(2, postRequestedFor(urlEqualTo(EVENTS_PATH))
                .withHeader("Authorization", equalTo("Bearer new-token"))
                .withRequestBody(equalTo(EVENT)));
        server.verify(2, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @Test
    void on401Twice_stopsAfterOneRetry() {
        RestClient client = oauthClient();

        assertThatThrownBy(() -> send(client)).isInstanceOf(HttpClientErrorException.Unauthorized.class);

        server.verify(2, postRequestedFor(urlEqualTo(EVENTS_PATH)));
        server.verify(2, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @Test
    void on403_doesNotRetry() {
        server.stubFor(post(EVENTS_PATH).willReturn(aResponse().withStatus(403)));
        RestClient client = oauthClient();

        assertThatThrownBy(() -> send(client)).isInstanceOf(HttpClientErrorException.Forbidden.class);

        server.verify(1, postRequestedFor(urlEqualTo(EVENTS_PATH)));
        server.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @Test
    void on401WithStaticToken_doesNotRetry() {
        RestClient client = client(
                new CollectorProperties.AuthProperties("static-token", null, null, null, null));

        assertThatThrownBy(() -> send(client)).isInstanceOf(HttpClientErrorException.Unauthorized.class);

        server.verify(1, postRequestedFor(urlEqualTo(EVENTS_PATH)));
        server.verify(0, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    private String send(RestClient client) {
        return client.post().uri(EVENTS_PATH).body(EVENT).retrieve().body(String.class);
    }

    private RestClient oauthClient() {
        return client(new CollectorProperties.AuthProperties(
                null, server.baseUrl(), "cce", "emitter-client", "secret"));
    }

    private RestClient client(CollectorProperties.AuthProperties auth) {
        CollectorProperties properties =
                new CollectorProperties(server.baseUrl(), EVENTS_PATH, 2000, null, auth);
        return new RestClientConfig().collectorRestClient(
                properties, new CollectorTokenService(properties, JsonMapper.builder().build()));
    }

    /** Keycloak answers with old-token first, then with new-token. */
    private void stubToken(String state, String token) {
        server.stubFor(post(TOKEN_PATH)
                .inScenario("token").whenScenarioStateIs(state)
                .willReturn(okJson("{\"access_token\":\"" + token + "\",\"expires_in\":300}"))
                .willSetStateTo("second"));
    }
}

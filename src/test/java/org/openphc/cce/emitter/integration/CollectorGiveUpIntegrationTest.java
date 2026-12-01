package org.openphc.cce.emitter.integration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.emitter.service.CollectorForwardingService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What happens when the Collector call gives up, seen from outside: the HTTP answer, the number of
 * Collector calls, the metrics and the log lines.
 *
 * <p>Each test sends one real request to {@code POST /inbound}. A WireMock Collector answers. The
 * tests check:
 * <ul>
 *   <li>a 5xx is tried 3 times, then the request fails with "failed after all retries";</li>
 *   <li>a 5xx followed by a 2xx is tried twice and succeeds;</li>
 *   <li>a 4xx is tried once and is never counted as "retries used up";</li>
 *   <li>an unreadable Collector answer is tried once and answers 500.</li>
 * </ul>
 * These outcomes must not change when the retry library changes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("integration")
class CollectorGiveUpIntegrationTest {

    private static final String RETRIES_EXHAUSTED_METRIC = "cce.emitter.collector.retries";
    private static final String REJECTED_METRIC = "cce.emitter.events.rejected";
    private static final String UNPROCESSABLE_BODY = """
            {"error": {"code": "VALIDATION_ERROR", "message": "Missing required field: type"}}""";

    private static WireMockServer collectorMock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry meterRegistry;

    private final ListAppender<ILoggingEvent> forwardingLogs = new ListAppender<>();

    @BeforeAll
    static void startCollector() {
        collectorMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        collectorMock.start();
    }

    @AfterAll
    static void stopCollector() {
        collectorMock.stop();
    }

    @DynamicPropertySource
    static void collectorProperties(DynamicPropertyRegistry registry) {
        registry.add("cce.collector.url", () -> "http://localhost:" + collectorMock.port());
        registry.add("cce.collector.retry.backoff-ms", () -> "10");
        registry.add("cce.collector.retry.max-attempts", () -> "3");
    }

    @BeforeEach
    void captureLogs() {
        forwardingLogs.list.clear();
        forwardingLogs.start();
        forwardingLogger().addAppender(forwardingLogs);
    }

    @AfterEach
    void resetCollectorAndLogs() {
        forwardingLogger().detachAppender(forwardingLogs);
        collectorMock.resetAll();
    }

    @Test
    @DisplayName("5xx every time: 3 calls, 502 'failed after all retries', retries metric +1, one ERROR log with the MDC")
    void serverErrorEveryTimeGivesUpAfterThreeCalls() throws Exception {
        collectorAnswers(aResponse().withStatus(503).withBody("Service Unavailable"));
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);
        double rejectedBefore = count(REJECTED_METRIC);

        postEncounter()
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("COLLECTOR_FORWARDING_ERROR"))
                .andExpect(jsonPath("$.error.message")
                        .value("Collector forwarding failed after all retries: Collector returned 503"));

        collectorMock.verify(3, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isEqualTo(1.0);
        assertThat(count(REJECTED_METRIC) - rejectedBefore).isZero();
        assertThat(messages(Level.WARN))
                .filteredOn(message -> message.contains("Collector server error"))
                .hasSize(3)
                .allMatch(message -> message.endsWith("HTTP 503 (will retry)"));
        List<ILoggingEvent> gaveUp = events(Level.ERROR);
        assertThat(gaveUp).hasSize(1);
        assertThat(gaveUp.get(0).getFormattedMessage())
                .startsWith("All retry attempts exhausted for CloudEvent id=")
                .endsWith(" — Collector returned 503");
        assertThat(gaveUp.get(0).getMDCPropertyMap()).containsEntry("subject", "260225-0002-5501");
    }

    @Test
    @DisplayName("503 then 202: 2 calls, 202, retries metric unchanged, no ERROR log")
    void serverErrorThenSuccessStopsRetrying() throws Exception {
        collectorMock.stubFor(WireMock.post(urlEqualTo("/v1/events"))
                .inScenario("flaky").whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503).withBody("Service Unavailable"))
                .willSetStateTo("recovered"));
        collectorMock.stubFor(WireMock.post(urlEqualTo("/v1/events"))
                .inScenario("flaky").whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(202).withHeader("Content-Type", "application/json").withBody("""
                        {"data": {"eventId": "evt-1", "status": "accepted", "correlationId": "corr-1", "timestamp": "2026-02-25T08:00:00Z"}}""")));
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);

        postEncounter().andExpect(status().isAccepted());

        collectorMock.verify(2, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("4xx: 1 call, 422 COLLECTOR_CLIENT_ERROR, rejected metric +1, retries metric unchanged, two WARN logs")
    void clientErrorIsNeverRetried() throws Exception {
        collectorAnswers(aResponse().withStatus(422).withHeader("Content-Type", "application/json")
                .withBody(UNPROCESSABLE_BODY));
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);
        double rejectedBefore = count(REJECTED_METRIC);
        String expectedMessage = "Collector returned 422: " + UNPROCESSABLE_BODY;

        postEncounter()
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("COLLECTOR_CLIENT_ERROR"))
                .andExpect(jsonPath("$.error.message").value(expectedMessage));

        collectorMock.verify(1, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(REJECTED_METRIC) - rejectedBefore).isEqualTo(1.0);
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();
        assertThat(messages(Level.WARN)).satisfiesExactly(
                rejected -> assertThat(rejected).startsWith("Collector rejected CloudEvent id=").contains("HTTP 422"),
                notRetried -> assertThat(notRetried).startsWith("Non-retryable client error for CloudEvent id=")
                        .endsWith(" — " + expectedMessage));
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("unreadable 2xx answer: 1 call, 500 INTERNAL_ERROR with the real reason, retries metric unchanged")
    void unexpectedFailureIsNotRetried() throws Exception {
        collectorAnswers(aResponse().withStatus(202).withHeader("Content-Type", "application/json")
                .withBody("this is not json"));
        double retriesBefore = count(RETRIES_EXHAUSTED_METRIC);

        postEncounter()
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.error.message").value(startsWith("Unexpected error forwarding to Collector: ")));

        collectorMock.verify(1, postRequestedFor(urlEqualTo("/v1/events")));
        assertThat(count(RETRIES_EXHAUSTED_METRIC) - retriesBefore).isZero();
        assertThat(messages(Level.ERROR)).singleElement()
                .satisfies(message -> assertThat(message).startsWith("Unexpected error forwarding CloudEvent id="));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static Logger forwardingLogger() {
        return (Logger) LoggerFactory.getLogger(CollectorForwardingService.class);
    }

    private static void collectorAnswers(ResponseDefinitionBuilder answer) {
        collectorMock.stubFor(WireMock.post(urlEqualTo("/v1/events")).willReturn(answer));
    }

    private ResultActions postEncounter() throws Exception {
        return mockMvc.perform(post("/inbound")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-OpenHIM-ClientID", "ebuzima-emr-client")
                .content(Files.readString(Path.of("src/test/resources/fhir/encounter-visit.json"))));
    }

    private double count(String counterName) {
        Counter counter = meterRegistry.find(counterName).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private List<ILoggingEvent> events(Level level) {
        return forwardingLogs.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    private List<String> messages(Level level) {
        return events(level).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}

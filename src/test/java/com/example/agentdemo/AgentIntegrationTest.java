package com.example.agentdemo;

import com.example.agentdemo.agent.AgentResponse;
import com.example.agentdemo.agent.ChatRequest;
import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.config.DemoSettings.MemoryMode;
import com.example.agentdemo.mock.MockLlmServer;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.tracing.enabled=false", "demo.budget-hold-millis=0"})
class AgentIntegrationTest {

    private static final MockLlmServer MOCK = startMock();

    private static MockLlmServer startMock() {
        try {
            MockLlmServer server = new MockLlmServer(0, 5, 2000, 0, false);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void llm(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://localhost:" + MOCK.port());
    }

    @AfterAll
    static void stopMock() {
        MOCK.stop();
    }

    @Autowired TestRestTemplate http;
    @Autowired DemoSettings settings;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void reset() {
        settings.apply(DemoSettings.baselinePreset());
        settings.apply(new DemoSettings.Update(null, null, null, null, 0, 2, 10, null, null, null, null));
    }

    @Test
    void toolLoopMakesOneLlmCallPerToolPlusTheFinalAnswer() {
        long before = MOCK.requestCount();

        AgentResponse turn1 = chat("tool-loop", "hello");

        assertThat(MOCK.requestCount() - before).isEqualTo(3);
        assertThat(turn1.content()).isNotBlank();
        // user + 2 retained tool results + final assistant answer
        assertThat(turn1.historyMessages()).isEqualTo(4);
        assertThat(turn1.totalTokensConsumed()).isPositive();
    }

    @Test
    void payloadGrowsAcrossToolCallsAndTurns() {
        DistributionSummary bytes = meters.get("demo.llm.request.bytes").summary();
        double countBefore = bytes.count();

        chat("growth", "first");
        double afterTurn1 = bytes.max();
        chat("growth", "second");
        double afterTurn2 = bytes.max();

        assertThat(bytes.count() - countBefore).isEqualTo(6);
        assertThat(afterTurn1).isGreaterThan(2 * 10 * 1024);
        assertThat(afterTurn2).isGreaterThan(afterTurn1);
    }

    @Test
    void windowModeBoundsRetainedMessages() {
        settings.apply(new DemoSettings.Update(MemoryMode.WINDOW, 4, null, null, null, null, null, null, null, null, null));

        AgentResponse last = null;
        for (int i = 0; i < 4; i++) {
            last = chat("window", "turn " + i);
        }
        assertThat(last.historyMessages()).isLessThanOrEqualTo(4);
    }

    @Test
    void settingsEndpointAppliesPresetsAndRejectsBadValues() {
        ResponseEntity<DemoSettings> tuned = http.postForEntity("/api/settings/preset/tuned", null, DemoSettings.class);
        assertThat(tuned.getBody().getMemoryMode()).isEqualTo(MemoryMode.WINDOW);

        ResponseEntity<Map> bad = http.exchange("/api/settings", org.springframework.http.HttpMethod.PUT,
                new HttpEntity<>(Map.of("toolCalls", 9999)), Map.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(http.postForEntity("/api/settings/preset/nope", null, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void blankMessageIsRejected() {
        ResponseEntity<Void> response = http.postForEntity("/api/chat", new ChatRequest("s", " "), Void.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private AgentResponse chat(String session, String message) {
        ResponseEntity<AgentResponse> response =
                http.postForEntity("/api/chat", new ChatRequest(session, message), AgentResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }
}

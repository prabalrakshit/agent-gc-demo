package com.example.agentdemo.config;

import com.example.agentdemo.budget.TokenBudgetService;
import com.example.agentdemo.memory.SessionMemory;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    @Bean
    SessionMemory sessionMemory(DemoSettings settings) {
        return new SessionMemory(settings);
    }

    @Bean
    ChatClient chatClient(ChatClient.Builder builder, SessionMemory memory) {
        return builder
                .defaultSystem("You are a support agent. Use the fetchRecords tool to look things up.")
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build())
                .build();
    }

    /** Records the size of every HTTP request body sent to the LLM endpoint. */
    @Bean
    RestClientCustomizer llmRequestSizeCustomizer(MeterRegistry registry) {
        DistributionSummary bytes = DistributionSummary.builder("demo.llm.request.bytes")
                .description("Size of the HTTP request body sent to the LLM")
                .baseUnit("bytes")
                .register(registry);
        return builder -> builder.requestInterceptor((request, body, execution) -> {
            bytes.record(body.length);
            return execution.execute(request, body);
        });
    }

    @Bean
    MeterBinder demoGauges(SessionMemory memory, TokenBudgetService budget) {
        return registry -> {
            Gauge.builder("demo.sessions.active", memory, SessionMemory::sessionCount)
                    .description("Sessions currently held in memory").register(registry);
            Gauge.builder("demo.sessions.retained.chars", memory, SessionMemory::retainedChars)
                    .description("Characters retained across all sessions").register(registry);
            Gauge.builder("demo.token.budget.total", budget, TokenBudgetService::total)
                    .description("Tokens charged to the shared budget").register(registry);
        };
    }
}

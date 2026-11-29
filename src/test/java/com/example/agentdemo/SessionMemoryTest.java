package com.example.agentdemo;

import com.example.agentdemo.budget.AtomicTokenBudget;
import com.example.agentdemo.budget.SynchronizedTokenBudget;
import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.config.DemoSettings.MemoryMode;
import com.example.agentdemo.memory.SessionMemory;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionMemoryTest {

    private final DemoSettings settings = new DemoSettings();
    private final SessionMemory memory = new SessionMemory(settings);

    @Test
    void unboundedKeepsEverything() {
        for (int i = 0; i < 10; i++) {
            memory.add("s", List.of(new UserMessage("12345")));
        }
        assertThat(memory.get("s")).hasSize(10);
        assertThat(memory.retainedChars()).isEqualTo(50);
    }

    @Test
    void windowDropsOldMessagesAndAccountsForThem() {
        settings.setMemoryMode(MemoryMode.WINDOW);
        settings.setWindowMessages(3);
        for (int i = 0; i < 10; i++) {
            memory.add("s", List.of(new UserMessage("12345")));
        }
        assertThat(memory.get("s")).hasSize(3);
        assertThat(memory.messageCount("s")).isEqualTo(3);
        assertThat(memory.retainedChars()).isEqualTo(15);
    }

    @Test
    void evictionRemovesIdleSessionsAndReleasesChars() throws InterruptedException {
        memory.add("old", List.of(new AssistantMessage("abcdef")));
        Thread.sleep(30);
        memory.add("fresh", List.of(new AssistantMessage("xyz")));

        assertThat(memory.evictIdleSessions(20)).isEqualTo(1);
        assertThat(memory.sessionCount()).isEqualTo(1);
        assertThat(memory.retainedChars()).isEqualTo(3);
        assertThat(memory.get("old")).isEmpty();
    }

    @Test
    void clearReleasesChars() {
        memory.add("s", List.of(new UserMessage("abcd")));
        memory.clear("s");
        assertThat(memory.retainedChars()).isZero();
        assertThat(memory.sessionCount()).isZero();
    }

    @Test
    void budgetsCountExactlyUnderConcurrency() throws InterruptedException {
        SynchronizedTokenBudget monitor = new SynchronizedTokenBudget(() -> 0);
        AtomicTokenBudget atomic = new AtomicTokenBudget();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8_000; i++) {
                pool.execute(() -> {
                    monitor.consume(2);
                    atomic.consume(3);
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(monitor.total()).isEqualTo(16_000);
        assertThat(atomic.total()).isEqualTo(24_000);
    }

    @Test
    void settingsValidationRejectsOutOfRangeValues() {
        DemoSettings.Update bad = new DemoSettings.Update(null, 0, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> settings.apply(bad)).isInstanceOf(IllegalArgumentException.class);
    }
}

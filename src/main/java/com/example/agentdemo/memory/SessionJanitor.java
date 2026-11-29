package com.example.agentdemo.memory;

import com.example.agentdemo.config.DemoSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Evicts idle sessions when {@code demo.session-ttl-seconds} is greater than zero. */
@Component
public class SessionJanitor {

    private static final Logger log = LoggerFactory.getLogger(SessionJanitor.class);

    private final SessionMemory memory;
    private final DemoSettings settings;

    public SessionJanitor(SessionMemory memory, DemoSettings settings) {
        this.memory = memory;
        this.settings = settings;
    }

    @Scheduled(fixedDelay = 5_000)
    public void evict() {
        int ttl = settings.getSessionTtlSeconds();
        if (ttl <= 0) {
            return;
        }
        int removed = memory.evictIdleSessions(ttl * 1_000L);
        if (removed > 0) {
            log.info("Evicted {} idle sessions, {} remain", removed, memory.sessionCount());
        }
    }
}

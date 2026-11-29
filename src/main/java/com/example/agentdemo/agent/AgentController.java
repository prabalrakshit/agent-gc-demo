package com.example.agentdemo.agent;

import com.example.agentdemo.budget.TokenBudgetService;
import com.example.agentdemo.memory.SessionMemory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    private final AgentService agent;
    private final SessionMemory memory;
    private final TokenBudgetService budget;

    public AgentController(AgentService agent, SessionMemory memory, TokenBudgetService budget) {
        this.agent = agent;
        this.memory = memory;
        this.budget = budget;
    }

    @PostMapping("/chat")
    public ResponseEntity<AgentResponse> chat(@RequestBody ChatRequest request) {
        if (request.sessionId() == null || request.sessionId().isBlank()
                || request.message() == null || request.message().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        try {
            return ResponseEntity.ok(agent.chat(request.sessionId(), request.message()));
        } catch (Exception e) {
            log.error("chat failed for session {}: {}", request.sessionId(), e.toString());
            return ResponseEntity.internalServerError().build();
        }
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("activeSessions", memory.sessionCount());
        stats.put("retainedChars", memory.retainedChars());
        stats.put("tokensConsumed", budget.total());
        return stats;
    }
}

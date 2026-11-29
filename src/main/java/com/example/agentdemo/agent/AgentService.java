package com.example.agentdemo.agent;

import com.example.agentdemo.budget.TokenBudgetService;
import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.memory.SessionMemory;
import com.example.agentdemo.tools.RecordTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Runs one user turn through the tool-calling loop. */
@Service
public class AgentService {

    private final ChatClient chatClient;
    private final RecordTools tools;
    private final SessionMemory memory;
    private final TokenBudgetService budget;
    private final DemoSettings settings;

    public AgentService(ChatClient chatClient, RecordTools tools, SessionMemory memory,
                        TokenBudgetService budget, DemoSettings settings) {
        this.chatClient = chatClient;
        this.tools = tools;
        this.memory = memory;
        this.budget = budget;
        this.settings = settings;
    }

    public AgentResponse chat(String sessionId, String message) {
        long start = System.nanoTime();

        String prompt = settings.isMockDirectives()
                ? message + " [demo:tool-calls=" + settings.getToolCalls() + "]"
                : message;

        ChatResponse response = chatClient.prompt()
                .user(prompt)
                .tools(tools)
                .toolContext(Map.of(RecordTools.SESSION_KEY, sessionId))
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, sessionId))
                .call()
                .chatResponse();

        String content = response.getResult().getOutput().getText();
        Usage usage = response.getMetadata().getUsage();
        long tokens = usage != null && usage.getTotalTokens() != null ? usage.getTotalTokens() : 0;
        budget.consume(tokens);

        long latencyMs = (System.nanoTime() - start) / 1_000_000;
        return new AgentResponse(content, latencyMs, memory.messageCount(sessionId), tokens, budget.total());
    }
}

package com.example.agentdemo.agent;

/**
 * Response of {@code POST /api/chat}.
 *
 * @param content             the final answer text
 * @param latencyMs           end-to-end latency of the request, including every LLM round trip and tool call
 * @param historyMessages     messages currently retained for this session
 * @param requestTokens       tokens reported by the model for the final round trip of this request
 * @param totalTokensConsumed cumulative tokens charged to the shared token budget
 */
public record AgentResponse(
        String content,
        long latencyMs,
        int historyMessages,
        long requestTokens,
        long totalTokensConsumed
) {}

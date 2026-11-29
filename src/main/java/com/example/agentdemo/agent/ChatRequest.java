package com.example.agentdemo.agent;

/**
 * Request body for {@code POST /api/chat}.
 *
 * @param sessionId conversation key; reuse it to build a multi-turn conversation
 * @param message   the user message
 */
public record ChatRequest(String sessionId, String message) {}

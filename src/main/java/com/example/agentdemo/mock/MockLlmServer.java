package com.example.agentdemo.mock;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal OpenAI-compatible {@code /v1/chat/completions} endpoint with a fixed latency.
 * It depends on the JDK only, so it can run as its own process and keep its allocations out of the
 * application's GC logs:
 *
 * <pre>
 *   java src/main/java/com/example/agentdemo/mock/MockLlmServer.java
 * </pre>
 *
 * Behaviour
 * <ul>
 *   <li>If the request declares tools, it answers with a {@code fetchRecords} tool call until the
 *       number of tool results after the last user message reaches the requested count, then it
 *       returns the final answer.</li>
 *   <li>The requested count comes from a {@code [demo:tool-calls=N]} directive in the current user
 *       message (the last directive anywhere in the request body), or from {@code MOCK_TOOL_CALLS}
 *       when there is none. See the note in {@code handleChat} on why the whole body is searched.</li>
 *   <li>{@code usage.prompt_tokens} is derived from the request size (4 bytes per token), so token
 *       counts grow with the payload the way a real model's do.</li>
 * </ul>
 *
 * Environment: {@code MOCK_PORT} (8089), {@code MOCK_LATENCY_MS} (500), {@code MOCK_REPLY_CHARS} (8000),
 * {@code MOCK_TOOL_CALLS} (0), {@code MOCK_REPLY_UNICODE} (false).
 */
public final class MockLlmServer {

    private static final String DIRECTIVE_PREFIX = "[demo:tool-calls=";
    private static final Pattern DIRECTIVE = Pattern.compile("\\[demo:tool-calls=(\\d+)]");
    private static final String USER_ROLE = "\"role\":\"user\"";
    private static final String TOOL_ROLE = "\"role\":\"tool\"";
    private static final String TOOL_NAME = "fetchRecords";

    private final HttpServer server;
    private final long latencyMs;
    private final int defaultToolCalls;
    private final String replyJson;
    private final int replyTokens;
    private final AtomicLong requests = new AtomicLong();

    public MockLlmServer(int port, long latencyMs, int replyChars, int defaultToolCalls, boolean unicode) throws IOException {
        this.latencyMs = latencyMs;
        this.defaultToolCalls = defaultToolCalls;
        this.replyTokens = Math.max(1, replyChars / 4);
        this.replyJson = buildReply(replyChars, unicode);
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/v1/chat/completions", this::handleChat);
        this.server.createContext("/health", ex -> respond(ex, 200, "text/plain", "ok"));
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public long requestCount() {
        return requests.get();
    }

    private void handleChat(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, "text/plain", "POST only");
            return;
        }
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.incrementAndGet();

        try {
            Thread.sleep(latencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        int promptTokens = Math.max(1, body.length() / 4);
        int lastUser = Math.max(0, body.lastIndexOf(USER_ROLE));
        String tail = body.substring(lastUser);

        // Where to look for the directive matters, and the obvious choice is wrong.
        //
        // Spring AI serialises a message with "content" BEFORE "role":
        //     {"content":"hello [demo:tool-calls=3]","role":"user"}
        // so the directive sits in front of the "role":"user" marker. Searching only the text after
        // that marker (the `tail` below) never finds it: wanted silently falls back to
        // defaultToolCalls (0), the mock answers every request with the final answer, and the
        // agent makes one LLM call per turn with no tool results. Nothing fails visibly; the demo
        // just loses the tool loop that drives its heap growth (symptom: 1 request per /api/chat
        // and ~8 KB retained per turn instead of 4 requests and ~128 KB).
        //
        // So search the whole body for the LAST directive. History messages may carry earlier
        // directives, but the current user message is always the last one in the request.
        // Do not assume a JSON key order here; it can change between Spring AI versions.
        //
        // `tail` is still used for counting tool results: tool messages always come after the
        // current user message, whatever the key order inside each message.
        //
        // Regression test: AgentIntegrationTest#toolLoopMakesOneLlmCallPerToolPlusTheFinalAnswer.
        int wanted = defaultToolCalls;
        int directiveAt = body.lastIndexOf(DIRECTIVE_PREFIX);
        if (directiveAt >= 0) {
            Matcher directive = DIRECTIVE.matcher(body);
            if (directive.find(directiveAt)) {
                wanted = Integer.parseInt(directive.group(1));
            }
        }
        int done = countOccurrences(tail, TOOL_ROLE);
        boolean toolsAvailable = body.contains("\"tools\"");

        String json = (toolsAvailable && done < wanted)
                ? toolCallJson(done + 1, promptTokens)
                : finalJson(promptTokens);
        respond(exchange, 200, "application/json", json);
    }

    private static String toolCallJson(int step, int promptTokens) {
        return "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":" + epoch()
                + ",\"model\":\"mock-gpt\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"call_" + step + "_" + System.nanoTime() + "\",\"type\":\"function\",\"function\":{\"name\":\""
                + TOOL_NAME + "\",\"arguments\":\"{\\\"query\\\":\\\"step-" + step + "\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":" + promptTokens + ",\"completion_tokens\":20,\"total_tokens\":" + (promptTokens + 20) + "}}";
    }

    private String finalJson(int promptTokens) {
        return "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":" + epoch()
                + ",\"model\":\"mock-gpt\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\""
                + replyJson + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":" + promptTokens
                + ",\"completion_tokens\":" + replyTokens + ",\"total_tokens\":" + (promptTokens + replyTokens) + "}}";
    }

    private static String buildReply(int chars, boolean unicode) {
        String sentence = unicode
                ? "The records were reviewed \u2014 no anomalies were found and every check completed normally. "
                : "The records were reviewed, no anomalies were found and every check completed normally. ";
        StringBuilder sb = new StringBuilder(chars + sentence.length());
        while (sb.length() < chars) {
            sb.append(sentence);
        }
        sb.setLength(chars);
        return sb.toString();
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private static long epoch() {
        return System.currentTimeMillis() / 1000;
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    public static void main(String[] args) throws Exception {
        MockLlmServer server = new MockLlmServer(
                Integer.parseInt(env("MOCK_PORT", "8089")),
                Long.parseLong(env("MOCK_LATENCY_MS", "500")),
                Integer.parseInt(env("MOCK_REPLY_CHARS", "8000")),
                Integer.parseInt(env("MOCK_TOOL_CALLS", "0")),
                Boolean.parseBoolean(env("MOCK_REPLY_UNICODE", "false")));
        server.start();
        System.out.println("Mock LLM listening on :" + server.port()
                + " (latency " + env("MOCK_LATENCY_MS", "500") + " ms)");
    }
}

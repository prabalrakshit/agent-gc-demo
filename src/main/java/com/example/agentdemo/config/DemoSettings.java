package com.example.agentdemo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Runtime-tunable knobs. Initial values come from {@code demo.*} properties and can be
 * changed without a restart through {@code PUT /api/settings}.
 */
@Component
@ConfigurationProperties(prefix = "demo")
public class DemoSettings {

    public enum MemoryMode { UNBOUNDED, WINDOW }

    public enum BudgetMode { SYNCHRONIZED, ATOMIC }

    /** UNBOUNDED keeps and re-sends the full history; WINDOW keeps only the last {@code windowMessages}. */
    private volatile MemoryMode memoryMode = MemoryMode.UNBOUNDED;
    /** Number of messages retained and re-sent in WINDOW mode. */
    private volatile int windowMessages = 6;
    /** Idle sessions are evicted after this many seconds; 0 disables eviction. */
    private volatile int sessionTtlSeconds = 0;
    /** Shared token budget implementation: a monitor-based one or a lock-free one. */
    private volatile BudgetMode budgetMode = BudgetMode.SYNCHRONIZED;
    /** How long the SYNCHRONIZED budget holds its monitor per update (simulates an audit write or quota lookup). */
    private volatile int budgetHoldMillis = 5;
    /** Tool calls the mock LLM requests per user turn. */
    private volatile int toolCalls = 3;
    /** Size of each tool result in KB. */
    private volatile int toolResultKb = 40;
    /** Hard cap for a tool result in KB; 0 means no cap. */
    private volatile int maxToolResultKb = 0;
    /** Append tool results to the session history, as many agent frameworks do. */
    private volatile boolean retainToolResults = true;
    /** Put a character above U+00FF into tool results; the JVM then stores those Strings as UTF-16 (2 bytes per char). */
    private volatile boolean unicodeContent = false;
    /** Append a directive that tells the bundled mock LLM how many tool calls to request. Disable for a real LLM. */
    private volatile boolean mockDirectives = true;

    public MemoryMode getMemoryMode() { return memoryMode; }
    public void setMemoryMode(MemoryMode memoryMode) { this.memoryMode = memoryMode; }
    public int getWindowMessages() { return windowMessages; }
    public void setWindowMessages(int windowMessages) { this.windowMessages = windowMessages; }
    public int getSessionTtlSeconds() { return sessionTtlSeconds; }
    public void setSessionTtlSeconds(int sessionTtlSeconds) { this.sessionTtlSeconds = sessionTtlSeconds; }
    public BudgetMode getBudgetMode() { return budgetMode; }
    public void setBudgetMode(BudgetMode budgetMode) { this.budgetMode = budgetMode; }
    public int getBudgetHoldMillis() { return budgetHoldMillis; }
    public void setBudgetHoldMillis(int budgetHoldMillis) { this.budgetHoldMillis = budgetHoldMillis; }
    public int getToolCalls() { return toolCalls; }
    public void setToolCalls(int toolCalls) { this.toolCalls = toolCalls; }
    public int getToolResultKb() { return toolResultKb; }
    public void setToolResultKb(int toolResultKb) { this.toolResultKb = toolResultKb; }
    public int getMaxToolResultKb() { return maxToolResultKb; }
    public void setMaxToolResultKb(int maxToolResultKb) { this.maxToolResultKb = maxToolResultKb; }
    public boolean isRetainToolResults() { return retainToolResults; }
    public void setRetainToolResults(boolean retainToolResults) { this.retainToolResults = retainToolResults; }
    public boolean isUnicodeContent() { return unicodeContent; }
    public void setUnicodeContent(boolean unicodeContent) { this.unicodeContent = unicodeContent; }
    public boolean isMockDirectives() { return mockDirectives; }
    public void setMockDirectives(boolean mockDirectives) { this.mockDirectives = mockDirectives; }

    /** Partial update: null fields are left unchanged. */
    public record Update(
            MemoryMode memoryMode,
            Integer windowMessages,
            Integer sessionTtlSeconds,
            BudgetMode budgetMode,
            Integer budgetHoldMillis,
            Integer toolCalls,
            Integer toolResultKb,
            Integer maxToolResultKb,
            Boolean retainToolResults,
            Boolean unicodeContent,
            Boolean mockDirectives) {}

    public synchronized void apply(Update u) {
        requireRange("windowMessages", u.windowMessages(), 1, 10_000);
        requireRange("sessionTtlSeconds", u.sessionTtlSeconds(), 0, 86_400);
        requireRange("budgetHoldMillis", u.budgetHoldMillis(), 0, 1_000);
        requireRange("toolCalls", u.toolCalls(), 0, 50);
        requireRange("toolResultKb", u.toolResultKb(), 0, 4_096);
        requireRange("maxToolResultKb", u.maxToolResultKb(), 0, 4_096);

        if (u.memoryMode() != null) memoryMode = u.memoryMode();
        if (u.windowMessages() != null) windowMessages = u.windowMessages();
        if (u.sessionTtlSeconds() != null) sessionTtlSeconds = u.sessionTtlSeconds();
        if (u.budgetMode() != null) budgetMode = u.budgetMode();
        if (u.budgetHoldMillis() != null) budgetHoldMillis = u.budgetHoldMillis();
        if (u.toolCalls() != null) toolCalls = u.toolCalls();
        if (u.toolResultKb() != null) toolResultKb = u.toolResultKb();
        if (u.maxToolResultKb() != null) maxToolResultKb = u.maxToolResultKb();
        if (u.retainToolResults() != null) retainToolResults = u.retainToolResults();
        if (u.unicodeContent() != null) unicodeContent = u.unicodeContent();
        if (u.mockDirectives() != null) mockDirectives = u.mockDirectives();
    }

    /** Preset that reproduces the naive configuration: unbounded history, no eviction, monitor-based budget. */
    public static Update baselinePreset() {
        return new Update(MemoryMode.UNBOUNDED, null, 0, BudgetMode.SYNCHRONIZED, null, null, null, 0, true, null, null);
    }

    /** Preset with bounded history, idle-session eviction, capped tool results and a lock-free budget. */
    public static Update tunedPreset() {
        return new Update(MemoryMode.WINDOW, 6, 120, BudgetMode.ATOMIC, null, null, null, 8, null, null, null);
    }

    private static void requireRange(String name, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
    }
}

package com.example.agentdemo.tools;

import com.example.agentdemo.budget.TokenBudgetService;
import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.memory.SessionMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A tool that returns a large JSON document, like a search, database or API call would.
 * The size is controlled by {@link DemoSettings#getToolResultKb()}.
 */
@Component
public class RecordTools {

    public static final String SESSION_KEY = "sessionId";
    public static final String TOOL_NAME = "fetchRecords";

    private final DemoSettings settings;
    private final SessionMemory memory;
    private final TokenBudgetService budget;
    private final AtomicLong sequence = new AtomicLong();

    public RecordTools(DemoSettings settings, SessionMemory memory, TokenBudgetService budget) {
        this.settings = settings;
        this.memory = memory;
        this.budget = budget;
    }

    @Tool(name = TOOL_NAME, description = "Fetch the records that match a query. Returns a JSON array.")
    public String fetchRecords(@ToolParam(description = "free-text query") String query, ToolContext context) {
        int kb = settings.getToolResultKb();
        int cap = settings.getMaxToolResultKb();
        if (cap > 0) {
            kb = Math.min(kb, cap);
        }
        String result = buildPayload(kb * 1024, settings.isUnicodeContent());

        budget.consume(result.length() / 4);

        if (settings.isRetainToolResults()) {
            Object sessionId = context.getContext().get(SESSION_KEY);
            if (sessionId != null) {
                memory.addToolObservation(sessionId.toString(), TOOL_NAME, result);
            }
        }
        return result;
    }

    /**
     * Builds roughly {@code targetChars} characters of JSON. Content differs per record so the
     * strings cannot be shared. With {@code unicode} set, each record carries an em dash (U+2014),
     * which forces the whole String onto the 2 bytes per char UTF-16 layout.
     */
    String buildPayload(int targetChars, boolean unicode) {
        StringBuilder sb = new StringBuilder(targetChars + 256).append('[');
        long id = sequence.getAndAdd(1_000);
        boolean first = true;
        while (sb.length() < targetChars) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            id++;
            sb.append("{\"id\":").append(id)
              .append(",\"name\":\"record-").append(id)
              .append("\",\"status\":\"active\",\"description\":\"Synthetic record ").append(id)
              .append(unicode ? " \u2014 " : " - ")
              .append("lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor incididunt ut labore\",")
              .append("\"tags\":[\"alpha\",\"beta\",\"gamma\"],\"score\":").append(id % 97).append('}');
        }
        return sb.append(']').toString();
    }
}

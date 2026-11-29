package com.example.agentdemo.memory;

import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.config.DemoSettings.MemoryMode;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process chat memory whose retention policy can change at runtime.
 *
 * <ul>
 *   <li>UNBOUNDED: every message is kept and returned, so each turn re-sends the whole history.</li>
 *   <li>WINDOW: only the last N messages are kept and returned.</li>
 *   <li>{@link #evictIdleSessions(long)} drops sessions nobody touched recently.</li>
 * </ul>
 *
 * It tracks the number of retained characters so the footprint can be exported as a metric
 * without walking the whole structure on every scrape.
 */
public class SessionMemory implements ChatMemory {

    private static final class Session {
        final List<Message> messages = new ArrayList<>();
        long chars;
        volatile long lastAccessMillis = System.currentTimeMillis();
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicLong retainedChars = new AtomicLong();
    private final DemoSettings settings;

    public SessionMemory(DemoSettings settings) {
        this.settings = settings;
    }

    @Override
    public void add(String conversationId, List<Message> messages) {
        Session session = sessions.computeIfAbsent(conversationId, id -> new Session());
        synchronized (session) {
            for (Message message : messages) {
                long chars = length(message);
                session.messages.add(message);
                session.chars += chars;
                retainedChars.addAndGet(chars);
            }
            if (settings.getMemoryMode() == MemoryMode.WINDOW) {
                trim(session, settings.getWindowMessages());
            }
            session.lastAccessMillis = System.currentTimeMillis();
        }
    }

    /** Store a tool result in the history as an assistant note. */
    public void addToolObservation(String conversationId, String toolName, String result) {
        add(conversationId, List.of(new AssistantMessage("[tool:" + toolName + "] " + result)));
    }

    @Override
    public List<Message> get(String conversationId) {
        Session session = sessions.get(conversationId);
        if (session == null) {
            return List.of();
        }
        synchronized (session) {
            session.lastAccessMillis = System.currentTimeMillis();
            List<Message> all = session.messages;
            if (settings.getMemoryMode() == MemoryMode.WINDOW) {
                int from = Math.max(0, all.size() - settings.getWindowMessages());
                return new ArrayList<>(all.subList(from, all.size()));
            }
            return new ArrayList<>(all);
        }
    }

    @Override
    public void clear(String conversationId) {
        Session removed = sessions.remove(conversationId);
        if (removed != null) {
            synchronized (removed) {
                retainedChars.addAndGet(-removed.chars);
            }
        }
    }

    /** Remove sessions not accessed within {@code idleMillis}. Returns the number removed. */
    public int evictIdleSessions(long idleMillis) {
        long cutoff = System.currentTimeMillis() - idleMillis;
        int removed = 0;
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            if (entry.getValue().lastAccessMillis < cutoff && sessions.remove(entry.getKey(), entry.getValue())) {
                synchronized (entry.getValue()) {
                    retainedChars.addAndGet(-entry.getValue().chars);
                }
                removed++;
            }
        }
        return removed;
    }

    public int sessionCount() {
        return sessions.size();
    }

    public int messageCount(String conversationId) {
        Session session = sessions.get(conversationId);
        if (session == null) {
            return 0;
        }
        synchronized (session) {
            return session.messages.size();
        }
    }

    public long retainedChars() {
        return retainedChars.get();
    }

    private void trim(Session session, int keep) {
        while (session.messages.size() > keep) {
            long chars = length(session.messages.remove(0));
            session.chars -= chars;
            retainedChars.addAndGet(-chars);
        }
    }

    private static long length(Message message) {
        String text = message.getText();
        return text == null ? 0 : text.length();
    }
}

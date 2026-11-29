package com.example.agentdemo.budget;

import java.util.function.IntSupplier;

/**
 * Shared token budget guarded by a monitor. The monitor is held for a configurable time per
 * update to stand in for the audit write, quota lookup or logging call that real code tends to
 * put inside such a block. Every request thread queues behind it.
 *
 * <p>On JDK 21-23 a virtual thread that sleeps or blocks while holding a monitor pins its
 * carrier thread; from JDK 24 (JEP 491) it no longer does, but the contention remains.
 */
public class SynchronizedTokenBudget implements TokenBudget {

    private final IntSupplier holdMillis;
    private volatile long total;

    public SynchronizedTokenBudget(IntSupplier holdMillis) {
        this.holdMillis = holdMillis;
    }

    @Override
    public synchronized void consume(long tokens) {
        total += tokens;
        int hold = holdMillis.getAsInt();
        if (hold > 0) {
            try {
                Thread.sleep(hold);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public long total() {
        return total;
    }
}

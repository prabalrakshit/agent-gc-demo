package com.example.agentdemo.budget;

import java.util.concurrent.atomic.LongAdder;

/** Lock-free token budget: no monitor, no queueing, no pinning. */
public class AtomicTokenBudget implements TokenBudget {

    private final LongAdder total = new LongAdder();

    @Override
    public void consume(long tokens) {
        total.add(tokens);
    }

    @Override
    public long total() {
        return total.sum();
    }
}

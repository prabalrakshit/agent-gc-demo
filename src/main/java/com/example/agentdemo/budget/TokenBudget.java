package com.example.agentdemo.budget;

/** A process-wide counter of tokens spent. */
public interface TokenBudget {

    void consume(long tokens);

    long total();
}

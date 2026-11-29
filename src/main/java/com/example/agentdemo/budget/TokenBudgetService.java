package com.example.agentdemo.budget;

import com.example.agentdemo.config.DemoSettings;
import com.example.agentdemo.config.DemoSettings.BudgetMode;
import org.springframework.stereotype.Component;

/** Routes updates to the budget implementation selected in {@link DemoSettings}. */
@Component
public class TokenBudgetService implements TokenBudget {

    private final DemoSettings settings;
    private final SynchronizedTokenBudget synchronizedBudget;
    private final AtomicTokenBudget atomicBudget = new AtomicTokenBudget();

    public TokenBudgetService(DemoSettings settings) {
        this.settings = settings;
        this.synchronizedBudget = new SynchronizedTokenBudget(settings::getBudgetHoldMillis);
    }

    @Override
    public void consume(long tokens) {
        if (settings.getBudgetMode() == BudgetMode.SYNCHRONIZED) {
            synchronizedBudget.consume(tokens);
        } else {
            atomicBudget.consume(tokens);
        }
    }

    @Override
    public long total() {
        return synchronizedBudget.total() + atomicBudget.total();
    }
}

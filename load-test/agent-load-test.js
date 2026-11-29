import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// Custom metrics for the demo
const latencyTrend = new Trend('agent_latency');
const errorCounter = new Counter('agent_errors');
const historyTrend = new Trend('agent_history_size');
const tokensTrend = new Trend('agent_tokens_consumed');

export const options = {
  scenarios: {
    // BAD mode: 20 concurrent VUs each running multi-turn conversations.
    // Each VU maintains a unique sessionId across turns so InMemoryChatMemory
    // accumulates history. After ~60s, GC pressure builds to cascade point.
    bad_agent: {
      executor: 'constant-vus',
      vus: 20,
      duration: '3m',
      exec: 'badAgent',
    },

    // GOOD mode: uncomment to run good mode instead (or set MODE=good env var).
    // Demonstrates stable latency with bounded context window and ZGC.
    //
    // good_agent: {
    //   executor: 'constant-vus',
    //   vus: 20,
    //   duration: '3m',
    //   exec: 'goodAgent',
    // },
  },

  thresholds: {
    // These thresholds will FAIL in bad mode (expected — that's the demo!).
    // They PASS in good mode (that's the fix).
    http_req_duration: ['p(99)<30000'],    // 30s max — intentionally lenient for bad mode
    agent_errors: ['count<10'],            // up to 10 errors tolerated
    agent_latency: ['p(95)<20000'],        // 20s p95 — will fail in bad mode cascade
  },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const TURNS = parseInt(__ENV.TURNS || '8');
const MODE = __ENV.MODE || 'bad';  // 'bad' or 'good'

// Questions designed to generate long, detailed responses from the mock LLM.
// They are JVM/GC related to stay on-topic for the demo narrative.
const QUESTIONS = [
  "What is the JVM garbage collector and how does it work?",
  "Can you explain G1GC in more detail, especially the mixed GC phases?",
  "How does the G1GC humongous allocation threshold affect large objects?",
  "What happens to in-flight HTTP connections during a GC stop-the-world pause?",
  "How does virtual thread carrier pinning occur and what are common culprits?",
  "Explain the relationship between token context size and heap allocation in Java AI agents.",
  "What is the recommended GC collector for latency-sensitive AI agent workloads?",
  "How can async-profiler help diagnose thread starvation after a GC pause?",
];

/**
 * BAD agent scenario.
 *
 * Each VU creates a unique session per iteration. Within the session, it sends
 * TURNS questions in sequence with a 100ms pause between turns. This builds
 * up conversation history in InMemoryChatMemory, simulating a real multi-turn
 * AI agent interaction. The historySize in the response shows the O(n²) growth.
 *
 * Expected behaviour in bad mode (~90s in):
 *   - latency climbs from 600ms → 5000-28000ms
 *   - historySize grows: 2, 4, 6, 8, 10, 12, 14, 16 (unbounded)
 *   - errors appear as GC pause exceeds HTTP timeout
 *   - k6 agent_errors counter increments
 */
export function badAgent() {
  // Unique session per VU + iteration — ensures multi-turn history accumulation
  const sessionId = `session-bad-${__VU}-${__ITER}`;
  const endpoint = '/api/bad/chat';

  console.log(`[VU ${__VU}] Starting BAD session: ${sessionId} (${TURNS} turns)`);

  for (let turn = 0; turn < TURNS; turn++) {
    const message = QUESTIONS[turn % QUESTIONS.length];

    const payload = JSON.stringify({
      sessionId: sessionId,
      message: message,
    });

    const params = {
      headers: {
        'Content-Type': 'application/json',
        'X-Session-Id': sessionId,
        'X-Turn': String(turn + 1),
      },
      timeout: '35s',
      tags: {
        mode: 'bad',
        turn: String(turn + 1),
      },
    };

    const res = http.post(`${BASE_URL}${endpoint}`, payload, params);

    const ok = check(res, {
      'status is 200': (r) => r.status === 200,
      'has content field': (r) => {
        try { return r.json('content') !== undefined && r.json('content') !== null; }
        catch (e) { return false; }
      },
      'latency under 30s': (r) => r.timings.duration < 30000,
    });

    if (!ok) {
      errorCounter.add(1);
      console.error(`[VU ${__VU}] FAIL turn=${turn + 1} status=${res.status} duration=${res.timings.duration}ms`);
    }

    latencyTrend.add(res.timings.duration, { mode: 'bad', turn: String(turn + 1) });

    if (res.status === 200) {
      try {
        const body = res.json();
        const historySize = body.historySize || 0;
        const totalTokens = body.totalTokensConsumed || 0;

        historyTrend.add(historySize);
        tokensTrend.add(totalTokens);

        console.log(
          `[VU ${__VU}] BAD turn=${turn + 1}/${TURNS} ` +
          `latency=${Math.round(res.timings.duration)}ms ` +
          `historySize=${historySize} ` +
          `tokens=${totalTokens} ` +
          `session=${sessionId}`
        );

        // Alert on history growth — this is the O(n²) indicator
        if (historySize > 10) {
          console.warn(
            `[VU ${__VU}] HIGH HISTORY: historySize=${historySize} — ` +
            `next request will send even more tokens to the LLM!`
          );
        }
      } catch (e) {
        console.warn(`[VU ${__VU}] Could not parse response body: ${e.message}`);
      }
    }

    // 100ms between turns — keeps sessions realistic and allows GC to build up
    sleep(0.1);
  }

  console.log(`[VU ${__VU}] Finished BAD session: ${sessionId}`);
  // Small pause between iterations so history doesn't accumulate across iterations
  sleep(0.5);
}

/**
 * GOOD agent scenario.
 * Same as badAgent but hits /api/good/chat.
 * Demonstrates stable latency with bounded context and ZGC.
 *
 * Expected behaviour in good mode:
 *   - latency stays constant ~600ms (WireMock delay)
 *   - historySize grows in storage but only 6 messages SENT per request
 *   - zero errors
 *   - k6 thresholds all pass
 */
export function goodAgent() {
  const sessionId = `session-good-${__VU}-${__ITER}`;
  const endpoint = '/api/good/chat';

  console.log(`[VU ${__VU}] Starting GOOD session: ${sessionId} (${TURNS} turns)`);

  for (let turn = 0; turn < TURNS; turn++) {
    const message = QUESTIONS[turn % QUESTIONS.length];

    const payload = JSON.stringify({
      sessionId: sessionId,
      message: message,
    });

    const params = {
      headers: {
        'Content-Type': 'application/json',
        'X-Session-Id': sessionId,
        'X-Turn': String(turn + 1),
      },
      timeout: '35s',
      tags: {
        mode: 'good',
        turn: String(turn + 1),
      },
    };

    const res = http.post(`${BASE_URL}${endpoint}`, payload, params);

    const ok = check(res, {
      'status is 200': (r) => r.status === 200,
      'has content field': (r) => {
        try { return r.json('content') !== undefined && r.json('content') !== null; }
        catch (e) { return false; }
      },
      'latency under 5s': (r) => r.timings.duration < 5000,
    });

    if (!ok) {
      errorCounter.add(1);
      console.error(`[VU ${__VU}] FAIL turn=${turn + 1} status=${res.status} duration=${res.timings.duration}ms`);
    }

    latencyTrend.add(res.timings.duration, { mode: 'good', turn: String(turn + 1) });

    if (res.status === 200) {
      try {
        const body = res.json();
        console.log(
          `[VU ${__VU}] GOOD turn=${turn + 1}/${TURNS} ` +
          `latency=${Math.round(res.timings.duration)}ms ` +
          `historySize=${body.historySize || 0} ` +
          `tokens=${body.totalTokensConsumed || 0}`
        );
      } catch (e) {
        console.warn(`[VU ${__VU}] Could not parse response body: ${e.message}`);
      }
    }

    sleep(0.1);
  }

  console.log(`[VU ${__VU}] Finished GOOD session: ${sessionId}`);
  sleep(0.5);
}

// Default function routes to bad or good based on MODE env var.
// Usage:
//   k6 run load-test/agent-load-test.js             # bad mode (default)
//   k6 run -e MODE=good load-test/agent-load-test.js # good mode
export default function () {
  if (MODE === 'good') {
    goodAgent();
  } else {
    badAgent();
  }
}

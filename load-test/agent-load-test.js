import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// One load profile for the whole demo. There is no bad/good mode in k6: the server switches
// behaviour at runtime (POST /api/settings/preset/{baseline|tuned}), so a single continuous
// run shows the problem and the fix on one Grafana timeline.
//
// Usage:
//   k6 run load-test/agent-load-test.js
//   VUS=60 DURATION=4m k6 run load-test/agent-load-test.js      # heavier variants
//   k6 run -e RUN_ID=rehearsal1 load-test/agent-load-test.js

const latencyTrend = new Trend('agent_latency');
const errorCounter = new Counter('agent_errors');
const historyTrend = new Trend('agent_history_messages');
const tokensTrend  = new Trend('agent_request_tokens');

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const TURNS    = parseInt(__ENV.TURNS || '8');
const DURATION = __ENV.DURATION || '8m';
const VUS      = parseInt(__ENV.VUS || '20');
// Makes session IDs unique per k6 run, so a second run against the same JVM
// does not continue the (already large) histories of the first one.
const RUN_ID   = __ENV.RUN_ID || String(Date.now());

export const options = {
  scenarios: {
    agent: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '20s', target: VUS },   // staggered start, avoids lock-step requests
        { duration: DURATION, target: VUS },
      ],
    },
  },
  thresholds: {
    // ~2s per turn when healthy (4 LLM round trips x 500ms mock latency).
    // These fail during the meltdown and pass after the fix.
    http_req_failed: ['rate<0.01'],
    agent_latency:   ['p(95)<3000'],
  },
};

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

// One session per iteration: TURNS sequential turns that share a sessionId, so the server-side
// history grows. With session-ttl-seconds=0 (baseline) finished sessions are never evicted,
// which is what makes the heap grow across iterations.
export default function () {
  const sessionId = `s-${RUN_ID}-${__VU}-${__ITER}`;

  for (let turn = 0; turn < TURNS; turn++) {
    const res = http.post(
      `${BASE_URL}/api/chat`,
      JSON.stringify({ sessionId: sessionId, message: QUESTIONS[turn % QUESTIONS.length] }),
      {
        headers: { 'Content-Type': 'application/json' },
        timeout: '35s',
        tags: { turn: String(turn + 1) },
      });

    const ok = check(res, {
      'status is 200':    (r) => r.status === 200,
      'latency under 5s': (r) => r.timings.duration < 5000,
    });
    if (!ok) {
      errorCounter.add(1);
      console.error(`FAIL vu=${__VU} turn=${turn + 1} status=${res.status} ${Math.round(res.timings.duration)}ms`);
    }

    latencyTrend.add(res.timings.duration);

    if (res.status === 200) {
      try {
        const body = res.json();
        historyTrend.add(body.historyMessages);
        tokensTrend.add(body.requestTokens);
      } catch (e) {
        console.warn(`vu=${__VU} could not parse response body: ${e.message}`);
      }
    }

    sleep(0.1);
  }

  sleep(0.5);
}

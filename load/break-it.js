// Step 3 only: break the naive (synchronous) app. From step 4 on, POST returns a run id and
// this script no longer fits; use load/stream.js (same MODE=burst|steady options).
//
// Step 3: break the naive app. Many users send a prompt; 20 fake GPU slots; nobody is turned away.
//
// Two modes (pass with -e):
//   MODE=burst  USERS=200   every user sends one prompt at the same moment (default)
//   MODE=steady RATE=6      RATE new prompts per second for 60 s (capacity is about 3.5/s)
//
// Linux: docker run --rm -i --network host -e MODE=burst -e USERS=200 grafana/k6 run - < load/break-it.js
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run - < load/break-it.js
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE || 'burst';
const USERS = Number(__ENV.USERS || 200);
const RATE = Number(__ENV.RATE || 6);

// The fake model's settings (application.properties). Used to split a request's time into
// "generating" and "waiting for a slot".
const FIRST_TOKEN_MS = 200;
const PER_TOKEN_MS = 50;
const INPUT_TOKENS_PER_MS = 10;

// The synchronous API returns every word at once, so the first word arrives with the last.
const timeToFirstWord = new Trend('time_to_first_word', true);
const generating = new Trend('generating', true);
const slotWait = new Trend('slot_wait', true);
// Steady mode: the wait, by when the prompt was sent. Does it settle or keep growing?
const waitBySecond = {
  '0-20': new Trend('slot_wait_sent_0_20s', true),
  '20-40': new Trend('slot_wait_sent_20_40s', true),
  '40-60': new Trend('slot_wait_sent_40_60s', true),
};
const answered = new Counter('answered');

export const options = {
  scenarios: MODE === 'steady'
    ? { steady: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: '60s',
                  preAllocatedVUs: 300, maxVUs: 1000, gracefulStop: '5m' } }
    : { burst: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' } },
  // The design wants the first word in under 500 ms. Expect this to fail: that is the point.
  // Every request must succeed; otherwise the numbers mean nothing (e.g. the app is not up).
  thresholds: { time_to_first_word: ['p(95)<500'], http_req_failed: ['rate==0'] },
  summaryTrendStats: ['min', 'med', 'p(95)', 'max'],
};

export default function () {
  const user = { headers: { 'X-User-Id': `load-${exec.vu.idInTest}-${exec.scenario.iterationInTest}`,
                            'Content-Type': 'application/json' } };
  const sentAt = Date.now() - exec.scenario.startTime; // ms since the test started

  const chat = http.post(`${BASE}/chats`, null, user);
  if (!check(chat, { 'chat created': (r) => r.status === 201 })) {
    return; // app not reachable? see "If something goes wrong" in the step notes
  }
  const chatId = chat.json('chatId');

  const content = `question number ${exec.scenario.iterationInTest} from a load test`;
  const res = http.post(`${BASE}/chats/${chatId}/messages`, JSON.stringify({ content }),
                        Object.assign({ timeout: '300s' }, user));
  if (!check(res, { 'answer 200': (r) => r.status === 200 })) {
    return;
  }
  answered.add(1);

  // The prompt the model saw is "user: <content>": one more word than the content.
  const inputTokens = content.split(/\s+/).length + 1;
  const tokens = res.json('tokenCount');
  const genMs = FIRST_TOKEN_MS + Math.floor(inputTokens / INPUT_TOKENS_PER_MS) + PER_TOKEN_MS * (tokens - 1);
  const total = res.timings.duration;

  timeToFirstWord.add(total);
  generating.add(genMs);
  slotWait.add(Math.max(0, total - genMs)); // the rest is waiting (plus a few ms of HTTP and SQL)

  if (MODE === 'steady') {
    const bucket = sentAt < 20000 ? '0-20' : sentAt < 40000 ? '20-40' : '40-60';
    waitBySecond[bucket].add(Math.max(0, total - genMs));
  }
}

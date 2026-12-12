// Step 6: many users, 20 GPU slots. How long until the first word, and how many are refused?
// Run it against each queue option (lab.chat.queue = none | queue | bounded) and compare.
//
//   MODE=burst  USERS=200   every user sends one prompt at the same moment (default)
//   MODE=steady RATE=6      RATE new prompts per second for 60 s (capacity is about 3.5/s)
//
// A 429 ("at capacity") is an expected answer here, not an error: we count it.
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/queue.js
// Linux: docker run --rm -i --network host grafana/k6 run -q - < load/queue.js
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE || 'burst';
const USERS = Number(__ENV.USERS || 200);
const RATE = Number(__ENV.RATE || 6);

const timeToFirstWord = new Trend('time_to_first_word', true); // accepted prompts only
const accepted = new Counter('accepted');
const refused = new Counter('refused_429');
const brokenAnswers = new Counter('broken_answers'); // not done, or shown != saved in Postgres
// Steady mode: first word, by when the prompt was sent. Does it settle or keep growing?
const firstWordBySent = {
  '0-20': new Trend('first_word_sent_0_20s', true),
  '20-40': new Trend('first_word_sent_20_40s', true),
  '40-60': new Trend('first_word_sent_40_60s', true),
};

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 429));

export const options = {
  scenarios: MODE === 'steady'
    ? { steady: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: '60s',
                  preAllocatedVUs: 300, maxVUs: 1000, gracefulStop: '5m' } }
    : { burst: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' } },
  thresholds: {
    time_to_first_word: ['p(95)<500'], // the design's target
    broken_answers: ['count==0'],      // the invariant, for every accepted prompt
    http_req_failed: ['rate==0'],      // anything but 2xx/429: the numbers mean nothing
  },
  summaryTrendStats: ['min', 'med', 'p(95)', 'max'],
};

export default function () {
  const params = { headers: { 'X-User-Id': `load-${exec.vu.idInTest}-${exec.scenario.iterationInTest}`,
                              'Content-Type': 'application/json' }, timeout: '300s' };
  const sentAt = Date.now() - exec.scenario.startTime; // ms since the test started

  const chat = http.post(`${BASE}/chats`, null, params);
  if (!check(chat, { 'chat created': (r) => r.status === 201 })) {
    return; // app not reachable?
  }
  const chatId = chat.json('chatId');
  const content = `question number ${exec.scenario.iterationInTest} from a load test`;
  const t0 = Date.now();
  const sent = http.post(`${BASE}/chats/${chatId}/messages`, JSON.stringify({ content }), params);
  if (sent.status === 429) {
    refused.add(1); // told at once: "at capacity, try again"
    return;
  }
  if (!check(sent, { 'run started': (r) => r.status === 202 })) {
    return;
  }
  accepted.add(1);

  // SSE: the server sends nothing (not even headers) before the first token, so "waiting"
  // (time to the first byte) is when the first word arrived.
  const askedAt = Date.now();
  const res = http.get(`${BASE}/runs/${sent.json('runId')}/stream`, params);
  check(res, { 'stream 200': (r) => r.status === 200 });
  const firstWord = askedAt - t0 + res.timings.waiting;
  timeToFirstWord.add(firstWord);
  if (MODE === 'steady') {
    firstWordBySent[sentAt < 20000 ? '0-20' : sentAt < 40000 ? '20-40' : '40-60'].add(firstWord);
  }

  // The invariant: the stream ended with "done", and what was shown is exactly the answer
  // saved in Postgres (the record): nothing missing, repeated or out of order, and no early end.
  const tokens = res.body.split('\n\n').filter((e) => e.startsWith('id: '))
    .map((e) => e.slice(e.indexOf('data: ') + 6));
  const done = res.body.includes('event: done');
  const answer = done ? http.get(`${BASE}/chats/${chatId}/messages`, params).json('items')
    .filter((m) => m.role === 'assistant')[0] : undefined;
  const whole = answer !== undefined && tokens.join(' ') === answer.content;
  if (!check(tokens, { 'ended done, same as the saved answer': () => whole })) {
    brokenAnswers.add(1);
  }
}

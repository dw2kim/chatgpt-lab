// Step 7: a few heavy users and many light ones share 20 GPU slots for 60 s.
// Who gets refused, and how long do the light users wait? Run it once per lab.chat.limit
// (none | flat | per-user | budget) and compare.
//
//   heavy: 3 users, 1 prompt per second each. 10,000-word prompts with ~200-token answers:
//          about 11 s of a GPU slot each. They do not read the answer (the GPU works anyway).
//   light: 30 users, 1 prompt every 10 s each (3 per second in all). Short prompts with
//          ~20-token answers: about 1 s of a GPU slot. They read the answer and check it.
//
// Two kinds of 429, counted apart: "over your limit" (the RateLimiter, step 7) and
// "at capacity" (the GPU queue is full, step 6).
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js
// Linux: docker run --rm -i --network host grafana/k6 run -q - < load/fair.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';

// The fake model picks the answer length from the prompt, so these are chosen on purpose
// (FakeModel.answerLength): the light ones give 20-22 tokens, the heavy ones 198-200.
const LIGHT_PROMPTS = ['a short question 167', 'a short question 168', 'a short question 169',
  'a short question 631', 'a short question 632', 'a short question 633'];
const BIG = Array(10000).fill('word').join(' ');
const HEAVY_PROMPTS = [`${BIG} tag17`, `${BIG} tag18`, `${BIG} tag19`];

const m = {};
for (const g of ['light', 'heavy']) {
  m[g] = {
    sent: new Counter(`${g}_sent`),
    accepted: new Counter(`${g}_accepted`),
    limited: new Counter(`${g}_429_over_limit`),
    full: new Counter(`${g}_429_queue_full`),
  };
}
const lightFirstWord = new Trend('light_first_word', true);
const brokenAnswers = new Counter('broken_answers'); // light: not done, or shown != saved

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 429));

export const options = {
  scenarios: {
    light: { executor: 'constant-arrival-rate', rate: 3, timeUnit: '1s', duration: '60s',
             preAllocatedVUs: 100, maxVUs: 500, gracefulStop: '2m', exec: 'light' },
    heavy: { executor: 'constant-arrival-rate', rate: 3, timeUnit: '1s', duration: '60s',
             preAllocatedVUs: 20, maxVUs: 100, gracefulStop: '2m', exec: 'heavy' },
  },
  thresholds: {
    broken_answers: ['count==0'], // the invariant, for every light answer
    http_req_failed: ['rate==0'], // anything but 2xx/429: the numbers mean nothing
  },
  summaryTrendStats: ['min', 'med', 'p(95)', 'max'],
};

// Send one prompt in a new chat. Returns { chatId, runId } or null if refused.
function send(group, user, content) {
  const params = { headers: { 'X-User-Id': user, 'Content-Type': 'application/json' }, timeout: '300s' };
  const chat = http.post(`${BASE}/chats`, null, params);
  if (!check(chat, { 'chat created': (r) => r.status === 201 })) {
    return null; // app not reachable?
  }
  const chatId = chat.json('chatId');
  m[group].sent.add(1);
  const res = http.post(`${BASE}/chats/${chatId}/messages`, JSON.stringify({ content }), params);
  if (res.status === 429) {
    (res.json('message').startsWith('over your limit') ? m[group].limited : m[group].full).add(1);
    return null;
  }
  if (!check(res, { 'run started': (r) => r.status === 202 })) {
    return null;
  }
  m[group].accepted.add(1);
  return { chatId, runId: res.json('runId'), params };
}

// Real users do not send in step with each other. Without this, both groups arrive on the same
// 333 ms beat, and whichever is a few ms faster always wins the "flat" bucket.
function jitter() {
  sleep(Math.random() * 0.3);
}

export function heavy() {
  jitter();
  const i = exec.scenario.iterationInTest;
  send('heavy', `heavy-${i % 3}`, HEAVY_PROMPTS[i % 3]);
}

export function light() {
  jitter();
  const i = exec.scenario.iterationInTest;
  const t0 = Date.now();
  const run = send('light', `light-${i % 30}`, LIGHT_PROMPTS[i % LIGHT_PROMPTS.length]);
  if (run === null) {
    return;
  }
  const askedAt = Date.now();
  const res = http.get(`${BASE}/runs/${run.runId}/stream`, run.params);
  check(res, { 'stream 200': (r) => r.status === 200 });
  lightFirstWord.add(askedAt - t0 + res.timings.waiting); // nothing is sent before the first token

  // The invariant: ended "done", and exactly the answer saved in Postgres.
  const tokens = res.body.split('\n\n').filter((e) => e.startsWith('id: '))
    .map((e) => e.slice(e.indexOf('data: ') + 6));
  const done = res.body.includes('event: done');
  const answer = done ? http.get(`${BASE}/chats/${run.chatId}/messages`, run.params).json('items')
    .filter((x) => x.role === 'assistant')[0] : undefined;
  if (!check(tokens, { 'ended done, same as the saved answer': () => answer !== undefined && tokens.join(' ') === answer.content })) {
    brokenAnswers.add(1);
  }
}

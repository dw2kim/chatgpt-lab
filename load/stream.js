// Step 4: how fast does the first word arrive, by SSE vs by polling?
//
//   TRANSPORT=sse              follow GET /runs/{id}/stream (one request, held open)
//   TRANSPORT=poll POLL_MS=300 ask GET /runs/{id}/tokens?after=N every POLL_MS ms
//                              (step 4 only: the polling endpoint was removed in step 5)
//   MODE=burst USERS=20        everyone sends one prompt at the same moment (default)
//   MODE=steady RATE=6         RATE new prompts per second for 60 s (as in step 3)
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=sse grafana/k6 run -q - < load/stream.js
// Linux: docker run --rm -i --network host -e TRANSPORT=sse grafana/k6 run -q - < load/stream.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const TRANSPORT = __ENV.TRANSPORT || 'sse';
const POLL_MS = Number(__ENV.POLL_MS || 300);
const MODE = __ENV.MODE || 'burst';
const USERS = Number(__ENV.USERS || 20);
const RATE = Number(__ENV.RATE || 6);

const timeToFirstWord = new Trend('time_to_first_word', true); // from "send" to the first token
const wholeAnswer = new Trend('whole_answer', true);          // from "send" to the last token
const requestsPerAnswer = new Trend('requests_per_answer');   // after the POST
const tokensPerResponse = new Trend('tokens_per_response');   // polling: how lumpy
const emptyPolls = new Counter('empty_polls');                // polling: asked, got nothing
const brokenAnswers = new Counter('broken_answers');          // tokens missing, repeated or out of order

export const options = {
  scenarios: MODE === 'steady'
    ? { steady: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: '60s',
                  preAllocatedVUs: 300, maxVUs: 1000, gracefulStop: '5m' } }
    : { burst: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' } },
  thresholds: {
    time_to_first_word: ['p(95)<500'], // the design's target
    broken_answers: ['count==0'],      // the invariant: every token, in order, once
    http_req_failed: ['rate==0'],      // if this fails, the numbers mean nothing
  },
  summaryTrendStats: ['min', 'med', 'p(95)', 'max'],
};

export default function () {
  const params = { headers: { 'X-User-Id': `load-${exec.vu.idInTest}-${exec.scenario.iterationInTest}`,
                              'Content-Type': 'application/json' }, timeout: '300s' };

  const chat = http.post(`${BASE}/chats`, null, params);
  if (!check(chat, { 'chat created': (r) => r.status === 201 })) {
    return; // app not reachable?
  }
  const content = `question number ${exec.scenario.iterationInTest} from a load test`;
  const t0 = Date.now();
  const sent = http.post(`${BASE}/chats/${chat.json('chatId')}/messages`, JSON.stringify({ content }), params);
  if (!check(sent, { 'run started': (r) => r.status === 202 })) {
    return;
  }
  const runId = sent.json('runId');

  const tokens = TRANSPORT === 'poll' ? viaPolling(runId, params, t0) : viaSse(runId, params, t0);
  wholeAnswer.add(Date.now() - t0);

  // Expect exactly the answer saved in Postgres (the record): nothing missing, repeated or
  // out of order. (Not "w001 w002 ...": with LAB_INFERENCE_WORDS=text the words are text.)
  const saved = http.get(`${BASE}/chats/${chat.json('chatId')}/messages`, params).json('items')
    .filter((m) => m.role === 'assistant')[0];
  const inOrder = tokens.length > 0 && saved !== undefined && tokens.join(' ') === saved.content;
  if (!check(tokens, { 'every token, in order': () => inOrder })) {
    brokenAnswers.add(1);
  }
}

// One request. The server writes each token as it is made. k6 hands us the body at the end,
// but "waiting" (time to the first byte) tells us when the first token arrived: the server
// sends nothing, not even headers, before the first token.
function viaSse(runId, params, t0) {
  const askedAt = Date.now();
  const res = http.get(`${BASE}/runs/${runId}/stream`, params);
  check(res, { 'stream 200': (r) => r.status === 200 });
  timeToFirstWord.add(askedAt - t0 + res.timings.waiting);
  requestsPerAnswer.add(1);
  return res.body.split('\n\n').filter((e) => e.startsWith('id: '))
    .map((e) => e.slice(e.indexOf('data: ') + 6));
}

// Ask, sleep, ask again. Tokens made just after a poll wait for the next one.
function viaPolling(runId, params, t0) {
  const tokens = [];
  let after = 0;
  let requests = 0;
  for (;;) {
    const res = http.get(`${BASE}/runs/${runId}/tokens?after=${after}`, params);
    requests++;
    if (!check(res, { 'poll 200': (r) => r.status === 200 })) {
      break;
    }
    const got = res.json('tokens');
    if (got.length === 0) {
      emptyPolls.add(1);
    } else {
      if (tokens.length === 0) {
        timeToFirstWord.add(Date.now() - t0);
      }
      tokensPerResponse.add(got.length);
      tokens.push(...got);
    }
    after = res.json('next');
    if (res.json('status') !== 'running') {
      break;
    }
    sleep(POLL_MS / 1000);
  }
  requestsPerAnswer.add(requests);
  return tokens;
}

// Step 9: does pressing stop give the GPU back? USERS users send at once, each prompt picked
// for a long answer (190+ tokens, about 10 s on a GPU slot); there are 20 slots, so the second
// half waits for the first half.
//
//   MODE=finish   everyone reads the whole answer (default)
//   MODE=stop     everyone presses stop after STOP_AFTER words (default 40, about 2 s)
//   USERS=40
//
// In stop mode a user reads the stream in short pieces (dropAfterMs, step 5) to count words as
// they come; then POST /runs/{id}/cancel, then reads on until the stream ends.
// Checked every time: what the user saw is exactly the answer saved in Postgres.
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/cancel.js
// Linux: docker run --rm -i --network host grafana/k6 run -q - < load/cancel.js
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const MODE = __ENV.MODE || 'finish';
const USERS = Number(__ENV.USERS || 40);
const STOP_AFTER = Number(__ENV.STOP_AFTER || 40);

const firstWord = new Trend('time_to_first_word', true);
const allWords = new Trend('time_to_last_word', true); // when the stream ended, from the send
const stopToEnd = new Trend('stop_to_end', true); // stop mode: from pressing stop to "cancelled"
const wordsAfterStop = new Trend('words_after_stop'); // stop mode: words that came after stop
const gpuWords = new Counter('gpu_words'); // every word a GPU made, for every user
const refused = new Counter('refused_429');
const broken = new Counter('broken_answers'); // shown != saved, or no end event

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 429));

export const options = {
  scenarios: { burst: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' } },
};

// The fake model's answer length: 20 + (Java's String.hashCode of the prompt) mod 181.
function answerLength(text) {
  let h = 0;
  for (let i = 0; i < text.length; i++) {
    h = (Math.imul(31, h) + text.charCodeAt(i)) | 0;
  }
  return 20 + (((h % 181) + 181) % 181);
}

// The nth prompt (one per user) with a 190+ token answer. A new chat's prompt is "user: ...".
function longPrompt(nth) {
  let found = 0;
  for (let i = 0; ; i++) {
    const p = `tell me a long story ${i}`;
    if (answerLength(`user: ${p}`) >= 190 && found++ === nth) {
      return p;
    }
  }
}

function tokensOf(body) {
  return body.split('\n\n').filter((e) => e.startsWith('id: '))
    .map((e) => e.slice(e.indexOf('data: ') + 6));
}

function endOf(body) {
  const m = body.match(/event: (\w+)/);
  return m ? m[1] : null;
}

export default function () {
  const vu = exec.vu.idInTest;
  const params = { headers: { 'X-User-Id': `cancel-${vu}`, 'Content-Type': 'application/json' }, timeout: '120s' };
  const chatId = http.post(`${BASE}/chats`, null, params).json('chatId');
  const t0 = Date.now();
  const sent = http.post(`${BASE}/chats/${chatId}/messages`,
    JSON.stringify({ content: longPrompt(vu - 1) }), params);
  if (sent.status === 429) {
    refused.add(1);
    return;
  }
  const runId = sent.json('runId');
  const url = `${BASE}/runs/${runId}/stream`;
  const shown = [];
  let end = null;

  // Read until STOP_AFTER words (stop mode), or the end. Pieces of ~1 s at most.
  while (end === null && (MODE !== 'stop' || shown.length < STOP_AFTER)) {
    const askedAt = Date.now();
    const piece = http.get(MODE === 'stop' ? `${url}?dropAfterMs=200` : url,
      { headers: { ...params.headers, 'Last-Event-ID': String(shown.length) }, timeout: '120s' });
    const tokens = tokensOf(piece.body);
    if (shown.length === 0 && tokens.length > 0) {
      firstWord.add(askedAt - t0 + piece.timings.waiting);
    }
    shown.push(...tokens);
    end = endOf(piece.body);
  }

  if (end === null) { // stop mode: press stop, then read what is left
    const stopAt = Date.now();
    const before = shown.length;
    check(http.post(`${BASE}/runs/${runId}/cancel`, null, params), { 'cancel 202': (r) => r.status === 202 });
    const rest = http.get(url, { headers: { ...params.headers, 'Last-Event-ID': String(shown.length) }, timeout: '120s' });
    shown.push(...tokensOf(rest.body));
    end = endOf(rest.body);
    stopToEnd.add(Date.now() - stopAt);
    wordsAfterStop.add(shown.length - before);
  }
  allWords.add(Date.now() - t0);
  gpuWords.add(shown.length);

  // The invariant: what was shown is exactly the saved answer (whole, or cut short by stop).
  const saved = http.get(`${BASE}/chats/${chatId}/messages`, params).json('items')
    .filter((m) => m.role === 'assistant')[0];
  const ok = end === (MODE === 'stop' ? 'cancelled' : 'done') && saved !== undefined
    && saved.content === shown.join(' ');
  if (!check(shown, { 'ended as expected, same as the saved answer': () => ok })) {
    broken.add(1);
  }
}

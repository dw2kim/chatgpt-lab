// Step 5: drop the connection in the middle of every answer, reconnect, and count the tokens
// that went missing or came twice. Run it once with the Redis Stream, once with Pub/Sub.
//
//   USERS=20        prompts sent at the same moment (default 20: enough GPU slots)
//   DROP_MS=1000    the server ends each stream response after about this long (?dropAfterMs)
//   PAUSE_MS=1000   wait this long before reconnecting (a browser's EventSource waits ~3 s)
//   BASE_URL=a,b    one or more app instances, comma separated: each request goes to the
//                   next one in turn, so a reconnect lands on another instance
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/reconnect.js
// Linux: docker run --rm -i --network host grafana/k6 run -q - < load/reconnect.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const URLS = (__ENV.BASE_URL || 'http://localhost:8080').split(',');
const USERS = Number(__ENV.USERS || 20);
const DROP_MS = Number(__ENV.DROP_MS || 1000);
const PAUSE_MS = Number(__ENV.PAUSE_MS || 1000);

const answerTokens = new Counter('answer_tokens');       // tokens in the saved answers (Postgres)
const missingTokens = new Counter('missing_tokens');     // in the saved answer, never shown
const repeatedTokens = new Counter('repeated_tokens');   // shown more than once
const brokenAnswers = new Counter('broken_answers');     // shown != saved
const reconnects = new Trend('reconnects_per_answer');

export const options = {
  scenarios: { burst: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' } },
  thresholds: {
    broken_answers: ['count==0'],   // the invariant: every token, in order, once
    http_req_failed: ['rate==0'],   // if this fails, the numbers mean nothing
  },
  summaryTrendStats: ['min', 'med', 'p(95)', 'max'],
};

let turn = 0; // per user (each VU has its own copy)
function base() {
  return URLS[turn++ % URLS.length];
}

export default function () {
  turn = exec.vu.idInTest; // spread the users over the instances
  const params = { headers: { 'X-User-Id': `load-${exec.vu.idInTest}`, 'Content-Type': 'application/json' },
                   timeout: '300s' };

  const chat = http.post(`${base()}/chats`, null, params);
  if (!check(chat, { 'chat created': (r) => r.status === 201 })) {
    return; // app not reachable?
  }
  const chatId = chat.json('chatId');
  const sent = http.post(`${base()}/chats/${chatId}/messages`,
    JSON.stringify({ content: `reconnect test ${exec.vu.idInTest}` }), params);
  if (!check(sent, { 'run started': (r) => r.status === 202 })) {
    return;
  }
  const runId = sent.json('runId');

  // Follow the run like a browser: on every drop, wait, then reconnect with the last id seen.
  const shown = [];   // the words, in the order shown
  const shownIds = []; // their SSE ids: a word like "the" can come twice in an answer, an id not
  let lastId = 0;
  let connections = 0;
  for (;;) {
    connections++;
    const res = http.get(`${base()}/runs/${runId}/stream?dropAfterMs=${DROP_MS}`,
      { headers: { ...params.headers, 'Last-Event-ID': String(lastId) }, timeout: '300s' });
    let ended = false;
    for (const event of res.body.split('\n\n')) {
      if (event.startsWith('id: ')) {
        lastId = Number(event.substring(4, event.indexOf('\n')));
        shown.push(event.substring(event.indexOf('data: ') + 6));
        shownIds.push(lastId);
      } else if (event.startsWith('event: ')) {
        ended = true;
      }
    }
    if (ended) {
      break;
    }
    sleep(PAUSE_MS / 1000);
  }
  reconnects.add(connections - 1);

  // Compare with the answer saved in Postgres (the record).
  const messages = http.get(`${base()}/chats/${chatId}/messages`, params).json('items');
  const saved = messages.filter((m) => m.role === 'assistant')[0].content.split(' ');
  const shownOnce = new Set(shownIds);
  answerTokens.add(saved.length);
  missingTokens.add(saved.filter((t, i) => !shownOnce.has(i + 1)).length);
  repeatedTokens.add(shownIds.length - shownOnce.size);
  if (shown.join(' ') !== saved.join(' ')) {
    brokenAnswers.add(1);
  }
}

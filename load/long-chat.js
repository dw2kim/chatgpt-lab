// Step 8: one user, one chat, TURNS turns, one after the other (not a load test: one user).
// Run it once per context option (lab.chat.context = replay | truncate | summary), then read
// what each turn cost from Postgres (runs.input_tokens, runs.cached_tokens): see the notes.
//
//   TURNS=50          turns to send
//   USER_ID=long-chat the X-User-Id (each run makes a new chat for this user)
//
// Turn 1 holds two facts ("my name is Daewon and my favorite number is 42"); after the last
// turn, read the model's last prompt in Redis to see which ones it still had.
// A 413 ("chat too long for the model") ends the chat: every later turn would be longer still.
//
// Mac:   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/long-chat.js
// Linux: docker run --rm -i --network host grafana/k6 run -q - < load/long-chat.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Gauge } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const TURNS = Number(__ENV.TURNS || 50);
const USER = __ENV.USER_ID || 'long-chat';

const turnsDone = new Counter('turns_done');
const turnsBroken = new Counter('turns_broken'); // accepted, but the stream did not end "done"
const firstRefusedTurn = new Gauge('first_413_turn'); // 0: never refused

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 413));

export const options = { vus: 1, iterations: 1 };

export default function () {
  const params = { headers: { 'X-User-Id': USER, 'Content-Type': 'application/json' }, timeout: '120s' };
  const chatId = http.post(`${BASE}/chats`, null, params).json('chatId');
  firstRefusedTurn.add(0);

  for (let turn = 1; turn <= TURNS; turn++) {
    const content = turn === 1
      ? 'my name is Daewon and my favorite number is 42'
      : `question ${turn}: tell me more about part ${turn} of the plan`;
    const sent = http.post(`${BASE}/chats/${chatId}/messages`, JSON.stringify({ content }), params);
    if (sent.status === 413) {
      firstRefusedTurn.add(turn);
      console.log(`chat ${chatId}, turn ${turn}: ${sent.json('message')}`);
      return;
    }
    if (!check(sent, { 'run started': (r) => r.status === 202 })) {
      return;
    }
    // Wait for the whole answer before the next turn, as a person would.
    const res = http.get(`${BASE}/runs/${sent.json('runId')}/stream`, params);
    if (check(res, { 'ended done': (r) => r.body.includes('event: done') })) {
      turnsDone.add(1);
    } else {
      turnsBroken.add(1);
    }
  }
  console.log(`chat ${chatId}: all ${TURNS} turns answered`);
}

# CLAUDE.md

Guidance for Claude (and humans) working in this repo.

## What this repo is

A **learning lab**, not a product. It answers one question:
*Many people chat at once, GPUs are few and expensive, and an answer takes seconds: how do you
get every token to the right user, in order, even when connections drop and the GPUs are full?*

The design follows the Hello Interview "Design ChatGPT" breakdown (Evan King):
https://www.hellointerview.com/learn/system-design/problem-breakdowns/chatgpt
The original (a PDF export, `source/Design_ChatGPT.pdf`) is kept locally in `source/`, which is
git-ignored: **never commit it or copy it**. Our own summary of that design lives in
[`docs/design/`](docs/design/) and is the **source of truth** for what we build. If code and design disagree, fix one of them in the same change and
say which.

## How the design is approached (the framework)

Every piece of work follows the same order. Don't skip ahead.

1. **Requirements** - functional ("users can...") and non-functional ("the system should..."),
   top 3 only, the rest written down as *below the line*. -> `docs/design/01-requirements.md`
2. **Core entities** - the nouns. -> `docs/design/02-core-entities.md`
3. **API** - the smallest interface that meets the requirements. -> `docs/design/03-api.md`
4. **High-level design** - satisfy each functional requirement one by one, simplest thing
   that works. -> `docs/design/04-high-level-design.md`
5. **Deep dives** - use the non-functional requirements to find what breaks, then compare
   bad / good / great options with numbers. -> `docs/design/05-deep-dives.md`

The mapping from lab steps to these stages is in `docs/design/00-approach.md`.

## The invariant

**A run produces exactly one assistant message (none if cancelled before its first token), and the user sees its tokens in order, with
no gaps and no repeats, even across reconnects and Chat Service restarts**, or demonstrably break on purpose in the "break it" step. PostgreSQL is the
source of truth; anything in Redis is an optimization or short-lived state, never the record.

## How Daewon wants to work

- Slow and small: one idea per step. **Never start the next step unless asked.**
- Short chat messages. No long walkthroughs unless asked.
- Daewon runs things himself; give the exact commands. In step notes, "How to run it" says
  for every command which terminal (Terminal 1 = app, Terminal 2 = the rest), which folder
  and branch, and what output to expect. Run the steps yourself first so the expected
  output is real. One command per code block.
- End every step with three bullets: "What to understand".
- Step questions are **multiple choice** (A-D, one correct answer), never free-text. Each one
  has a folded `<details>` "Answer" that names the correct letter and says why the others are
  wrong.
- Keep the app tiny: few tables, few endpoints, no login, no tenants.
- Plain ASCII in docs; short sentences.
- **Branch names say what the change is:** `step-NN-<slug>` for a step (e.g. `step-05-holds`),
  `chore/<what>` or `fix/<what>` otherwise. Never a random name.
- Never paste or commit secrets (access keys, passwords). Cloud costs: say the price first;
  free plans by default.

## How to work in this repo

- **One idea per step.** A step adds the minimum code to show its idea. No speculative
  features, no frameworks the step does not need.
- **The user is learning.** Explain *why*, show the numbers, keep code short and readable.
  Prefer a small script the user can run and read over a clever abstraction.
- **Measure, don't claim.** Concurrency and speed claims need a load script and a result
  table (e.g. "200 users, 20 items -> 20 sold, 180 rejected, p95 = ...").
- **Every step ends with notes** in `docs/steps/step-NN-<slug>.md` using
  `docs/steps/_template.md`. Update the status column in `README.md`.
- **Decisions get a short ADR** in `docs/decisions/` (template: `docs/decisions/_template.md`)
  when we pick between real alternatives.
- **Keep vocabulary consistent** with the design docs. Entities: User, Chat, Message, Run.
  Message role: `user`, `assistant`. Run status: `queued`, `streaming`, `done`, `cancelled`,
  `failed`. User tier: `free`, `plus`, `pro`. The caller is named by the `X-User-Id` header.

## Scope

In scope (above the line): send a prompt and get an answer; list past chats and resume one with
context; streaming, reconnect, GPU queue, fair sharing, long-chat cost, cancel (see
`docs/design/00-approach.md`).

Out of scope unless a step says otherwise: editing or branching messages, image / audio /
video, sharing, tools and web browsing, full-text search, login, content moderation, training
or running a real model, plus real payments, GDPR, backups,
multi-region.

Deploy (not a step): Render free plans (`render.yaml`, `docs/deploy.md`) or AWS with Terraform
(`infra/aws/`, `docs/deploy-aws.md`). The live site's backend is a Raspberry Pi behind a
Cloudflare Tunnel (`deploy/pi/`, `docs/deploy-pi.md`, ADR-0012). Same image and env vars (`DB_HOST`, `DB_PORT`,
`DB_NAME`, `DB_USER`, `DB_PASSWORD`, `REDIS_URL`, `PORT`) with laptop defaults. CI runs tests,
the image build and `terraform validate` on every PR; keep it green. Never commit Terraform
state; do commit `.terraform.lock.hcl`. Never run load tests against the cloud.

## Tech stack

| Design component | In this lab |
| --- | --- |
| Database | PostgreSQL 17 in Docker |
| Cache / short-lived state | Redis 7 in Docker, memory only |
| Services | Packages in **one** Spring Boot app (separate services only if a step needs it) |
| Inference Service (GPU workers) | A **fake model** in `lab.inference`: first token after 200 ms, then 1 per 50 ms, with N "GPU slots" |
| Chat Service | Package `lab.chat`: chats, messages, runs, context loading |
| Token stream (step 5) | Redis Stream (and Pub/Sub, to break it on purpose) |
| Request queue (step 6) | Redis |
| Rate limiter (step 7) | Redis token bucket inside the Chat Service |
| Long-chat context (step 8) | `ContextBuilder` in the Chat Service; summaries in Postgres, a fake summarizer in `lab.inference` |
| API gateway / load balancer / CDN | Out of scope; mentioned in notes only |
| Web client | `web/`: Vite + React + TypeScript, dev server proxies to :8080 (ADR-0006) |

**Application:**

- **Java 25 (LTS) + Spring Boot 4.1.x** (Spring MVC), built with **Maven** and its wrapper.
- **Plain SQL through `JdbcClient`, no JPA.** The SQL is the lesson, so keep it visible.
  Keep transactions short and explicit with `@Transactional`; never hold one open across a
  user's think time.
- **Flyway** migrations in `src/main/resources/db/migration`; each step adds its own
  `V<n>__<what>.sql` and never edits an old one.
- **Spring Data Redis** when a step needs Redis.
- **Tests:** JUnit 5 + Testcontainers (real Postgres/Redis). Concurrency tests assert the
  invariant, not timings.
- **Load tests:** k6 scripts in `load/`, run via Docker so nothing extra is installed.

Layout: one package per service idea under `src/main/java/lab/`: `lab.inference` (the fake
model) and `lab.chat` (the Chat Service).

**Web client (`web/`):** a companion, not the lesson. Each backend step may get a small web
part in the same branch and notes ("Web" section, Terminal 3 = `web/`). The web part follows
its backend step, never leads it, and never needs a backend change of its own. Step 05w
caught up on steps 2-5.

## Commands

```bash
docker compose up -d          # Postgres 17 :5432 (lab/lab/lab), Redis 7 :6379
./mvnw spring-boot:run        # run the app on :8080
./mvnw test                   # tests; start their own Postgres and Redis via Testcontainers
docker compose down -v        # stop and wipe the database
docker build -t lab .         # the image Render and AWS run
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run - < load/smoke.js   # Mac
docker run --rm -i --network host grafana/k6 run - < load/smoke.js                                   # Linux
terraform -chdir=infra/aws apply   # AWS (docs/deploy-aws.md); terraform -chdir=infra/aws destroy to stop the bill
```

Steps add their own commands here, one line each with a short comment.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'   # step 2: new chat -> {"chatId":1}
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"hi"}'   # step 2: send, wait for the whole answer
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/break-it.js   # step 3: 200 users at once (Mac)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=steady -e RATE=6 grafana/k6 run -q - < load/break-it.js     # step 3: 6 prompts/s for 60 s, over capacity (Mac)
docker run --rm -i --network host -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/break-it.js   # step 3: same on Linux (step 3's sync API only)
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon'   # step 4: follow run 1's tokens (SSE)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=sse -e USERS=20 grafana/k6 run -q - < load/stream.js   # step 4: SSE (TRANSPORT=poll: step 4 branch only); MODE=steady RATE=6 as in step 3
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon' -H 'Last-Event-ID: 36'   # step 5: resume after token 36
LAB_CHAT_TOKEN_CHANNEL=pubsub ./mvnw spring-boot:run   # step 5: Pub/Sub instead of the Redis Stream (break it)
PORT=8081 ./mvnw spring-boot:run   # step 5: a second instance (Terminal 3)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/reconnect.js   # step 5: drop every stream, count missing tokens; BASE_URL=a,b for two instances
npm --prefix web install   # step 5w: once, the web client's packages
npm --prefix web run dev   # step 5w: web client on :5173 (Terminal 3), needs the app on :8080
LAB_CHAT_QUEUE=none ./mvnw spring-boot:run   # step 6: no queue (as in steps 2-5); also queue | bounded (default)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js   # step 6: first word and 429s; MODE=steady RATE=6 too
LAB_CHAT_LIMIT=flat ./mvnw spring-boot:run   # step 7: also none | per-user | budget (default)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js   # step 7: 3 heavy users vs 30 light ones, 60 s
LAB_CHAT_CONTEXT=replay LAB_INFERENCE_CONTEXT_WINDOW=4096 LAB_CHAT_LIMIT=none LAB_INFERENCE_PER_TOKEN_MS=5 ./mvnw spring-boot:run   # step 8: also truncate | summary (default)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/long-chat.js   # step 8: one chat, 50 turns; then read runs.input_tokens / cached_tokens
curl -s -X POST localhost:8080/runs/1/cancel -H 'X-User-Id: daewon'   # step 9: stop run 1 -> cancelled (queued) or cancelling (streaming)
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=stop grafana/k6 run -q - < load/cancel.js   # step 9: 40 users press stop after 40 words; MODE=finish to compare
API_URL=http://localhost:8081 npm --prefix web run dev   # step 8w: web client against another instance (default :8080)
LAB_INFERENCE_WORDS=text ./mvnw spring-boot:run   # answers as text, as in the live demo (ADR-0011); default numbered
```

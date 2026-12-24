# ChatGPT lab

Learning how to design ChatGPT by **building and measuring it**, step by step: the paper
design first, then a naive app, then break it under load, then fix it several ways and
compare the numbers. The model is a fake one: the lab is about the serving system around it.

The hard question: many people chat at once, GPUs are few and expensive, and an answer takes
seconds. How do you get every token to the right user, in order, even when connections drop
and the GPUs are full?

Design source: Hello Interview, [Design ChatGPT](https://www.hellointerview.com/learn/system-design/problem-breakdowns/chatgpt).
Our summary is in [`docs/design/`](docs/design/). Made from the template at
[ticketmaster-lab](https://github.com/dw2kim/ticketmaster-lab) (method in [`KICKOFF.md`](KICKOFF.md)).

## Steps

The plan (details in [`docs/design/00-approach.md`](docs/design/00-approach.md)):

| # | Step | You do | Status |
| --- | --- | --- | --- |
| 1 | [The problem, on paper](docs/steps/step-01-the-problem.md) (no code) | Read, answer 3 questions | Done |
| 2 | [The naive app](docs/steps/step-02-naive-app.md): synchronous, fake model | Send a prompt, see it work | Done |
| 3 | [Break it](docs/steps/step-03-break-it.md): blank screen and overload | Run the load test, count what went wrong | Done |
| 4 | [Stream tokens](docs/steps/step-04-streaming.md): polling vs SSE | Run each, compare TTFT | Done |
| 5 | [Survive reconnects](docs/steps/step-05-reconnect.md): Pub/Sub vs Redis Stream | Drop the connection, count missing tokens | Done |
| 5w | [Web client](docs/steps/step-05w-web-client.md): see steps 2-5 in a browser | Stream, drop, break it with Pub/Sub | Done |
| 6 | [Queue the GPUs](docs/steps/step-06-queue.md): none / queue / bounded | Run each at 200 users on 20 slots | Done |
| 7 | [Fair sharing](docs/steps/step-07-fair-sharing.md): flat / per-user / token budget | Heavy users vs many light ones | Done |
| 7b | Tier priority: the queue takes paid before free | Free vs Pro wait when the GPUs are full | To do |
| 8 | [Long chats](docs/steps/step-08-long-chats.md): replay / truncate / rolling summary | Compare input tokens over 50 turns | Done |
| 8w | [Long chats in the browser](docs/steps/step-08w-long-chats-web.md): Fill N turns, see 413 vs summary | Replay refused at turn 40, summary does 50 | Done |
| 9 | [Cancel a run](docs/steps/step-09-cancel.md) | Stop a run, see the slot freed | Done |
| 9w | [Stop in the browser](docs/steps/step-09w-cancel-web.md): a Stop button, plus web review fixes | Stop running and waiting answers, leave and come back | Ready to review |

Each step: one idea, short notes in `docs/steps/`, and three "what to understand" bullets.

## What is already here

| Piece | Where |
| --- | --- |
| The framework (requirements, entities, API, high-level design, deep dives) | [`docs/design/`](docs/design/) (our summary of the source) |
| Working rules for Claude and humans | [`CLAUDE.md`](CLAUDE.md) |
| Step and decision templates | [`docs/steps/_template.md`](docs/steps/_template.md), [`docs/decisions/_template.md`](docs/decisions/_template.md) |
| The Spring Boot app (fake model + chat API), Postgres + Redis, Flyway, Testcontainers | `src/`, `compose.yaml` |
| Web client (Vite + React), a companion to the steps | [`web/`](web/) |
| k6 smoke test | [`load/smoke.js`](load/smoke.js) |
| Dockerfile, CI (tests + image + Terraform) | `Dockerfile`, `.github/workflows/ci.yml` |
| Deploy: Render (free), AWS (Terraform) and Raspberry Pi | [`docs/deploy.md`](docs/deploy.md), [`docs/deploy-aws.md`](docs/deploy-aws.md), [`docs/deploy-pi.md`](docs/deploy-pi.md) |

## Run the app

Terminal 1, in this folder:

```bash
docker compose up -d
```

```bash
./mvnw spring-boot:run
```

Terminal 2:

```bash
curl -s localhost:8080/actuator/health
```

You should see `{"status":"UP",...}`. To use the chat API, follow the latest step note in
[`docs/steps/`](docs/steps/).

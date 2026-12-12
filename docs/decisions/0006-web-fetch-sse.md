# ADR-0006: The web client reads SSE with fetch(), not EventSource

- **Status:** accepted
- **Date:** 2026-12-11
- **Step:** 05w

## Context

The web client (`web/`) follows a run's tokens on `GET /runs/{id}/stream` (ADR-0004). Every
call must carry the `X-User-Id` header (no login in this lab). The browser's `EventSource`
cannot send custom headers.

## Options

| Option | Pros | Cons |
| --- | --- | --- |
| `EventSource` + user id in the query (`?userId=`) | Reconnect and `Last-Event-ID` for free | Backend change only for the browser; the id lands in URLs and logs |
| `EventSource` + a cookie | Standard way real sites do it | Needs a login/session step: out of scope |
| `fetch()` + read the body ourselves | No backend change; we see and control the reconnect | ~40 lines to parse SSE and reconnect by hand |

## Decision

`fetch()` and a stream reader (`web/src/sse.ts`). The backend stays as it is, and the
reconnect that step 5 is about is visible code: keep the last id, wait, send
`Last-Event-ID`. Numbers in `docs/steps/step-05w-web-client.md`.

## Consequences

We own the parsing (only `id:`, `event:`, `data:` single lines, which is all the server sends)
and the reconnect pause. A real product would use cookies and could go back to `EventSource`.

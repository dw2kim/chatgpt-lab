// Follow a run's tokens over SSE (GET /runs/{runId}/stream), and survive dropped connections.
//
// Why not the browser's EventSource? It cannot send custom headers, so it cannot send
// X-User-Id (ADR-0006). So we read the SSE text ourselves with fetch() and a stream reader.
// That also means we do what EventSource would do on a drop: reconnect and send the last
// token number we saw in the Last-Event-ID header (step 5).
//
// While reading we check the invariant in the browser: token numbers must go 1, 2, 3, ...
// A jump (5 -> 8) is a gap; a number we already have is a repeat.

export type StreamStats = {
  tokens: number
  reconnects: number
  gaps: number // tokens we never got
  repeats: number // tokens we got twice (we drop the second copy)
}

const RECONNECT_PAUSE_MS = 1000

type Options = {
  userId: string
  runId: number
  dropAfterMs?: number // lab only: ask the server to cut each response after this many ms
  onToken: (token: string, stats: StreamStats) => void
  onStats: (stats: StreamStats) => void
  signal?: AbortSignal
}

/** Resolves with the end status ("done", "failed", "cancelled") once the run has ended. */
export async function followRun(o: Options): Promise<string> {
  const stats: StreamStats = { tokens: 0, reconnects: 0, gaps: 0, repeats: 0 }
  let lastId = 0

  for (;;) {
    const url = `/runs/${o.runId}/stream` + (o.dropAfterMs ? `?dropAfterMs=${o.dropAfterMs}` : '')
    const res = await fetch(url, {
      headers: { 'X-User-Id': o.userId, 'Last-Event-ID': String(lastId) },
      signal: o.signal,
    })
    if (!res.ok || !res.body) throw new Error(`stream -> ${res.status}`)

    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader()
    let buffer = ''
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break // the connection ended before the run did: reconnect below
      buffer += value
      // One SSE event ends with a blank line. Keep any half event for the next chunk.
      const events = buffer.split('\n\n')
      buffer = events.pop()!
      for (const raw of events) {
        const ev = parseEvent(raw)
        if (ev.event) return ev.event // "done", "failed" or "cancelled"
        if (ev.id === undefined) continue
        if (ev.id <= lastId) {
          stats.repeats++
          continue
        }
        stats.gaps += ev.id - lastId - 1
        lastId = ev.id
        stats.tokens++
        o.onToken(ev.data, { ...stats })
      }
    }
    stats.reconnects++
    o.onStats({ ...stats })
    // Wait before reconnecting, as real clients do (EventSource waits about 3 s by default).
    // With Pub/Sub, every token sent during this pause is lost: that is the step 5 break.
    await new Promise((r) => setTimeout(r, RECONNECT_PAUSE_MS))
  }
}

function parseEvent(raw: string): { id?: number; event?: string; data: string } {
  const out: { id?: number; event?: string; data: string } = { data: '' }
  for (const line of raw.split('\n')) {
    if (line.startsWith('id: ')) out.id = Number(line.slice(4))
    else if (line.startsWith('event: ')) out.event = line.slice(7)
    else if (line.startsWith('data: ')) out.data = line.slice(6)
  }
  return out
}

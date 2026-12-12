import { StreamStats } from '../sse'

export type RunView = {
  runId: number
  status: string // streaming, done, failed, cancelled
  text: string[]
  stats: StreamStats
  ttftMs: number | null // time to first token, from pressing Send
  matches: boolean | null // shown text == saved answer (checked when the run ends)
}

// One line under the chat that shows the invariant: in order, no gaps, no repeats.
export default function RunStatus({ run }: { run: RunView }) {
  const s = run.stats
  const ok = s.gaps === 0 && s.repeats === 0
  return (
    <div className={`status ${ok ? 'ok' : 'bad'}`}>
      run {run.runId}: <b>{run.status}</b> · TTFT {run.ttftMs ?? '-'} ms · tokens {s.tokens} ·
      reconnects {s.reconnects} · gaps <b>{s.gaps}</b> · repeats <b>{s.repeats}</b>
      {run.matches !== null && <> · matches Postgres: <b>{run.matches ? 'yes' : 'NO'}</b></>}
    </div>
  )
}

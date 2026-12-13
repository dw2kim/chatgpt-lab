import { StreamStats } from '../sse'

export type RunView = {
  runId: number
  status: string // streaming, cancelling (Stop pressed), done, failed, cancelled
  text: string[]
  stats: StreamStats
  ttftMs: number | null // time to first token, from pressing Send
  matches: boolean | null // shown text == saved answer (checked when the run ends)
  // Step 9, set when Stop is pressed:
  wordsAtStop: number | null // words shown when Stop was pressed
  stoppedAt: number | null // performance.now() at Stop
  stopToEndMs: number | null // Stop -> "event: cancelled"
}

// One line under the chat that shows the invariant: in order, no gaps, no repeats.
export default function RunStatus({ run }: { run: RunView }) {
  const s = run.stats
  const ok = s.gaps === 0 && s.repeats === 0 && run.matches !== false
  return (
    <div className={`status ${ok ? 'ok' : 'bad'}`}>
      run {run.runId}: <b>{run.status}</b> · TTFT {run.ttftMs ?? '-'} ms · tokens {s.tokens} ·
      reconnects {s.reconnects} · gaps <b>{s.gaps}</b> · repeats <b>{s.repeats}</b>
      {run.wordsAtStop !== null && (
        <>
          {' '}· stop at word {run.wordsAtStop}, <b>+{s.tokens - run.wordsAtStop}</b> after
          {run.stopToEndMs !== null && <>, ended in {run.stopToEndMs} ms</>}
        </>
      )}
      {run.matches !== null && <> · matches Postgres: <b>{run.matches ? 'yes' : 'NO'}</b></>}
    </div>
  )
}

import { useEffect, useRef, useState } from 'react'
import { ApiError, Message, cancelRun, listMessages, sendMessage } from '../api'
import { followRun } from '../sse'
import RunStatus, { RunView } from './RunStatus'

type Props = { userId: string; chatId: number; onSent: () => void }

export default function ChatPane({ userId, chatId, onSent }: Props) {
  const [messages, setMessages] = useState<Message[]>([])
  const [draft, setDraft] = useState('')
  const [dropMs, setDropMs] = useState(0) // 0 = never drop
  const [run, setRun] = useState<RunView | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [filling, setFilling] = useState<string | null>(null) // "turn 7 of 25"
  // Between pressing Send and getting a runId back. Without it, Enter twice on a slow network
  // starts two runs.
  const [loadingMessages, setLoadingMessages] = useState(true)
  const [sending, setSending] = useState(false)
  const abort = useRef<AbortController | null>(null)
  // The run being shown. Both the token loop and the Stop button change it, so it lives in a
  // ref (always the latest) and is copied to state to draw it.
  const view = useRef<RunView | null>(null)
  const show = (change: Partial<RunView>) => setRun((view.current = { ...view.current!, ...change }))
  const live = run?.status === 'streaming' || run?.status === 'cancelling'
  const busy = live || sending || filling !== null

  useEffect(() => {
    listMessages(userId, chatId)
      .then(setMessages, (e) => setError(String(e)))
      .finally(() => setLoadingMessages(false))
    // Leaving the chat: stop reading the stream. This is NOT a stop: the run goes on (step 9).
    return () => abort.current?.abort()
  }, [userId, chatId])

  function sendDraft() {
    const content = draft.trim()
    if (!content || busy) return
    setDraft('')
    send(content, true)
  }

  // Step 8: make a long chat without typing 50 prompts. Each turn waits for the answer, as a
  // person would. Stops at the first refusal (413 "chat too long", 429), failed or stopped run.
  async function fill(turns: number) {
    for (let i = 1; i <= turns; i++) {
      setFilling(`turn ${i} of ${turns}`)
      const status = await send(`turn ${i}: my lucky number is ${i * 7}, please remember it for later`, false)
      if (status !== 'done') break
    }
    setFilling(null)
  }

  /** Resolves with the run's end status, or "refused" if the server said no. */
  async function send(content: string, typed: boolean): Promise<string> {
    setError(null)
    const started = performance.now()
    let runId: number
    setSending(true)
    try {
      runId = (await sendMessage(userId, chatId, content)).runId
    } catch (e) {
      // Nothing was saved (steps 6-8): show why, and put the prompt back to try again.
      setError(refusal(e))
      if (typed) setDraft(content)
      return 'refused'
    } finally {
      setSending(false)
    }
    onSent()
    setMessages((m) => [...m, local('user', content)])

    view.current = {
      runId, status: 'streaming', text: [], stats: { tokens: 0, reconnects: 0, gaps: 0, repeats: 0 },
      ttftMs: null, matches: null, wordsAtStop: null, stoppedAt: null, stopToEndMs: null,
    }
    show({})

    const reading = (abort.current = new AbortController())
    let status: string
    try {
      status = await followRun({
        userId,
        runId,
        dropAfterMs: dropMs || undefined,
        signal: reading.signal,
        onToken: (token, stats) =>
          show({
            text: [...view.current!.text, token],
            stats,
            ttftMs: view.current!.ttftMs ?? Math.round(performance.now() - started),
          }),
        onStats: (stats) => show({ stats }),
      })
    } catch (e) {
      // We left the chat: nothing to show. The run goes on without us (step 9).
      if (reading.signal.aborted) return 'left'
      setError(String(e)) // e.g. 404: not your run
      show({ status: 'lost' })
      return 'lost'
    }
    const { stoppedAt } = view.current!
    const stopToEndMs = stoppedAt === null ? null : Math.round(performance.now() - stoppedAt)

    // The run ended. Postgres is the record: does what we showed match what was saved?
    // Step 9: a stopped run keeps the words made so far; stopped while waiting, it has none ('').
    const saved = await listMessages(userId, chatId)
    const answer = saved.filter((m) => m.runId === runId).at(-1)?.content ?? ''
    show({ status, stopToEndMs, matches: answer === view.current!.text.join(' ') })
    setMessages(saved)
    return status
  }

  // Step 9: ask the server to stop. The stream goes on until the worker sees the stop (up to
  // 4 more words), then ends with "event: cancelled".
  async function stop() {
    if (view.current?.status !== 'streaming') return
    show({ status: 'cancelling', wordsAtStop: view.current.stats.tokens, stoppedAt: performance.now() })
    try {
      await cancelRun(userId, view.current.runId)
    } catch (e) {
      // 409: it ended just before the stop arrived. The stream says how it ended.
      setError(refusal(e))
    }
  }

  // While streaming, the saved assistant message is still empty: show the live text instead.
  const shown = messages.filter((m) => !(live && m.runId === run.runId))
  // Step 8: how big is this chat? "replay" sends all of it every turn.
  const chatTokens = messages.reduce((sum, m) => sum + m.tokenCount, 0)

  return (
    <div className="pane">
      <div className="messages">
        {loadingMessages ? (
          <p className="loading-hint">Loading messages…</p>
        ) : (
          shown.map((m) => (
            <div key={m.id} className={`msg ${m.role}`}>{m.content}</div>
          ))
        )}
        {live && <div className="msg assistant">{run.text.join(' ')}▍</div>}
      </div>
      {run && <RunStatus run={run} />}
      {error && <div className="status bad">{error}</div>}
      <div className="status">
        chat: {messages.length} messages · {chatTokens.toLocaleString()} tokens (replay sends all of
        them every turn){filling && <> · filling: {filling}</>}
      </div>
      <div className="composer">
        <textarea
          value={draft}
          placeholder="Send a message"
          onChange={(e) => setDraft(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey) {
              e.preventDefault()
              sendDraft()
            }
          }}
        />
        {live ? (
          <button onClick={stop} disabled={run.status === 'cancelling'} title="Step 9: POST /runs/{id}/cancel">
            Stop
          </button>
        ) : (
          <button onClick={sendDraft} disabled={busy}>Send</button>
        )}
        <label title="Lab only: the server cuts each stream after this many ms, the client reconnects">
          Drop every{' '}
          <select value={dropMs} onChange={(e) => setDropMs(Number(e.target.value))}>
            <option value={0}>never</option>
            <option value={300}>300 ms</option>
            <option value={1000}>1 s</option>
            <option value={3000}>3 s</option>
          </select>
        </label>
        <label title="Step 8: send this many prompts in a row, each after the last answer ends">
          Fill{' '}
          <select value="" disabled={busy} onChange={(e) => fill(Number(e.target.value))}>
            <option value="">-</option>
            <option value={10}>10 turns</option>
            <option value={25}>25 turns</option>
            <option value={50}>50 turns</option>
          </select>
        </label>
      </div>
    </div>
  )
}

// "refused, 413: chat too long ..." (Spring's message says why).
const refusal = (e: unknown) => (e instanceof ApiError ? `refused, ${e.status}: ${e.message}` : String(e))

function local(role: 'user' | 'assistant', content: string): Message {
  return { id: -Date.now(), chatId: 0, role, content, tokenCount: 0, runId: null, createdAt: '' }
}

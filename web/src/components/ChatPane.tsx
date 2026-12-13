import { useEffect, useRef, useState } from 'react'
import { ApiError, Message, listMessages, sendMessage } from '../api'
import { StreamStats, followRun } from '../sse'
import RunStatus, { RunView } from './RunStatus'

type Props = { userId: string; chatId: number; onSent: () => void }

export default function ChatPane({ userId, chatId, onSent }: Props) {
  const [messages, setMessages] = useState<Message[]>([])
  const [draft, setDraft] = useState('')
  const [dropMs, setDropMs] = useState(0) // 0 = never drop
  const [run, setRun] = useState<RunView | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [filling, setFilling] = useState<string | null>(null) // "turn 7 of 25"
  const abort = useRef<AbortController | null>(null)
  const busy = run?.status === 'streaming' || filling !== null

  useEffect(() => {
    listMessages(userId, chatId).then(setMessages)
    return () => abort.current?.abort() // leaving the chat: stop reading the stream
  }, [userId, chatId])

  function sendDraft() {
    const content = draft.trim()
    if (!content || busy) return
    setDraft('')
    send(content, true)
  }

  // Step 8: make a long chat without typing 50 prompts. Each turn waits for the answer, as a
  // person would. Stops at the first refusal (413 "chat too long", 429) or failed run.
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
    try {
      runId = (await sendMessage(userId, chatId, content)).runId
    } catch (e) {
      // Nothing was saved (steps 6-8): show why, and put the prompt back to try again.
      setError(e instanceof ApiError ? `${e.status}: ${e.message}` : String(e))
      if (typed) setDraft(content)
      return 'refused'
    }
    onSent()
    setMessages((m) => [...m, local('user', content)])

    const empty: StreamStats = { tokens: 0, reconnects: 0, gaps: 0, repeats: 0 }
    let view: RunView = { runId, status: 'streaming', text: [], stats: empty, ttftMs: null, matches: null }
    const show = (v: RunView) => setRun((view = v))
    show(view)

    abort.current = new AbortController()
    const status = await followRun({
      userId,
      runId,
      dropAfterMs: dropMs || undefined,
      signal: abort.current.signal,
      onToken: (token, stats) =>
        show({
          ...view,
          text: [...view.text, token],
          stats,
          ttftMs: view.ttftMs ?? Math.round(performance.now() - started),
        }),
      onStats: (stats) => show({ ...view, stats }),
    })

    // The run ended. Postgres is the record: does what we showed match what was saved?
    const saved = await listMessages(userId, chatId)
    const answer = saved.filter((m) => m.runId === runId).at(-1)?.content ?? ''
    show({ ...view, status, matches: answer === view.text.join(' ') })
    setMessages(saved)
    return status
  }

  // While streaming, the saved assistant message is still empty: show the live text instead.
  const shown = messages.filter((m) => !(run?.status === 'streaming' && m.runId === run.runId))
  // Step 8: how big is this chat? "replay" sends all of it every turn.
  const chatTokens = messages.reduce((sum, m) => sum + m.tokenCount, 0)

  return (
    <div className="pane">
      <div className="messages">
        {shown.map((m) => (
          <div key={m.id} className={`msg ${m.role}`}>{m.content}</div>
        ))}
        {run?.status === 'streaming' && <div className="msg assistant">{run.text.join(' ')}▍</div>}
      </div>
      {run && <RunStatus run={run} />}
      {error && <div className="status bad">refused, {error}</div>}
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
        <button onClick={sendDraft} disabled={busy}>Send</button>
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

function local(role: 'user' | 'assistant', content: string): Message {
  return { id: -Date.now(), chatId: 0, role, content, tokenCount: 0, runId: null, createdAt: '' }
}

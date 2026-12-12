import { useEffect, useRef, useState } from 'react'
import { Message, listMessages, sendMessage } from '../api'
import { StreamStats, followRun } from '../sse'
import RunStatus, { RunView } from './RunStatus'

type Props = { userId: string; chatId: number; onSent: () => void }

export default function ChatPane({ userId, chatId, onSent }: Props) {
  const [messages, setMessages] = useState<Message[]>([])
  const [draft, setDraft] = useState('')
  const [dropMs, setDropMs] = useState(0) // 0 = never drop
  const [run, setRun] = useState<RunView | null>(null)
  const abort = useRef<AbortController | null>(null)

  useEffect(() => {
    listMessages(userId, chatId).then((p) => setMessages(p.items))
    return () => abort.current?.abort() // leaving the chat: stop reading the stream
  }, [userId, chatId])

  async function send() {
    const content = draft.trim()
    if (!content || run?.status === 'streaming') return
    setDraft('')
    const started = performance.now()
    const { runId } = await sendMessage(userId, chatId, content)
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
    const saved = (await listMessages(userId, chatId)).items
    const answer = saved.filter((m) => m.runId === runId).at(-1)?.content ?? ''
    show({ ...view, status, matches: answer === view.text.join(' ') })
    setMessages(saved)
  }

  // While streaming, the saved assistant message is still empty: show the live text instead.
  const shown = messages.filter((m) => !(run?.status === 'streaming' && m.runId === run.runId))

  return (
    <div className="pane">
      <div className="messages">
        {shown.map((m) => (
          <div key={m.id} className={`msg ${m.role}`}>{m.content}</div>
        ))}
        {run?.status === 'streaming' && <div className="msg assistant">{run.text.join(' ')}▍</div>}
      </div>
      {run && <RunStatus run={run} />}
      <div className="composer">
        <textarea
          value={draft}
          placeholder="Send a message"
          onChange={(e) => setDraft(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey) {
              e.preventDefault()
              send()
            }
          }}
        />
        <button onClick={send} disabled={run?.status === 'streaming'}>Send</button>
        <label title="Lab only: the server cuts each stream after this many ms, the client reconnects">
          Drop every{' '}
          <select value={dropMs} onChange={(e) => setDropMs(Number(e.target.value))}>
            <option value={0}>never</option>
            <option value={300}>300 ms</option>
            <option value={1000}>1 s</option>
            <option value={3000}>3 s</option>
          </select>
        </label>
      </div>
    </div>
  )
}

function local(role: 'user' | 'assistant', content: string): Message {
  return { id: -Date.now(), chatId: 0, role, content, tokenCount: 0, runId: null, createdAt: '' }
}

import { useEffect, useRef, useState } from 'react'
import { ApiError, Chat, createChat, listChats } from './api'
import About from './components/About'
import ChatList from './components/ChatList'
import ChatPane from './components/ChatPane'

// Who am I? No login in this lab: the name goes in the X-User-Id header.
const savedUser = localStorage.getItem('userId') ?? 'daewon'

// The free server sleeps when idle and takes 1-3 minutes to wake up (docs/deploy.md). A request
// that takes longer than this is probably waiting for that, so say so.
const SLOW_MS = 3000

// 502-504 come from the proxy in front of the app, not from the app: it is not up (yet).
const why = (e: unknown) =>
  e instanceof ApiError && (e.status < 502 || e.status > 504)
    ? e.message || `error ${e.status}`
    : 'the server did not answer. It may still be waking up.'

export default function App() {
  const [userId, setUserId] = useState(savedUser)
  const [chats, setChats] = useState<Chat[]>([])
  const [chatId, setChatId] = useState<number | null>(null)
  const [loadingChats, setLoadingChats] = useState(true)
  const [creating, setCreating] = useState(false)
  const [slow, setSlow] = useState(false)
  const [listError, setListError] = useState('')
  const [createError, setCreateError] = useState('')
  // The user the sidebar is for now. A list that comes back for an earlier user is dropped,
  // so a slow answer for "a" never shows up (or ends the loading hint) after switching to "b".
  const currentUser = useRef(userId)

  const refresh = () => {
    const forUser = userId
    const isCurrent = () => currentUser.current === forUser
    return listChats(forUser)
      .then((p) => {
        if (!isCurrent()) return
        setChats(p.items)
        setListError('')
      })
      .catch((e) => isCurrent() && setListError(`Could not load chats: ${why(e)}`))
      .finally(() => isCurrent() && setLoadingChats(false))
  }

  const reload = () => {
    setListError('')
    setLoadingChats(true)
    refresh()
  }

  useEffect(() => {
    currentUser.current = userId
    localStorage.setItem('userId', userId)
    setChatId(null)
    setChats([])
    setCreateError('')
    reload()
  }, [userId])

  const waiting = loadingChats || creating
  useEffect(() => {
    if (!waiting) return
    const timer = setTimeout(() => setSlow(true), SLOW_MS)
    return () => {
      clearTimeout(timer)
      setSlow(false)
    }
  }, [waiting])

  async function newChat() {
    setCreating(true)
    setCreateError('')
    try {
      const { chatId } = await createChat(userId)
      await refresh()
      if (currentUser.current === userId) setChatId(chatId)
    } catch (e) {
      if (currentUser.current === userId) setCreateError(`Could not create a chat: ${why(e)}`)
    } finally {
      setCreating(false)
    }
  }

  return (
    <div className="app">
      <aside>
        <label>
          {/* Switch user on Enter or when leaving the box, not on every key (each switch reloads). */}
          User{' '}
          <input
            defaultValue={userId}
            onBlur={(e) => setUserId(e.target.value.trim() || 'daewon')}
            onKeyDown={(e) => e.key === 'Enter' && e.currentTarget.blur()}
          />
        </label>
        {/* Off while a click is in flight: each extra click would make one more empty chat. */}
        <button onClick={newChat} disabled={creating || slow}>
          {creating ? 'Creating…' : '+ New chat'}
        </button>
        <button className="link" onClick={() => setChatId(null)}>About this lab</button>
        {slow && (
          <p className="notice" role="status">
            Waking up the free server. This can take 1-3 minutes.
          </p>
        )}
        {createError && <p className="notice bad" role="alert">{createError}</p>}
        {listError && (
          <p className="notice bad" role="alert">
            {listError} <button className="link" onClick={reload}>Try again</button>
          </p>
        )}
        <ChatList chats={chats} selected={chatId} onSelect={setChatId} loading={loadingChats} />
      </aside>
      <main>
        {chatId === null ? (
          <About />
        ) : (
          <ChatPane key={chatId} userId={userId} chatId={chatId} onSent={refresh} />
        )}
      </main>
    </div>
  )
}

import { useEffect, useRef, useState } from 'react'
import { Chat, createChat, listChats } from './api'
import About from './components/About'
import ChatList from './components/ChatList'
import ChatPane from './components/ChatPane'

// Who am I? No login in this lab: the name goes in the X-User-Id header.
const savedUser = localStorage.getItem('userId') ?? 'daewon'

export default function App() {
  const [userId, setUserId] = useState(savedUser)
  const [chats, setChats] = useState<Chat[]>([])
  const [chatId, setChatId] = useState<number | null>(null)
  const [loadingChats, setLoadingChats] = useState(true)
  // The user the sidebar is for now. A list that comes back for an earlier user is dropped,
  // so a slow answer for "a" never shows up (or ends the loading hint) after switching to "b".
  const currentUser = useRef(userId)

  const refresh = () => {
    const forUser = userId
    const isCurrent = () => currentUser.current === forUser
    return listChats(forUser)
      .then((p) => isCurrent() && setChats(p.items))
      .catch(() => isCurrent() && setChats([]))
      .finally(() => isCurrent() && setLoadingChats(false))
  }

  useEffect(() => {
    currentUser.current = userId
    localStorage.setItem('userId', userId)
    setChatId(null)
    setLoadingChats(true)
    refresh()
  }, [userId])

  async function newChat() {
    const { chatId } = await createChat(userId)
    await refresh()
    setChatId(chatId)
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
        <button onClick={newChat}>+ New chat</button>
        <button className="link" onClick={() => setChatId(null)}>About this lab</button>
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

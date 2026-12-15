import { useEffect, useState } from 'react'
import { Chat, createChat, listChats } from './api'
import ChatList from './components/ChatList'
import ChatPane from './components/ChatPane'

// Who am I? No login in this lab: the name goes in the X-User-Id header.
const savedUser = localStorage.getItem('userId') ?? 'daewon'

export default function App() {
  const [userId, setUserId] = useState(savedUser)
  const [chats, setChats] = useState<Chat[]>([])
  const [chatId, setChatId] = useState<number | null>(null)
  const [loadingChats, setLoadingChats] = useState(true)

  const refresh = () =>
    listChats(userId)
      .then((p) => setChats(p.items))
      .catch(() => setChats([]))
      .finally(() => setLoadingChats(false))

  useEffect(() => {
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
        <ChatList chats={chats} selected={chatId} onSelect={setChatId} loading={loadingChats} />
      </aside>
      <main>
        {chatId === null ? (
          <p className="hint">Pick a chat or start a new one.</p>
        ) : (
          <ChatPane key={chatId} userId={userId} chatId={chatId} onSent={refresh} />
        )}
      </main>
    </div>
  )
}

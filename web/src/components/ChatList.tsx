import { Chat } from '../api'

type Props = { chats: Chat[]; selected: number | null; onSelect: (id: number) => void; loading?: boolean }

export default function ChatList({ chats, selected, onSelect, loading }: Props) {
  if (loading) return <p className="loading-hint">Loading chats…</p>
  return (
    <ul className="chats">
      {chats.map((c) => (
        <li key={c.id} className={c.id === selected ? 'active' : ''} onClick={() => onSelect(c.id)}>
          {c.title || `Chat ${c.id}`}
        </li>
      ))}
    </ul>
  )
}

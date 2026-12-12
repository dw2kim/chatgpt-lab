import { Chat } from '../api'

type Props = { chats: Chat[]; selected: number | null; onSelect: (id: number) => void }

export default function ChatList({ chats, selected, onSelect }: Props) {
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

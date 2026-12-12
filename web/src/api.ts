// Thin wrappers around the Chat Service API (docs/design/03-api.md).
// Every call names the caller with the X-User-Id header (no login in this lab).

export type Chat = { id: number; title: string; createdAt: string; updatedAt: string }
export type Message = {
  id: number
  chatId: number
  role: 'user' | 'assistant'
  content: string
  tokenCount: number
  runId: number | null
  createdAt: string
}
export type Page<T> = { items: T[]; nextCursor: string | null }

async function call<T>(userId: string, method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch(path, {
    method,
    headers: {
      'X-User-Id': userId,
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  })
  if (!res.ok) throw new Error(`${method} ${path} -> ${res.status}`)
  return res.json()
}

export const createChat = (userId: string) =>
  call<{ chatId: number }>(userId, 'POST', '/chats')

export const listChats = (userId: string, cursor?: string) =>
  call<Page<Chat>>(userId, 'GET', '/chats' + (cursor ? `?cursor=${encodeURIComponent(cursor)}` : ''))

export const listMessages = (userId: string, chatId: number) =>
  call<Page<Message>>(userId, 'GET', `/chats/${chatId}/messages?limit=100`)

export const sendMessage = (userId: string, chatId: number, content: string) =>
  call<{ runId: number }>(userId, 'POST', `/chats/${chatId}/messages`, { content })

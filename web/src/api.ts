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
  if (!res.ok) throw new ApiError(res.status, await reason(res))
  return res.json()
}

// A refused call: 429 (queue full, over your limit), 413 (too long), 404, ...
export class ApiError extends Error {
  constructor(readonly status: number, message: string) {
    super(message)
  }
}

// Spring's error body: { status, error, message, ... }. The message says why (the app sets
// spring.web.error.include-message=always).
async function reason(res: Response): Promise<string> {
  const body = await res.json().catch(() => null)
  return body?.message || body?.error || res.statusText
}

export const createChat = (userId: string) =>
  call<{ chatId: number }>(userId, 'POST', '/chats')

export const listChats = (userId: string, cursor?: string) =>
  call<Page<Chat>>(userId, 'GET', '/chats' + (cursor ? `?cursor=${encodeURIComponent(cursor)}` : ''))

// Step 8: a long chat has more than one page (100 is the most per page): follow the cursor.
export async function listMessages(userId: string, chatId: number): Promise<Message[]> {
  const all: Message[] = []
  let cursor: string | null = null
  do {
    const path = `/chats/${chatId}/messages?limit=100` + (cursor ? `&cursor=${cursor}` : '')
    const page: Page<Message> = await call<Page<Message>>(userId, 'GET', path)
    all.push(...page.items)
    cursor = page.nextCursor
  } while (cursor)
  return all
}

export const sendMessage = (userId: string, chatId: number, content: string) =>
  call<{ runId: number }>(userId, 'POST', `/chats/${chatId}/messages`, { content })

// Step 9: stop a run. "cancelled": it was still waiting, it ends now with no answer.
// "cancelling": a GPU worker has it and stops within 5 words. 409: it already ended.
export const cancelRun = (userId: string, runId: number) =>
  call<{ runId: number; status: 'cancelled' | 'cancelling' }>(userId, 'POST', `/runs/${runId}/cancel`)

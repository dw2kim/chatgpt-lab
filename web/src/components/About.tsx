// What is this? Shown when no chat is open, so a visitor sees it first.
// Each line: one lab step, and how to see it in this page.
export default function About() {
  return (
    <div className="about">
      <h1>ChatGPT lab</h1>
      <p>
        A learning lab, not a product. Many people chat at once, GPUs are few, and an answer takes
        seconds: how do you get every token to the right user, in order, even when connections drop
        and the GPUs are full? The model is fake (20 "GPU slots"); the plumbing is real.
      </p>
      <h2>What it does. Try it:</h2>
      <ul>
        <li>
          <b>Streaming</b>: words show up as they are made. The green line shows TTFT, the
          time to the first word.
        </li>
        <li>
          <b>Reconnect</b>: set <i>Drop every 300 ms</i>. <i>reconnects</i> goes up,{' '}
          <i>gaps</i> and <i>repeats</i> stay 0 (Redis Stream + <code>Last-Event-ID</code>).
        </li>
        <li>
          <b>Postgres is the record</b>: after each answer, <i>matches Postgres: yes</i>. Reload in
          the middle of an answer, wait a few seconds, open the chat again: the whole answer is there.
        </li>
        <li>
          <b>GPU queue</b>: 20 slots and a queue of 20. Past that you get{' '}
          <i>refused, 429</i> at once, not a wait that never ends.
        </li>
        <li>
          <b>Fair sharing</b>: each user has a token budget that refills over time. A heavy
          user may get 429 while others keep chatting.
        </li>
        <li>
          <b>Long chats</b>: <i>Fill 50 turns</i>. The chat keeps growing, but each run
          sends a rolling summary, not the whole history.
        </li>
        <li>
          <b>Cancel</b>: press <i>Stop</i> during an answer. It ends within a few words and
          keeps the words so far.
        </li>
        <li>
          <b>No login</b>: change the <i>User</i> box to be someone else (sent as the{' '}
          <code>X-User-Id</code> header).
        </li>
      </ul>
      <p className="about-start">Pick a chat or start a new one.</p>
    </div>
  )
}

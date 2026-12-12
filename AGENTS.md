# AGENTS.md

## Code Review Rules

### Format

- One finding = one block. Exactly this shape:

  ```
  **[P1] <short title>** - `path/File.java:42`
  - Issue: <what is wrong, one sentence>
  - Impact: <what can happen, one sentence>
  - Fix: <what to change, one sentence>
  ```

- Order findings by severity, P0 first.
- Name the exact method, variable or SQL involved.
- No findings? Write only: `No issues found.`

### Severity

| Label | Meaning |
| --- | --- |
| P0 | Data loss, security hole, or broken invariant. Must fix before merge. |
| P1 | Bug or regression a user will hit. Fix before merge. |
| P2 | Edge case, weak error handling, or performance risk. Fix soon. |
| P3 | Minor, low risk. Optional. |

### What to look for (in this order)

1. Functional bugs and regressions.
2. Security vulnerabilities.
3. Race conditions and concurrency issues.
4. Data integrity and consistency.
5. Error handling and failure recovery.
6. Performance and scalability.

### Repo rules to check

- **Invariant:** a run makes exactly one assistant message; tokens arrive in order, with no gaps or repeats, across reconnects and restarts.
- **PostgreSQL is the record.** Redis holds only cache or short-lived state.
- **Transactions** stay short and never wait on a user or a stream.
- **Flyway:** only new `V<n>__*.sql` files; never edit an old migration.
- **No secrets** in code, config or docs.

### Do not

- Write paragraphs, intros or summaries.
- Praise, repeat yourself, or give generic advice.
- Flag style, formatting or anything a linter catches.

### Exception

- For a P0 or a complex concurrency bug only, you may add one `- Detail:` bullet with the failing sequence of events.

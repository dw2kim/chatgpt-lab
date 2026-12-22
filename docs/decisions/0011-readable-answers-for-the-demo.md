# ADR-0011: Numbered words in the lab, a fixed text in the live demo

- **Status:** accepted
- **Date:** 2026-12-20
- **Step:** none (chore after step 9)

## Context

The fake model (ADR-0003) answers `w001 w002 ...`. In the lab that is the point: a gap or a
repeat shows up by eye in `curl`, and the step notes and questions read those numbers (step
5 Q1: "the next token was `w117`"). For visitors of the live demo it looks broken. We want
answers that read like text there, and keep what the lab needs: the same answer for the same
prompt, 20-200 tokens, one word per token, in order.

## Options

| Option | Pros | Cons |
| --- | --- | --- |
| A. Always text | One behavior | Every step note's sample output and step 5 Q1 change; numbers no longer visible in `curl` |
| B. Switch, `numbered` by default, `text` in the cloud | Lab and notes unchanged; demo reads well | One setting, two behaviors |
| C. A or B, and echo the prompt first | Feels more like a chat | Prompts can be anything (10,000 words in `fair.js`); more code |

## Decision

B. `lab.inference.words=numbered|text` (env `LAB_INFERENCE_WORDS`), default `numbered`.
`render.yaml` and `infra/aws/app.tf` set `text`. With `text`, token i is word i of a fixed
~270-word passage (`FakeModel.TEXT`), starting at a sentence picked from the prompt's hash.
The SSE `id` still numbers every token, so order, gaps and repeats are still visible.

## Consequences

- No check may rely on the word itself. `load/stream.js` now compares with the saved answer,
  `load/reconnect.js` counts missing and repeated tokens by `id` (a word like "the" can come
  twice in one answer). The other load scripts and the web client already did this.
- Tests run with `numbered`; `FakeModelTest` covers `text`.
- Echoing the prompt (C) can be added later inside `text` mode.

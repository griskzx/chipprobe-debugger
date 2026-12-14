# Repository Guidelines

## Git Commit & Co-Author Attribution

- Preserve the repository's local Git author/committer identity (`Xin <228000162+griskzx@users.noreply.github.com>`) and keep GitHub HTTPS credentials isolated to account `griskzx`.
- Split unrelated changes into clean, atomic commits.
- Append standard Git `Co-authored-by:` trailers at the end of every commit message according to the actual AI collaborators involved in that commit:
  - When Antigravity (Google Gemini) contributes:
    `Co-authored-by: Antigravity <334007313+antigravity-for-github[bot]@users.noreply.github.com>`
  - When Codex (OpenAI) contributes:
    `Co-authored-by: Codex <codex@openai.com>`
  - When both collaborate on a commit, include both trailers.
- Do not rewrite already-published Git history or release tags.

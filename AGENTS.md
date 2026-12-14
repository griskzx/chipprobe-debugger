# Repository Guidelines

## Git Commit & Co-Author Attribution

- Preserve the repository's local Git author/committer identity (`Xin <228000162+griskzx@users.noreply.github.com>`) and keep GitHub HTTPS credentials isolated to account `griskzx`.
- Split unrelated changes into clean, atomic commits.
- Append standard Git `Co-authored-by:` trailers at the end of every commit message according to the actual AI collaborators involved in that commit:
  - When Antigravity contributes:
    `Co-authored-by: Antigravity <noreply@google.com>`
  - When Codex contributes:
    `Co-authored-by: Codex <noreply@openai.com>`
  - When both collaborate on a commit, include both trailers.
- Do not rewrite already-published Git history or release tags.

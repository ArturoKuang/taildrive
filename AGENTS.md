# TailDrive Agent Guidelines

## Completing & Merging Work

When a feature or fix is complete and all relevant tests pass:

1. Commit your changes.
2. Fetch and rebase onto `origin/main` (`git fetch origin && git rebase origin/main`).
3. Re-run relevant tests if the rebase resolved conflicts or picked up related changes.
4. Fast-forward/merge to `main` and push (in a linked worktree where `main` is checked out elsewhere, `git push origin HEAD:main` fast-forwards `origin/main` directly).

> **Release notice:** Every push to `main` (except changes matching only `**/*.md` or `docs/**`) triggers `.github/workflows/release-main.yml`, which runs formal verification, cuts a new GitHub release, updates `main-latest`, and auto-deploys the server on `macmini-ci`. Only push to `main` once the work is complete and verified.

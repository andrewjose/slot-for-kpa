# RESUME: ROM Sync + Server Library spec (docs only)

## STATE (2026-12-18)
- Branch `spec/rom-sync`, based on `wip/3.0.21-queue` (da86e02, where `docs/rom-sync-plan.md` landed). Docs only: no app, server or CLI code changes.
- In progress: writing `docs/rom-sync-spec/` (README, 01..70, vectors/, reference/).

## HOW TO RESUME
- Clone: `git clone --depth 1 -b spec/rom-sync https://github.com/andrewjose/slot-for-kpa` (or fetch the branch into an existing clone).
- Check the reference + vectors: `python3 -I docs/rom-sync-spec/reference/check_vectors.py` (stdlib only, offline).
- Next steps: see the checklist at the bottom of this file.

## CHECKLIST
- [ ] 01-decisions, 10-server, 20-ignore, 30-operations
- [ ] 40-app, 50-cli
- [ ] 60-work-packages, 70-open-choices
- [ ] vectors + reference checker pass
- [ ] pointer added to docs/rom-sync-plan.md and top RESUME.md
- [ ] pushed; tracker block written

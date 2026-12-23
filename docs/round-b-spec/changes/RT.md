# RT: changelog fragment

## Fast Forward sound (section C)
- Where Android refuses its pitch-keeping stretch, slot. now stretches Fast
  Forward sound itself, so it no longer plays at a raised pitch. Fast Forward
  Sound keeps its default (Off on new installs). See `docs/ff-audio-stretch.md`.

## Shader Settings (section D, personal builds only)
- The Custom shader has a Shader Settings page (vignette, spotlight, mask, halo,
  bloom, gamma, temperature, saturation, NTSC artifacts), per system and per
  game, with Reset to Preset. See `docs/koko-mode-s.md`, section 4.
- Rollback to 3.2.0 keeps every other setting; the page's values go at 3.2.0's
  next save.

## Library > Set Up From Server (section G, the row only)
- The Library page has a new last row, `Set Up From Server`. It sends UI action
  65; `MainActivity` handles it with G2. Until G2 is merged the row only closes
  the menu.

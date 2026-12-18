# Yazı Keyboard — attribution

Yazı Keyboard is a fork of HeliBoard (https://github.com/HeliBorg/HeliBoard),
itself based on OpenBoard / AOSP LatinIME.

- HeliBoard code: GPL-3.0-only (see LICENSE). All upstream copyright and
  license notices are preserved.
- AOSP-derived parts: Apache-2.0 (see LICENSE-Apache-2.0).
- Icon artwork: CC-BY-SA-4.0 (see LICENSE-CC-BY-SA-4.0).
- Yazı Keyboard modifications are likewise GPL-3.0-only.

Forked 2026-12-17 from HeliBoard commit 1063863.

## Azerbaijani dictionary

`app/src/main/assets/dicts/main_az.dict.b64` is the Yazı Azerbaijani main
dictionary (151,432 words), base64-encoded binary in AOSP .dict format,
generated from `dictionaries/az.combined` with HeliBoard's own DictIO encoder.
Wordlist sources: LocalDoc Azerbaijani word frequency list (MIT),
Yazı core words, and 2021 orthography dictionary headwords via LocalDoc
(MIT dataset packaging). See dictionaries/az.combined header.

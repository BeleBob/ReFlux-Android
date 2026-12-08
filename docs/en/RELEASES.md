# Release numbering

The format is `MAJOR.MINOR.PATCH`, and **every part is a single digit, 0 to 9**.
Two-digit parts do not exist: `1.10.0`, `1.12.0`, `2.0.10` are refused. When the
last digit overflows it resets to zero and the part before it grows by one:
`1.9.9` → `2.0.0`, `2.0.9` → `2.1.0`, `2.9.9` → `3.0.0`.

## What each part means

- **PATCH** (the last one) - a fix, nothing new for a person; it grows most of the
  time: `2.0.0` → `2.0.1` → … → `2.0.9`.
- **MINOR** (the middle one) - a new visible capability: a transport, a screen, a
  mode. It grows when PATCH is already 9, or at once for something big.
- **MAJOR** (the first one) - a break with older builds or the server (protocol,
  storage format, installation), or a deliberate reset of the line.

## What must match

- `versionName` in `android/app/build.gradle` is the release number.
- The tag is `v<versionName>`, exactly: `v2.0.0`.
- The notes live in `.github/release-notes/v<versionName>.md`; the release body
  on GitHub comes from them (Russian part, then `---`, then English).
- `versionCode` is an integer, always one more than the last; the single-digit
  rule does not apply to it (it is the store's field).

## Finding the next number

```sh
scripts/version.sh next      # from the current versionName or the newest tag
scripts/version.sh check     # what CI and the release workflow run
```

`check` refuses a two-digit part, a missing notes file, a tag that is not
`v<versionName>`, and a version that is not newer than the newest tag. The only
exception is the version already released under the old rules and not bumped
yet: while `versionName` equals the newest tag the check merely warns.

## Moving to the rule

`1.12.0` (2026-12-08) is **the last release under the old numbering**: its middle
part reached 12. The next release is `2.0.0`, the first of the new line; from
there the rule above applies. The managed channel (the bulletin board, device
binding, limits) will be a minor of the 2.x line - `2.1.0`, `2.2.0` - not a
separate "2.0": "2.0" is taken by the numbering reset.

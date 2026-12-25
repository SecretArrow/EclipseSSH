# Ubuntu E2E — the in-app Linux userspace, installed for real and proven usable

This pipeline answers one question: **does the Ubuntu environment this app
installs actually work?** Not "did the UI say Installation completed" — that is
where this pipeline *starts* asking. The answer must come from Ubuntu itself:
a shell that answers, `/etc/os-release` that says Ubuntu, DNS that resolves,
`apt` that is consistent, HTTP that reaches the internet, and files that
survive the app dying.

Nothing here is mocked. The app downloads the pinned Ubuntu Base rootfs over
the network, verifies its SHA-256, extracts it under proot, configures apt
inside it and installs the base packages — the driver only drives and watches.

## Pieces

| Piece | Role |
|---|---|
| `.github/workflows/android-ubuntu-e2e.yml` | CI: builds the release x86_64 APK + androidTest APK, boots a hosted emulator, runs the driver, scans for crashes, reports, gates, and can run the autonomous repair loop. |
| `driver.py` | The orchestrator: drives the real UI (Settings → the **Ubuntu on this device** window → Install → confirm — filling the dialog's **Guest accounts** section with one sudo and one plain account on the way), watches the install, fires the lifecycle exercises and (FULL mode) the failure injections, runs the verification instrumentation, checks the **Guest accounts** management window, records per-phase results. |
| `summary.py` | Renders `ubuntu-e2e-report.md` (the stage table) and, on failure, `failure-report.json` in the schema `testing/auto-fix.sh` consumes. |
| `scripts/e2e-ubuntu.sh` | The local entry point: builds and installs a debug APK/test pair, then runs the driver. Its `--ci` flag skips that build and expects `$APK`/`$TEST_APK` already installed — no workflow uses it, because `android-ubuntu-e2e.yml` builds, signs and installs its own release pair and calls `driver.py` directly. |
| `app/src/androidTest/.../UbuntuE2eVerificationTest.kt` | The deep verification, inside the app process: executes commands through the app's own session argv against the real installed userspace. Gated on `-e ubuntuE2e true`, so the ordinary release suite skips it. |

The driver reuses `testing/universal/adbutil.py` (guarded adb + UI dump/tap)
— the same layer the universal black-box explorer runs on.

## Modes

| Mode | Phases | Rough cost |
|---|---|---|
| `SMOKE` | preflight → UI install (with the dialog's guest accounts filled in) → install-log → deep verification → guest accounts window → terminal through the UI | ~20–30 min |
| `STANDARD` (default) | SMOKE + mid-install lifecycle exercises (background, rotation, screen off) + persistence across force-stop + relaunch | ~35–45 min |
| `FULL` | STANDARD + full-disk refusal + process-kill mid-download recovery + airplane-mode mid-download recovery (each a fresh install cycle; needs `adb root`) | ~2–3 h |

## What "pass" means

Every executed phase green **and** no crash/ANR signature in the device log:
a passing table with a crashed background service is a failed run.

The install phase passing means the userspace row reports *Installed and
verified* — which the app itself only reaches after its own health probe (a
real shell, a real `getent`, a real `apt-get check`) passes. The driver reads
that row on whichever screen it is on: the window the install was started from
while it runs, or the Settings row a lifecycle exercise relaunches the app
onto, which reports the same state as one summary line. The verification phase
then re-proves all of that independently, plus HTTP and the persistence
markers, through the app's real session path.

The install that gets proven is the one that carries accounts: the driver
fills the dialog's **Guest accounts** section before pressing Install — one
sudo account and one plain account — so the userspace verified is the one with
logins in it. What those accounts prove is split by channel, because the driver
on its own sees only the screen. The **verification instrumentation**, running
in the app's own process (the only place `filesDir` is readable without root),
asserts the registry file exists and holds each account, that the rootfs's
`/etc/passwd`, `/etc/group` and `/etc/shadow` carry their lines, that the shadow
hash is SHA-512 crypt (`$6$`), that each home exists, and that an elevated guest
is in the `sudo` group's members — and it runs `id`, `getent group sudo` and
`su <guest>` through the real session argv, asking no password because the
session is fake root and `su`'s PAM stack lets an effective uid of 0 through.
The **accounts-window phase** then reads the registry back through the
management screen: the row is offered, the window opens, and each account is
listed with the elevation it was created with. What is deliberately *not*
automated is the password-prompting `su` — the prompt is the fragile part, and
from the app's fake-root session there is no prompt to answer.

## Local run

```bash
./scripts/e2e-ubuntu.sh                  # SMOKE against a booted emulator
./scripts/e2e-ubuntu.sh --mode STANDARD
./scripts/e2e-ubuntu.sh --mode FULL      # needs an adb-rootable emulator image
```

The script refuses with a clear message if no emulator is booted. `--keep-data`
skips the initial `pm clear` for re-runs; `--collect-diagnostics` runs the
shared `testing/collect-diagnostics.sh` at the end.

## Failure reports

A failed run produces, under the artifact:

- `phase-results.json` — per-phase pass/fail with stage attribution and evidence paths
- `ubuntu-e2e-report.md` — the stage table + final verdict
- `failure-report.json` — the machine-readable report (failing tests, affected
  files, crash scan) that `auto-fix.sh`'s repair loop consumes
- `screenshots/`, `instrument-*.txt`, `logcat-full.txt`, diagnostics

With `ANTHROPIC_AUTH_TOKEN` configured as a repository secret, the workflow's
`auto-fix` job picks that report up and runs the repair loop: diagnose from
the evidence, fix, re-dispatch *this* pipeline, and open a PR only when the
fix survives the same install-and-use E2E.

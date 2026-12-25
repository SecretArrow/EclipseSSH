# The Ubuntu Linux userspace

This document is the feature's architecture and operating manual: what runs where, where every
byte comes from, and why each layer is shaped the way it is. The native half has its own doc at
[`../linux/README.md`](../linux/README.md); third-party licensing is in
[`THIRD-PARTY.md`](THIRD-PARTY.md).

The feature in one sentence: a real Ubuntu userland — whichever supported series you pick, the LTS
line 20.04 through 26.04 or the current 25.10 interim — bash, apt, git, curl, wget, sudo and an SSH
client — running on the phone itself, inside the app's sandbox, with no VM, no root and no ISO.

## Table of contents

1. [Architecture](#architecture)
2. [The rootfs source](#the-rootfs-source)
3. [The install process](#the-install-process)
   - [Preinstalling apps](#preinstalling-apps)
   - [The percentage](#the-percentage)
4. [The runtime model](#the-runtime-model)
5. [Guest accounts](#guest-accounts)
6. [ABI support](#abi-support)
7. [The filesystem contract](#the-filesystem-contract)
   - [Browsing it from Files](#browsing-it-from-files)
8. [Backing it up and restoring it](#backing-it-up-and-restoring-it)
9. [Lifecycle](#lifecycle)
   - [What Repair tries](#what-repair-tries)
10. [Security](#security)
11. [Troubleshooting](#troubleshooting)

## Architecture

```
┌───────────────────────────────────────────────┐
│ UI: host card, terminal tab, Settings screen  │
│        (LocalLinuxHost — synthesized,          │
│         never persisted as a host)             │
├───────────────────────────────────────────────┤
│ MainViewModel connect() local branch          │
│   └─ LinuxProcessManager (session table)      │
│        └─ LocalTerminalChannel                │
│             = TerminalChannel, same contract  │
│               the SSH channel implements      │
├───────────────────────────────────────────────┤
│ LinuxUserspaceManager (state machine)         │
│   ├─ RootfsInstaller (download/verify/extract)│
│   ├─ UbuntuDistributionManager (setup/probe)  │
│   └─ LinuxWorkspaceManager (snapshot/restore) │
├───────────────────────────────────────────────┤
│ ProotRuntime (argv + environment recipe)      │
│   └─ PtySpawner ──► LinuxPty (JNI)            │
│                      └─ liblinuxpty.so        │
│                      └─ fork + execve         │
│                          libproot.so          │
│                          └─ proot translates  │
│                             paths & syscalls  │
│                          └─ Ubuntu binaries   │
│                             (mmap-exec from   │
│                              filesDir)        │
└───────────────────────────────────────────────┘
```

The seam that makes the whole feature cheap is `TerminalChannel`: the interface the SSH shell
channel already satisfied. A local shell is a channel whose far side is a pty master fd instead of
a socket, so the terminal tab, the output collector and the terminal buffer are shared code, not
parallel implementations — a local shell renders, scrolls, resizes and reports its ending through
the exact path a remote one does.

## The rootfs source

Every root filesystem on offer is an **Ubuntu Base** release, pinned per architecture to an exact
tarball plus SHA256 from the release's own `SHA256SUMS`
(`cdimage.ubuntu.com/ubuntu-base/releases/<series>/release`). The catalogue carries all four current
LTS series — 20.04, 22.04, 24.04 and 26.04 — plus the current interim (25.10), each with its own
per-architecture tarball and hash; the newest LTS (26.04) is the default starting point rather than
the only choice, and the interim carries the same pin-and-verify contract with a shorter support
window. Ubuntu Base is the only officially
published Ubuntu rootfs that fits the constraints:

- ~30 MB compressed (the desktop image is ~4 GB),
- no installer, no systemd, no kernel expectation — everything a proot environment cannot provide
  is already absent,
- published by the distribution itself, not a third-party rebuild.

The pin is the supply-chain boundary: the installer verifies the download's SHA256 **before
extracting a single byte**, so the rootfs on the device is the rootfs this build was tested with.
A hash mismatch aborts the install with nothing extracted.

## The install process

`LinuxUserspaceManager.install()` runs the whole pipeline and only reports success after the final
health check passes — "installed" and "works" are the same fact:

1. **Download** — HTTPS, streamed to a `.part` file. The `.part` file is never a resume point: an
   interrupted download starts again from the first byte. What is reused is a tarball that already
   arrived *and* verified — reinstalling over a complete download does not fetch it again. A transfer
   that fails is **retried in place** — three attempts over about twenty-five seconds — so a mirror
   answering 503 for a minute, a connection dropped mid-body or a body that arrived truncated does not
   end the install and leave the user to press Install again for the same thirty-four megabytes. A
   URL the origin says is *gone* (a 404, a 403) is not retried, because patience cannot change it. The
   retry is recorded in the install log, so a report of a slow install can say whether it was a slow
   connection or one that was asked three times.
2. **Verify** — SHA256 against the pinned hash; a mismatch extracts nothing. A mismatch on a transfer
   that has already been repeated is the last attempt's failure, so the user is told the base system
   could not be downloaded and that the fault is the connection rather than anything already installed.
3. **Extract** — into `rootfs.staging/`, then renamed into place. A rootfs that exists is always a
   complete one; an interrupted install leaves no half-extracted tree under the real name. Every
   entry is resolved through a path-traversal guard (`resolveInsideRoot`) that refuses `../` and
   absolute paths; device nodes and fifos are skipped (proot binds the host's `/dev`).
4. **Set up the distribution** (`UbuntuDistributionManager.setup()`):
   - the app's uid registered as the `ubuntu` account in `/etc/passwd`, `/etc/group`, `/etc/shadow`
     — home `/home/ubuntu`, shell `/bin/bash`, password `*` (locked; the account is entered by
     process identity, never by password),
   - the app's own supplementary Android group IDs named in `/etc/group` (`android_inet:x:3003:`
     and its siblings), so that `groups`, `id` and `ls -l` inside a session have a name for them
     instead of printing `cannot find name for group ID`. Soft: a rootfs that cannot be written
     here installs anyway, with a warning on the report,
   - `/home/ubuntu/workspace` created,
   - `/etc/resolv.conf` replaced with a real file (the base image ships a symlink into
     `/run/systemd/resolve`, which does not exist under proot),
   - `/etc/apt/sources.list` pointed at the archive matching the architecture —
     `archive.ubuntu.com` carries amd64 only; every phone architecture needs
     `ports.ubuntu.com/ubuntu-ports`,
   - `apt-get update`, then the base packages through apt itself — `apt-utils`,
     `bash-completion`, `ca-certificates`, `cron`, `curl`, `git`, `htop`, `openssh-client`,
     `sudo`, `unzip`, `wget`, `zip`. That list is a shell and the package manager, the TLS roots
     and fetch tools to use it with, and the handful of small utilities (an archive pair, a
     process viewer, cron) that recipes written for a real Ubuntu box assume are already present.
     On an install where nothing was ticked it is the whole of what the install adds, and the
     install stays small, fast and away from registries outside the pinned Ubuntu archive. What
     the user ticks in the install dialog is added on top of it, in the step after this one —
     [Preinstalling apps](#preinstalling-apps). One caveat stated plainly — `cron` is installed but
     nothing starts it: this userspace has no init, so a crontab fires only if the user starts the
     daemon themselves.
5. **Health check, and one attempt to heal in place** — a shell runs and prints a marker, `whoami`
   answers `root`, DNS resolves, `apt-get check` passes. A userspace that fails here is not reported
   as a failed install straight away: the same file-level remedies Repair's local rungs use — the
   package-lock paths apt cannot open, the guest's temporary trees, the package database, and the base
   files the kept archive still has — are applied **once**, and the check runs again. Only if it still
   fails does the install end at *Needs repair*, with the sentence it would have failed with anyway.
   The attempt never calls `setup()` a second time, so it cannot cost a second `apt-get update`. Only
   then does the state machine reach Stopped.
6. **Workspace restore** — if a previous keep-workspace uninstall parked a snapshot, it is
   restored into the fresh rootfs before the first shell opens.

### Preinstalling apps

The install dialog carries a checkbox list above its Install button, and **nothing is ticked by
default**. That default is load-bearing rather than a matter of taste: an empty selection is not a
step that runs and does nothing, it is a step that is never emitted — `setup()` does not call
`onStep(INSTALL_EXTRA_PACKAGES)` at all — so a plain install runs the same commands, and reports the
same percentages, as it did before the list existed. The catalogue is
[`OptionalPackage`](../app/src/main/java/dev/eclipse/ssh/linux/OptionalPackages.kt):

| Entry | What it installs |
|---|---|
| Node.js and npm | the archive's `nodejs` and `npm`, upgraded from NodeSource when the archive's is older than 20 (below) |
| Python 3 | `python3`, `pip`, `venv`, the headers, and `python-is-python3` |
| Build tools | `build-essential` (make, gcc, g++), `cmake`, `pkg-config`, `autoconf`, `automake`, `libtool` |
| Terminal utilities | `ripgrep`, `fd-find`, `jq`, `tree`, `tmux`, `vim`, `nano`, `rsync`, `less`, `man-db`, `lsof`, `strace`, `dnsutils`, `net-tools` |
| opencode | the opencode coding agent, an npm global (`opencode-ai`), so it pulls in Node.js |
| cline | the Cline coding agent, an npm global — the one that documents Node.js 20 as its floor |
| Kilo Code CLI | Kilo Code, an npm global from `@kilocode/cli`, run as `kilo` |
| Claude Code CLI | the Claude Code CLI, run as `claude` — not from the archive or npm but from Anthropic's own installer at `claude.ai/install.sh`, so it carries that installer's architectures: amd64 and arm64 only |

The three npm agents declare Node.js as a dependency, so ticking one ticked Node.js with it — the dialog
says which, in a line under the list, before the install rather than after it. Claude Code CLI is the
entry that reaches neither the archive nor npm: its maker's own script installs it, and it needs nothing
else on this list. `OptionalPackages` folds the dependencies in transitively and hands back the entries
in declaration order; an entry may only name entries declared above it (a test asserts it), which is
what makes that order an install order rather than an accident of the walk.

Three properties are worth stating on their own:

- **The archive first, NodeSource only on evidence.** No pinned Ubuntu archive carries a Node.js the
  agents accept — jammy has 12.22.9, noble 18.19.1 — so the step does not guess: it installs the
  archive's `nodejs` and `npm`, runs `node --version`, and reaches NodeSource only when the major it
  read is below 20. A selection that asked for nothing but the archive's own Node never talks to a
  host outside the pin. The `nodesource.list` it then writes is the one apt source a later setup may
  not retire: the pipeline disables every list the base image shipped under `sources.list.d/`, and a
  Repair that swept this one up with them would silently walk the user back to the old Node.
- **A vendor's own script is the weakest link here, and is treated as one.** Claude Code CLI is in no
  archive and on no registry: its maker publishes an installer at `claude.ai/install.sh`, and ticking
  that box fetches it and runs it inside the guest. Four things follow. It is https, and it is fetched
  *whole* before it runs — `curl … -o … && bash …` rather than the `curl … | bash` the vendor
  documents, because a pipeline's status is its last command's, so a 404 would leave `bash` reading an
  empty script and exiting 0 and report a dead host as a finished install. The checksum it verifies is
  its own author's, against a manifest from the same origin — integrity, not authenticity: no
  signature, and no version to pin. That is a weaker guarantee than the rootfs pin, which is why it is
  offered only for a row the user ticked and can only ever be a warning. Everything it installs lands
  under `$HOME`, which the app pins to `/home/ubuntu`, and the step reads back afterwards whether a
  *login shell* can find the command — a `command -v` through the same argv and environment a terminal
  tab is spawned with — so an install that worked but is invisible to a terminal is a warning naming
  that, rather than silence. The read-back deliberately names no path of its own: where the vendor's
  launcher lands is the downloaded binary's decision, not something this app can assert. And it is the
  one row not offered everywhere: the installer ships amd64 and arm64 builds and exits on anything
  else, so on a 32-bit ARM userspace the checkbox is drawn disabled with the reason under it, and the
  pipeline skips it before fetching anything. (Running `sudo curl … | bash` in a terminal yourself
  would fare worse still: the script refuses when it is root *and* `SUDO_USER` is set.)
- **Nothing here can fail an install.** Every package, every npm global and every vendor installer is
  attempted, and whatever refuses becomes a warning on the report — apt's own words, with every
  package it named, grouped by the reason so that one broken dependency is one sentence rather than
  twenty-seven. A bulk install that dies part-way is what *interrupts* dpkg — the packages it was
  unpacking leave their records in `/var/lib/dpkg/updates`, and apt then refuses every command in about
  a second without contacting a mirror — so the recovery pass the base packages get runs here too,
  before the per-package fallback, and a repaired apt is given the one bulk attempt the flag's own try
  had already spent. A registry that
  is down, or an npm global whose build needs a compiler, leaves a working Ubuntu userspace missing
  one tool. It does not rebuild a base system that was never in question. This step is also the one
  network phase with no offline gate of its own, for the same reason: every other phase refuses
  before it starts, because a base package it cannot fetch means the userspace is not what the
  install claims — but here the userspace is already whole, so a connection that drops is a warning
  about the tool rather than a failed install.

Repair passes no extras: a repair is there to put a userspace back the way it was, and the way it was
is whatever the last install — which knows what was ticked — made it. The step also has a share of
the setup phase's progress bar whether or not it runs; [The percentage](#the-percentage) explains why
skipping it does not cost the bar a fifth of its length.

### The percentage

The Ubuntu window, the host-list line and the foreground notification all show the same number, and
it is one number rather than three because it is computed in one place: `LinuxInstallProgress`
turns the current `LinuxInstallStep` into a whole percent, and every renderer reads that. The bar
beside the label is drawn from the same value, so the two cannot disagree.

What the number is, precisely, is a **schedule refined by measurement**. An install is not one
measurable quantity: the download has a known byte total, extraction consumes a known tarball, the
two apt steps draw a bar of their own, and the rest are steps whose length nothing can know in
advance. So each phase is given a share of the whole from how long it actually takes on a phone —
setup the largest by a wide margin — and the phases that can measure themselves move *inside* their
share instead of jumping to its end. The download moves on bytes received, extraction on the
fraction of the tarball read, and `apt-get install` on apt's own `Progress: [ 45%]` line, which
counts completed package steps over the whole dpkg run. Reading it as a stopwatch would be wrong;
what it does promise is that it starts at 0, never walks backwards, and reaches 100 when the work
is done.

A repair over a rootfs that is already extracted skips the download half entirely, and the shares
are renormalized to match — otherwise a repair would open at 36% for work that is not happening. The
health check is the last phase and is measured in seconds, so it reads 100%: the work is finished,
and what remains is the verdict. A check that fails does not leave a 100% standing — the window
replaces the row with the failure.

## The runtime model

proot has no daemon. Every shell, every scripted command and every health probe is a fresh
`fork + execve` of `libproot.so` (from `nativeLibraryDir` — the only directory a targetSdk 29+ app
may `execve` from), which `mmap`s the Ubuntu binaries out of the rootfs under `filesDir` and
translates their path arguments and syscalls at the ptrace boundary. `PROOT_LOADER` must point at
the standalone `libproot-loader.so` in the same directory, or proot extracts an embedded loader
into `PROOT_TMP_DIR` (inside `filesDir`, never executable) and dies with EACCES.

**Every proot run carries `-0`, proot's fake root — interactive sessions and scripted commands
alike.** Inside the rootfs the process is uid 0; at the kernel level it is still the app's own uid,
so nothing escapes proot's sandbox or the app's SELinux domain. Fake root is not a privilege
escalation here — it is the only identity under which the userspace is usable at all:

- `dpkg` refuses to unpack anything unless `getuid() == 0`, so `apt install` cannot work without
  it. dpkg also `chown`s what it unpacks to `root:root`, and SELinux answers a real `chown` with
  ENOENT (a masqueraded EPERM) — which dpkg treats as fatal where it ignores EPERM. The proot fork
  answers `chown`/`lchown` with a faked `getuid` instead; the kernel-level owner stays the app uid
  either way, because nothing here can `chown` for real.
- `su` and `sudo` have nowhere to go from a non-root shell: proot's fake identity is all-or-nothing
  per process tree, so a session that is not fake root can never become root, and one that is,
  already is. `su`'s PAM stack (`pam_rootok`) lets an effective uid of 0 through without a
  password, so no password is ever asked for or needed — and the `setuid`/`setgid`/`setgroups`
  calls it makes are trapped by the zygote's seccomp filter and answered by the fork's SIGSYS
  handler.

What a session presents is therefore `root`: `whoami` says `root`, the prompt is `root@localhost`.
Two things deliberately do not move with it. `HOME` stays `/home/ubuntu` — the workspace, the
editor and SFTP all live there, and a shell that started in root's own home would be standing
nowhere near the user's files — and `/etc/passwd` keeps its `ubuntu` entry for the app's own
Android uid, which is who really owns every file in the rootfs and the account `su - ubuntu` drops
to. The `ubuntu` shadow entry stays `*` (locked): neither account is entered by password.

The *groups* do move with it, and the rootfs had no name for any of them. `-0` fakes the identity a
program asks for — `getuid`, `geteuid`, `getgid`, `getegid` — and leaves `getgroups` alone, so a
session is really in the app's own Android groups: `AID_INET` (3003), `AID_EVERYBODY` (9997), and
the per-app cache and shared groups the platform derives from the app id (`AID_CACHE_GID_START`
20000 and `AID_SHARED_GID_START` 50000, each plus it). A stock Ubuntu Base `/etc/group` names none
of them, so `groups` printed `cannot find name for group ID 3003` on stderr once per ID — the
symptom this file's Troubleshooting table now answers. They are named in `/etc/group` instead, by
`AndroidGroupNames` (`android_inet:x:3003:`, `android_cache_504:x:20504:`, and `android_gid_<n>`
for an ID the platform's table does not know), written at setup and again at every start of the
userspace — which is what corrects an install made before the names existed, the first time its
terminal is opened.

Naming them is deliberately the fix, rather than hiding them from the session. Hiding is what the
pinned proot fork offers — a `getgroups`/`setgroups` handler whose own comment is this complaint
("Android is returning gids that our rootfs knows nothing about which is generating errors") — but
it is compiled out behind an `#ifdef USERLAND` that no build file in the fork defines, and enabling
that flag wholesale would also delete the `chown` emulation dpkg needs to unpack anything. A
userspace is also better off honest about this: those groups are enforced by the kernel on every
file the session opens, so an `id` that did not list them would be describing a process that does
not exist.

The history is worth keeping, because the shape of the mistake is instructive: sessions used to run
*without* `-0`, on the theory that the terminal account should never be root. That worked for
everything the app itself did and broke the moment a user typed `apt install zip` — "requested
operation requires superuser privilege" — or `su - root` — "System error". The pipeline's own
commands already carried `-0` and had done for as long as dpkg had been involved; the session was
the one path that did not.

`/dev`, `/proc` and `/sys` are bind-mounted into every session (the base rootfs ships empty mount
points for them), and the environment is **replaced**, not extended: an Android environment inside
Ubuntu is a set of lies (`HOME` pointing into the outer filesDir, `PATH` full of Android tooling),
and env vars cross the execve boundary untouched.

## Guest accounts

The userspace ships with one account the install registers for itself — `ubuntu`, the app's own
Android uid, locked and entered by process identity — and with whatever the distribution's own
accounts are. **Guest accounts** are the ones a person adds: identities inside the guest, each with
a line in `/etc/passwd`, a private group, a line in `/etc/shadow` carrying its password hash, and a
home seeded from `/etc/skel`. They are created at install — the dialog's **Accounts (optional)**
section, beside the preinstall picker, under the same contract as [Preinstalling apps](#preinstalling-apps):
nothing is added by default, and an empty list emits no `CREATE_ACCOUNTS` step and moves no
percentage — or after it, from the **Guest accounts** management window.

An account is what `su` and `sudo` act on inside the guest and what the guest's own tools read out
of `/etc/passwd` and `/etc/group`. It is not a second login to the phone and it is not a security
boundary; [what an account is, and what it is not](#what-an-account-is-and-what-it-is-not) says
plainly which.

### The password: SHA-512 crypt, pinned to the guest's own checker

Each account's password is stored as a SHA-512 crypt hash (`$6$…`) — the one `pam_unix`, the module
the guest's `su` and `sudo` verify against, recognises. `app/src/main/java/dev/eclipse/ssh/linux/PasswordHasher.kt`
reproduces glibc's `crypt_r` rather than reaching for a library, and its own doc says why that is
not a detail:

> A wrong implementation here does not fail loudly at creation time; it fails silently the first
> time the user runs `su` or `sudo` inside the rootfs and the password they just set is refused.
> […] Android ships no crypt(3), so the only way the hash the app writes into `/etc/shadow` is the
> hash the guest recognises is one this file computes the same way glibc does.

So every vector in `PasswordHasherTest` is a value `openssl passwd -6` and glibc's `crypt_r` — the
exact function pam_unix calls — produced, and the two agree byte for byte. The plaintext is hashed
at creation and never stored: it lives only in the form's composition memory for the instant it is
hashed, and what the registry keeps is the hash, the same `$6$…` string that goes into
`/etc/shadow`.

### The registry, outside the rootfs

The accounts a person creates are kept in a registry **outside** the rootfs — `accounts.properties`,
beside `state.properties`, under `filesDir/linux/`
(`app/src/main/java/dev/eclipse/ssh/linux/AccountRegistry.kt`). The rootfs's `/etc/passwd`,
`/etc/group` and `/etc/shadow` are a **projection** of that registry, not the other way round, and
the inversion is the whole design:

- The repair ladder's deepest rungs rewrite the base system from the pinned archive, and the
  archive's `/etc/*` carries no trace of the accounts a person created — so accounts that lived only
  in the rootfs would be lost to any deep repair, and a re-extract would lose them entirely. The
  registry sits beside the rootfs, which no rung writes.
- `LinuxUserspaceManager.start()` re-projects the registry on every start, so a rootfs whose `/etc`
  files were overwritten by a repair rung, an import or a hand is corrected the first time its
  terminal opens after that — recorded and not fatal, for the same reason the supplementary group
  names above are.
- The ladder re-applies the registry after every rung that writes archive members over the rootfs —
  "restore missing files", "rewrite the base system" and "reinstall" — best-effort, a warning beside
  the rung's own on failure.
- An **import** runs the projection in reverse: `app/src/main/java/dev/eclipse/ssh/linux/RootfsTransfer.kt`
  re-derives the registry from the imported tree's own `/etc/passwd`, `/etc/group` and
  `/etc/shadow` and replaces what this device had wholesale, because the imported userspace's
  accounts are the newer intent — the same reasoning the parked workspace is decided by. A merge
  would keep accounts the user's import deliberately did not carry.

The registry is the source of truth the projection is checked against, and the only place a password
hash is ever kept. Uninstall takes it with the rest of the userspace: left behind, a stale registry
would re-project the previous install's accounts into the next install's rootfs on its first start.

### The projection: what an account writes

`app/src/main/java/dev/eclipse/ssh/linux/AccountFiles.kt` writes the registry's accounts into a
rootfs as a whole-document, compare-then-write projection — the desired content is built (every line
that is not a guest account's, kept in order, plus every guest account's line), compared with what is
on disk, and written only when they differ, so re-running it over an already-correct rootfs costs one
read of a few small files and nothing else. Per account it writes:

| File | What the projection writes for each account |
|---|---|
| `/etc/passwd` | a login line — `name:x:uid:uid:Linux Account:/home/name:/bin/bash` — the uid the smallest free one at or above 1000 |
| `/etc/group` | a private group `name:x:uid:` (the gid equals the uid, the USERGROUPS_ENAB idiom every desktop Linux ships), plus the elevation group's member list reconciled against the whole registry |
| `/etc/shadow` | a line carrying the `$6$…` hash and the day the password was set; the app sets no expiry, so a guest password does not lapse |
| `/home/name` | the home, mode `0750`, seeded from `/etc/skel` when the rootfs ships one — the seed copies only files the home does not already have, so a re-projection never overwrites a `.bashrc` a person has since edited |

The elevation group is the family's, and the family facts are members of the
`DistributionManager` interface (`app/src/main/java/dev/eclipse/ssh/linux/DistributionManager.kt`)
rather than a switch in the state machine, so the manager re-projects without knowing the family —
the same seam `nameSupplementaryGroups` uses:

| | apt family (Ubuntu, this document's subject) | Alpine |
|---|---|---|
| Elevation group | `sudo` | `wheel` |
| Its gid when the rootfs lacks it | 27 | 10 |
| Guest shell | `/bin/bash` | `/bin/sh` |

A sudo guest's membership is what the guest's sudoers acts on and what `getent group sudo` reports.
The elevation group is created only when there is someone to put in it — an empty `sudo` group this
app invented would be a line no distribution shipped and no user asked for — and a guest's elevation
flag flipping is a projection away: the member list is reconciled against the whole registry, so
turning elevation off drops the name and turning it on adds it, with no duplicate ever.

### The two screens, and the rules between them

Accounts are asked for in two places, and both compose the same form
(`app/src/main/java/dev/eclipse/ssh/ui/settings/GuestAccountForm.kt`) — one form, two callers, so the
rules and the fields cannot drift between them:

- The **install dialog's "Accounts (optional)" section**, beside the preinstall picker, under the
  same contract: nothing is added by default, and an empty list emits no `CREATE_ACCOUNTS` step. The
  accounts travel with the install, and a failure inside that step is *not* a warning — the accounts
  are what the user asked for by name, and an install that reported success without them would be the
  "it installed" / "it works" conflation the pipeline exists to refuse.
- The **Guest accounts management window**
  (`app/src/main/java/dev/eclipse/ssh/ui/settings/LinuxAccountsActivity.kt`), opened from the "Guest
  accounts" row on the userspace screen under the core's own Stopped/Running gate. It lists the
  registry's accounts with their elevation badge, uid and home, and offers add, change-password,
  toggle-elevation and delete.

The form's validation is a **fast path, not a gate**: the core re-runs the rules against the rootfs's
real `/etc/passwd` where the write happens, so a name the screen cannot know about — an account an
import brought in, a registry the screen has not re-read — is still caught there, with the core's own
sentence. What the fast path buys is the shape of the exchange: the Add button is disabled while the
form is wrong, and the error sits under the field that is wrong. The rules:

| Rule | The form's fast path | The core's gate |
|---|---|---|
| Username shape | `[a-z_][a-z0-9_-]{0,31}` — 1 to 32 characters, a lowercase letter or `_` first | the same pattern |
| Reserved names | `root`, `ubuntu`, `debian`, `alpine` | the same set, plus every name the rootfs's `/etc/passwd` and the registry already hold |
| Password floor | eight characters, imported from the core (`MIN_PASSWORD_LENGTH`) rather than restated | the same floor |
| Confirmation | the two passwords must match — the one rule that is the form's alone | the core never sees a confirmation |

A batch is **all-or-nothing**: the first request that breaks a rule throws its `AccountError` and
nothing is registered, so a dialog that half worked can be corrected and retried without colliding
with itself. The plaintext never touches disk — the pending list is held in composition memory, not
the saved-state bundle (which is serialized across process death), and is cleared in the same tap
that installs.

### What an account is, and what it is not

The honest version, because the accounts are the point at which this userspace's privilege story is
most easily over-read:

- **They are guest-level identities, not kernel-level ones.** Every process in the guest is, at the
  kernel level, the app's own Android uid — proot's fake root is a fiction that stays inside the
  rootfs, exactly as [The runtime model](#the-runtime-model) describes. The kernel sees the app's uid
  for everything a guest account does.
- **What they give is `su`/`sudo`/group semantics inside the userspace.** A session is fake root, and
  the `setuid` family is trapped by the zygote's seccomp filter and answered by the fork's SIGSYS
  handler — which `app/src/main/java/dev/eclipse/ssh/linux/ProotRuntime.kt` names as "what lets `su`
  and `sudo` change identity at all." The password hash in `/etc/shadow` is the credential the guest's
  PAM stack verifies against; from the app's own fake-root session `su` never asks for one
  (`pam_rootok`), so the hash is what the guest's tools check when they do.
- **Elevation is a group membership the guest's tools read.** A sudo guest is in the family's
  elevation group in `/etc/group`, which is what the guest's sudoers acts on and what `getent group`
  reports. It is not a kernel privilege: the setuid family is trapped and answered 0, so a sudo
  account and a plain account differ in what the guest's tools believe, not in what the kernel
  enforces.
- **Kernel-level isolation remains the app's Android sandbox.** The accounts add nothing to it and
  take nothing from it; a guest cannot reach another app's data any more than the app itself can.

What the feature deliberately does **not** give: **no real uid separation at the kernel level** — two
guest accounts' files are all owned by the app's uid, and the DAC separation between them is proot's
fiction, not the kernel's, so the accounts are identities for `su`/`sudo`/group semantics, not
isolation boundaries between people. And **no sshd in the guest** — the base install ships an SSH
*client*, not a server, and nothing listens, so the accounts are not a remote-login surface; they are
for the semantics inside the userspace.

### What a rebuild costs a guest's home

A reinstall that keeps the workspace — the ladder's deepest rung — rebuilds a guest's home **empty**.
The registry re-creates the home directory and re-seeds it from `/etc/skel`, but the files a person
put inside it are not part of what the rebuild parks: only the workspace (`/home/ubuntu/workspace`)
is snapshotted and restored, so a guest home's contents go with the old rootfs. This is consistent
with reinstall's existing contract — the reinstall costs the packages installed on top of the base
system, and the workspace is the one thing it keeps — and a guest home is not an exception to it. A
keep-workspace *uninstall* is the sharper edge: it takes the registry with the userspace, so the next
install starts with no accounts at all until they are asked for again.

## ABI support

| Android ABI | Ubuntu arch | Toolchain |
|---|---|---|
| `arm64-v8a` | `arm64` | NDK `aarch64-linux-android` |
| `armeabi-v7a` | `armhf` | NDK `armv7a-linux-androideabi` |
| `x86_64` | `amd64` | NDK `x86_64-linux-android` |

`x86` is deliberately unsupported: Ubuntu publishes no i386 Base image, so an x86 device gets "not
supported" rather than an install that cannot finish. The mapping lives in `LinuxDistroCatalog`,
which is also the gate — a device that maps to no distro is never offered an install.

## The filesystem contract

Everything the userspace owns lives under `filesDir/linux`:

```
filesDir/linux/
├── rootfs/            the extracted Ubuntu (deleted on uninstall)
│   └── home/ubuntu/workspace/   ← the persisted workspace
├── rootfs.old/        the rootfs a swap replaced, parked until the swap is decided and kept as the
│                      rollback if it fails. Deleted by the next swap that gets that far, by the
│                      disk rung when a rootfs is in place beside it, and by an uninstall
├── rootfs.staging/    where a tarball is unpacked before it is validated and moved into place
├── rootfs.import/     where an imported archive is unpacked before it is validated and swapped in
├── downloads/         the tarball, kept after a verified install: the repair rungs write base
│                      bytes from it, and a userspace that needs them is one whose connection
│                      may also be what is broken. Given up on uninstall, on a repair that
│                      could not otherwise fit on the device, and when the pin changes
├── tmp/               PROOT_TMP_DIR: proot's own scratch, one exec-<pid>-XXXXXX directory per
│                      proot process while it runs. A Start clears the ones whose process is gone
├── install.lock       the cross-process install lock
├── state.properties   the persisted lifecycle facts
└── accounts.properties  the guest accounts registry — the source of truth /etc/passwd, /etc/group
                         and /etc/shadow are projected from; see [Guest accounts](#guest-accounts)

filesDir/linux-workspace-backup.tar.gz   (outside the root!)
    a keep-workspace uninstall's snapshot, restored by the next install
```

The workspace is a plain directory inside the rootfs — that is what makes every Ubuntu tool see it
as the user's home. Uninstall with "keep workspace" snapshots it (a plain gzipped tar, openable on
a desktop) to a path the uninstall does not delete, and the next install restores it before the
first shell opens. Uninstall without it deletes the snapshot too. **Stop and Restart never touch
the workspace.**

Because Android forbids the app to `chown`, every file under `filesDir` is owned by the app uid.
That is what the whole privilege story rests on, and it is worth separating from the identity the
session reports: the shell's writes succeed by DAC — it is the owner — while `whoami` answers `root`
because proot's fake identity says so and `/etc/passwd` has a `root` entry to put a name to it. Two
different questions, and only the first is about the filesystem. Nothing in the rootfs needs a
permission bit to be set for anyone, because the only process that ever opens them is the app.

### Browsing it from Files

The tree is also a Files-tab session of its own — the third backend beside SFTP and SAF, offered as an
**Ubuntu on this device** chip while the userspace is *running*. An installed rootfs that is stopped
does not earn one: a chip is not a fact about a directory, it is an entry in a list of places the app
can take you, and every other entry in that list is a machine that is up. The chip appears when the
userspace starts and goes when it stops, without a relaunch. What it shows is guest paths, not the
sandbox's: `/home/ubuntu/workspace/main.kt`, never `filesDir/linux/rootfs/home/ubuntu/…`.

That mapping is where the care is, because a rootfs is not a tree the host's own path semantics can
walk. Ubuntu Base is usrmerged — `/bin` is a symlink to `usr/bin`, and `lib` and `sbin` join it — and
every link in it is absolute and *guest*-rooted, so `File(rootfs, "/bin/sh")` resolves to the
**device's** `/bin/sh` and would browse the phone while drawing Ubuntu's paths. So every path component
is resolved inside the root and refused if it escapes: a link out of the root fails, `..` that climbs
above `/` fails, a link that points at itself stops at Linux' own `MAXSYMLINKS` rather than recursing,
and the device's `/dev`, `/proc` and `/sys` are hidden rather than offered as the guest's, because proot
binds the host's over them and the Files tab has "This device" for the real ones. Writes carry the same
guard, since one mapping decides both. The editor's `onlyIfUnmodifiedSince` check applies here as it
does on SFTP: a file the guest changed underneath the editor is a question for the user, not a silent
overwrite.

## Backing it up and restoring it

A userspace is a directory, so it can be copied out whole and put back later. **Export** on the
Ubuntu on this device screen writes one to a `.tar.gz` document the user picks; **Import** reads one
back in place of what is installed. What that buys is the case an install cannot cover — a phone
about to be replaced, a userspace broken past what Repair fixes, an experiment worth keeping before
it is tried, the same carefully built environment on a second device — each of which would otherwise
mean a fresh download and a fresh `apt-get install`.

The bytes are `app/src/main/java/dev/eclipse/ssh/linux/RootfsArchive.kt` and the ordering is
`app/src/main/java/dev/eclipse/ssh/linux/RootfsTransfer.kt`. The split is deliberate: the first
holds every property that makes an untrusted archive safe and has no Android type in it, which is
what lets those properties be tested on trees and streams, and the second is the only one that knows
what a lock and a state machine are.

### What an export contains

The guest filesystem *as the guest sees it* — the tree the Files tab browses, and nothing the host
lends it:

- the base rootfs and everything `apt` has added since, with the modes and symlinks they have. A
  usrmerged Ubuntu Base is half symlinks, and a `bin/sh` restored as a copy of `bin/bash` is a shell
  `apt` will never upgrade again;
- the workspace under `/home/ubuntu`. The user's own files are what a backup is *for*, and the
  Import row says so in as many words;
- `/dev`, `/proc` and `/sys` as **empty directories** — the same three names, and the same reason,
  as the Files tab's own rule: what a rootfs holds there are mount-point stubs that proot binds the
  device's own over, and archiving one phone's stubs into a file that claims to be somebody's
  userspace is exactly the mixture a restore must not produce;
- no `PROOT_TMP_DIR`, which is outside the rootfs by construction.

Hard links are written as duplicates. The cost is real and the trade is the right one: the rootfs
ships a few, a `node_modules`-shaped tree ships many, and a link that came back as a plain file is
invisible until something writes through one name and expects the other to change — a class of bug
no error message can explain to the user who finds it.

Both directions stream; a userspace is 90–250 MB and neither end holds it in memory. Progress
(bytes, entries, percentage) is a row under the buttons, and **Cancel** stops it. An abandoned
export leaves the half-written document *deleted* rather than on disk, because a file no extractor
will open is worse than no file at all.

### What an import does, in order

An imported archive is **untrusted input**: it may be the backup the user made, and it may be a file
from anywhere. So it goes through the same guards the pinned tarball does — the path-traversal and
link guards in `app/src/main/java/dev/eclipse/ssh/linux/TarSafety.kt`, and the same expansion budget
of ten times the archive's own size (a fixed ceiling when the picker will not report one) — plus one
check the pinned tarball does not need: the tree must carry one of the three names that make a
tarball a Linux system rather than a directory of files — a shell, `dpkg`, `apt-get`. A tarball of
photographs unpacks perfectly and is refused here, before anything is swapped, rather than five
minutes later as `apt` failing in a rootfs with no shell.

Then the order, which is the whole of the promise the confirmation dialog makes:

1. whatever is running is stopped: the tree about to be replaced is the one its sessions run on;
2. the archive is unpacked into `rootfs.import/`, a staging directory of its own — deliberately not
   the installer's `rootfs.staging/`, because *that* directory is what `RootfsInstaller.isExtracted()`
   reads, so an import through it would make the installed userspace report itself as not extracted
   for the length of the import, and a concurrent install would clear the tree out from under it;
3. the staged tree is checked for being a usable userspace of **this** device's release, so an
   archive of another Ubuntu series is refused before anything is swapped rather than becoming an
   install that cannot work and cannot say why;
4. only then is the installed rootfs renamed aside and the staged tree renamed into its place,
   parking the old one first and putting it back if the rename fails — the installer's own
   move-into-place ordering, mirrored rather than reused, because that method is private and its
   staging directory is not this one;
5. the setup pipeline runs over the result: `install()` when nothing was installed, `repair()` when
   something was. Neither downloads a byte (the tree is already extracted) and both end in the
   health probe, so an imported userspace counts as installed only once it has been shown to work.

So an import that fails — a traversing entry, a tarball that is not a userspace, one that expands
past the budget, a document the user cancelled — leaves the installed userspace byte-for-byte as it
was, and a failure *after* step 4 leaves a userspace that is installed but not yet healthy, which is
what NeedsRepair names and Repair fixes.

That last point is what a cancellation is arranged around. It is answered *before* the swap, where
nothing has been replaced, and refused after it, where the tree on disk is already the archive's and
the only honest ending is the pipeline running to completion; a cancel that arrives too late to
matter is reported as the import it turned out to be rather than as a failed one.

An archive carries the **exporting** device's app uid in `/etc/passwd`, its resolvers and its apt
mirror, and none of those belong on this one — step 5 is what rewrites all three, which is why an
import is not a file copy. It also discards any workspace snapshot a keep-workspace uninstall left
parked for the next install: the archive's workspace is the newer intent by definition, since the
user asked for it by importing it.

### One operation at a time

Both directions take `install.lock` for their whole length — the same lock an install and a repair
take — so a transfer and an install can never be in flight together. That is not decoration: a
repair rewriting the tree while an export reads it would produce an archive of a state nobody was
ever in, and an import landing under a running install is a race no one wins.

A transfer does *not* get the foreground service, and that is the one gap worth knowing: the service
is derived from the states that hold a process, and a copy is not one. What an app killed mid-way
leaves behind is in the Troubleshooting table below.

## Lifecycle

```
NotInstalled ──install──► Installing ──health ok──► Stopped
NeedsRepair ──install/repair──► …                   │  ▲
     ▲                                             start│stop
     └── health failed ◄── start ───┘                 ▼  │
                                                 Starting │
                                                     │    │
                 Stopping ◄──── stop ──────── Running ────┘
                     │            (closing the last terminal is NOT stop)
                     └────────────► Stopped
```

The rule the whole design turns on: **Running means "held open", not "a process exists"**. Closing
the last terminal does not stop the userspace, backgrounding the app does not stop it, and only an
explicit Stop (or the app's process dying, which takes the pty masters — and with them every
session — along) returns it to Stopped. While the machine holds a process — Running, but also
Installing, Starting and Stopping, so backgrounding the app cannot interrupt an install halfway —
the foreground service keeps the app's process alive so backgrounded sessions survive.

That service is `LinuxUserspaceService`, and its existence is derived: the userspace controller
starts it when the state machine enters a state that holds a process and stops it when none does, and
the service itself watches the same state and stops itself if it is ever alive without one. Both
sides read one predicate for that — `LinuxUserspaceState.holdsProcess()` in
`LinuxUserspaceController.kt` — so the binding and the service cannot disagree about what it covers;
a Running-only rule would demote an install the binding deliberately promotes. Its notification
offers the two gestures that matter away from the app — Open (back to
the terminal) and Stop Ubuntu (the same lifecycle verb as Stop in the Ubuntu on this device
window) — and its Android 15
six-hour dataSync budget is shared with the SSH session service: when the budget runs out both post
the same "background paused" text, under two notification ids of their own, so the second alert
replaces nothing.

Crash recovery is the constructor: the persisted `state.properties` is re-checked against the
files actually on disk, and a disagreement yields NeedsRepair rather than a state the UI would
render as healthy. A stale "installed" flag can never present as a working install.

The same file carries the `installing` marker, written for the duration of an install and cleared by
every way that run can end — the marker is what `initialState` reads as "a previous install was
interrupted", so a run that failed without clearing it left the userspace reporting NeedsRepair on
every launch for ever, for a fault no repair had caused and none could clear. A marker that is still
there when the app next starts is a run that was killed outright, which is what the sentence has
always meant.

### What Repair tries

Repair is a ladder, cheapest rung first, and it stops at the first one that ends with a healthy
userspace. The state it was reported against — a rootfs that is *there* and wrong, so every rung of
the old two-step repair (`apt-get update`, `dpkg --configure -a && apt-get -f install`) failed with
the same `1 expected program not found in PATH or not executable` — is exactly the case the lower
rungs exist for.

**A rung's outcome is verified, and the ladder ends as soon as the userspace is sound.** The two local
rungs are followed by one probe — with the network lookup skipped, because a repair may be running
*because* the connection is down — and a sound report ends the ladder there, above the setup rung. That
matters because the setup rung is not step-gated: `SetupStep` is a progress label and nothing persists
one, so every call re-runs `apt-get update` and the base packages whether or not anything needs them.
A press that a local rung answers therefore costs no download at all. When those rungs changed nothing
there is nothing new to measure, so the ladder goes straight on to the setup rung, which measures the
same state with the same answer.

| Rung | What it does | What it costs |
|---|---|---|
| Reclaim the staging tree | A crash mid-extraction leaves a whole rootfs *and* `rootfs.staging` beside it; `isExtracted()` is false because of the leftover alone, so the leftover goes before anything reads the install as missing | Nothing: the tree is what the failed run already abandoned |
| Free space | Empties apt's package cache, its lists, the binary index caches, `/tmp` and `/var/tmp`, rotated logs, a download fragment, and a `rootfs.old` parked by a crashed swap — and only when a rootfs is in place. Runs whenever the free space is short or unknown. The kept archive is deliberately **not** part of it: the reading this rung is gated on is the *install*'s budget — `rootfsSizeBytes * 5 + 600 MB` — so giving up thirty-four megabytes cannot move it, and every rung below reads that archive, which made the trade a download spent to reach the failure it was meant to avoid | Nothing the user owns: every byte is one apt regenerates |
| Clear local state | The lock *paths* apt cannot open, and the guest's own directories put back. A directory standing where one of the four lock files belongs — or a mode that denies the write, or a link resolving out of the userspace — refuses every package command before any lock is asked for, in a sentence about a lock rather than about the thing in its way. The lock **files** dpkg and apt leave on disk are the other case and are not this rung's business: neither tool unlinks its own lock file, so all four sit there empty and unheld after *every* package run, a successful one included, and a probe that called that damage reported a working userspace as broken and could never be satisfied — the rung removed them and the setup rung below recreated them, on every press. `/tmp` and `/run` are recreated where they are missing or are a file or a link, the workspace the user deleted is recreated, and a workspace that is a symlink is replaced by a real directory. proot's own scratch directories (`tmp/exec-<pid>-XXXXXX`, one per launch, which it removes at exit — see [Troubleshooting](#troubleshooting) for the exits where it could not) are cleared too, matched by the pid proot put in the name so a live session's is never touched and nothing under one is followed out of it. It only puts the rootfs back into a state the pipeline can work in; the pipeline itself runs once, in the rung below | Nothing the user owns: a lock file apt *can* open is left exactly where it is, whatever is holding it, because a path that can be locked is a path this rung never touches; nothing here is downloaded, and nothing apt has fetched is thrown away |
| Restore the package database | `var/lib/dpkg/status` — the one file no other rung may write, because the whole directory is a preserved member and every rung needs what is in it. When it does not read as a dpkg database (a killed `dpkg` leaves half a record) it is parked as `status.broken` and replaced from dpkg's own previous generation, or — with no `status-old` to hand — out of the pinned archive | Nothing when dpkg's own copy is the source: it is the same database one write ago, so nothing has to be reinstalled. The archive's copy is the base system's records and nothing else, so packages the user installed read as not-installed while their files stay on disk; reinstalling them with apt restores the record. A database no source can supply stops the ladder instead (`PackageDatabaseUnreadable`) — the honest exit is uninstall with *keep my files*, then install |
| Set up again | The setup pipeline again: `apt-get update`, the dpkg prologue (which restores any of dpkg's own programs that are really gone, out of the pinned archive), the base packages — and never the [preinstalled extras](#preinstalling-apps), which a repair does not carry: they are either on disk already or the user's own to add, and neither is a repair's business. It runs only when the two local rungs above did not leave the userspace sound | Time — and no download: the prologue's restores read the archive the install kept on disk |
| Clear apt's own state | The one rung whose evidence is the failure that came *before* it, which is why it sits below the setup run rather than above it. apt's `lists` and the packages already downloaded are given up only when that run failed over them: apt naming its own bookkeeping (`Hash Sum mismatch`, `unable to parse package file`, a merge list it will not read) or the host seeing the shape of it (a `lists/partial` with anything in it, an index file of zero bytes). A failure that names neither leaves both trees exactly where they are, and the ladder moves on to the rungs below | The lists cost one `apt-get update` to rebuild, and with them gone that update is a full re-index — `main restricted universe multiverse` over three suites, tens of megabytes. The downloaded packages cost every byte apt has to fetch again, so they go only when apt said the bytes themselves were wrong. Then the setup pipeline runs again |
| Restore what the archive says is missing | One pass over the pinned tarball comparing presence, kind and the executable bit against the rootfs, then the absent members written back. A member the rootfs will not let the archive write — a directory on the way to it, or a link's source, is a symlink resolving out of the tree — is skipped and named rather than fatal: one such name aborted the pass, which the ladder above reads as "the archive has nothing to offer" and answers by rewriting the whole rootfs. Each member is written **at its own name**, replacing a link that stands there rather than following it: over a usrmerged rootfs (`/bin -> usr/bin`, `/bin/sh -> dash`) the file a member's own name points at is another member, so resolving through it wrote the archive's `bin/sh` entry over `bin/bash` | Nothing: the members come from the archive the install already fetched and verified and that is now kept on disk |
| Rewrite the base system | Every member the pinned archive carries, written over whatever the rootfs holds at that name — the member's own name, not the file a link at that name points at (see the rung above) — the repair for damage no file-level scan can name (a library replaced by something that does not load) | The base system's own bytes, written from the archive on disk; installed packages stay installed |
| Reinstall | The rootfs is thrown away and built from the pin again | The base system *and* the packages installed on top of it, written from the archive on disk |

Nothing in the ladder writes `/home` (the workspace inside it), `/var/lib/dpkg` and the state trees
beside it, and the last rung parks the workspace before it replaces the rootfs and restores it
afterwards — so no rung costs the user a file they wrote or a package they installed, except the
reinstall, which costs the packages. `var/lib/dpkg/status` is the single deliberate exception, and it
is the reason that rung exists at all: the preserved-member rule made a corrupt database unfixable by
construction — no rung may write it, and every rung needs what is in it — so the rung that restores it
writes that one file and keeps the unreadable one beside it as `status.broken`.

Every rung that writes base bytes reads them from the archive the install already downloaded and
verified, which is kept on disk for exactly that reason: a userspace that needs a deep rung is one
whose connection may also be the thing that is broken, and a ladder that answered a broken userspace
by fetching tens of megabytes per rung would be answering it with the one resource that is not there.
It is given up in two places, each deliberate — uninstalling the userspace, and a pin the app no longer
matches, where the next fetch downloads over it. The disk rung above used to be a third and is not one
any more: the reading it acts on is the *install*'s budget, so thirty-four megabytes could not move it,
and every rung below reads the archive it had just deleted. A repair therefore downloads nothing unless
the archive was never fetched, is gone, or no longer matches its pin — and when it is one of those and
the fetch is genuinely forced, the transfer is the retried one described under [the install
process](#the-install-process), so a mirror having a bad minute costs the repair a wait rather than the
press. It clears apt's lists only when the failure in front of it named them.

The ladder refuses a failure a rebuild cannot fix, and hands it back unchanged rather than rewriting
a working base system over it: no network, no DNS, an archive that no longer matches its pin, a
mirror that refuses or serves an unsigned index, a base system that could not be downloaded at all —
a rebuild is made of exactly those bytes, so spending one is spending it to reach the same failure —
a step that timed out, a disk with nothing left
to free, a clock that disagrees with the archive's own timestamps, a program killed by a signal (137
is the low-memory killer taking the largest process on the phone — no rung creates memory), the app's
own proot binary or loader missing from its installation, and every terminal the app can hold already
open. On a metered connection a rebuild is the one repair that leaves the user worse off, and it
would not have worked anyway.

The verdict is read off the probe's own report rather than off the shape of the failure. A report that
is **sound** — every field passing except the network — is what nothing on the ladder can help with, so
those failures are handed back unchanged; an **unsound** one (a program dpkg cannot find, a lock path
apt cannot open, a database no source will read) is exactly what the rungs below exist for, and the
ladder climbs on. That distinction is why a userspace whose only fault is a dead resolver is reported
rather than rebuilt: rewriting the base system would not bring the connection back, and it would take
the packages the user installed with it.

## Security

- **No root, anywhere.** The app never elevates: it holds no Android privilege it did not already
  have, and proot's fake root is a fiction that stays inside the rootfs — the kernel still sees
  the app's own uid for every process in that tree. What fake root buys is `dpkg`'s uid check and
  somewhere for `su` to go; it grants nothing the app's sandbox did not already allow. Neither
  account has a password to attack (`*` in shadow for both), and `su` never asks for one.
- **Pinned supply chain.** The rootfs tarball is verified against a hash pinned in the source
  before extraction; the proot/talloc sources are pinned tarballs with SHA256s in
  `linux/build.gradle.kts`; every package the install adds comes from the distribution's own
  archive, through apt.
- **No escape from filesDir.** Every archive the app extracts — the rootfs, its own workspace
  snapshots, and an imported userspace backup the user picked from anywhere — goes through the same
  path-traversal guard, the same expansion budget and the same "is this actually a userspace" check.
  A backup is untrusted input by definition: that it was exported by this app is a fact about a
  filename, not about the bytes. The rootfs never writes outside `filesDir/linux`. proot does bind
  the host's `/dev`, `/proc` and `/sys` into the guest, so that `ps` reports something and device
  nodes resolve — but those are the host's directories shared in rather than private copies, and the
  argument vector asks for no read-only form of the bind: `ProotRuntime.commandArgv` passes a plain
  `-b /dev`, `-b /proc`, `-b /sys`.
- **No secrets in source.** No credentials, keys or tokens are needed by any of this — the
  environment is entered by process identity, the downloads are public.
- **Sandboxed by construction.** The userspace runs under the app's Android uid: it has the app's
  permissions, the app's sandbox, and nothing more. It cannot reach another app's data any more
  than the app itself can.

## Troubleshooting

| Symptom | Likely cause | Way out |
|---|---|---|
| Card never appears | Health probe failing — the probe's field-by-field report is the Health check row of the Ubuntu on this device window (Settings → Ubuntu on this device → Verify) | Repair |
| "proot: cannot execute" at shell start | `nativeLibraryDir` mismatch after an app update changed the ABI | Restart the app: the directory is read once, when the userspace graph is built, so a Stop and Start inside the same process reads the same stale path. Reinstall if it persists |
| "the Linux runtime this app ships (libproot.so) is missing or unusable in this installation" | The app's own native library is not there or has no exec bit — an APK split installed for the wrong ABI, or a half-finished update. Nothing about Ubuntu is wrong | No Repair: no rung writes the app's installation, and every one of them would fail identically. Update or reinstall the app. The check runs before the fork, so the failure is this instead of a shell reporting 127 |
| `E: Could not open lock file /var/lib/dpkg/lock - open (… Is a directory)`, `E: Unable to lock the administration directory (/var/lib/dpkg/), are you root?` — after an install or a package command was killed | A lock *path* apt cannot open: a directory standing where the lock file belongs, a mode that denies the write, or a link resolving out of the userspace. Nothing is holding it — apt never got as far as asking — which is why the refusal names no process, and why the sentence is about a lock rather than about the thing actually in the way. This is the case the health check used to get backwards: it reported the four empty lock files *apt itself* leaves behind after every run, which nothing holds and nothing should remove, so a working userspace was called broken and no rung could satisfy it — the rung removed the files and the setup rung below recreated them, on every press | Repair. Its local rung clears the lock paths apt cannot open (a lock apt *can* open is left exactly where it is, whatever is holding it) and downloads nothing. Verify names them: `unusablePackageLocks` |
| `E: Could not get lock /var/lib/dpkg/lock-frontend. It is held by process 4321 (apt-get)`, `Unable to acquire the dpkg frontend lock`, while a package command is still running in another session | Another package operation is holding the lock — the same four files, the opposite case to the row above, and apt's own sentence tells the two apart by naming the process | Wait for it to finish, then try again. Repair deliberately does nothing here: a path that can be locked is a path the local rung never touches, and no rung can make a running `apt-get` finish sooner |
| `dpkg: error: parsing file '/var/lib/dpkg/status' near line N`, or `dpkg` failing before it does anything at all after a kill mid-install | The package database is truncated — half a record, no final newline. `var/lib/dpkg` is a preserved member, so no rung used to be allowed to write it while every rung needed it | Repair: the local rung parks the unreadable file as `status.broken` and restores dpkg's own previous generation (`status-old`), which costs nothing and reinstalls nothing. With no `status-old` it writes the archive's copy — the base system's records only, so packages you installed read as not-installed while their files stay on disk; `apt install --reinstall` restores the record. If no source has one, Repair says so rather than emptying the file |
| A tool dying with "could not create temporary file", a shell that will not start, an apt that dies without a word — while the rest of the userspace passes | The guest's `/tmp` or `/run` is missing, is a *file*, or is a symlink out of the rootfs. Nothing else notices: a shell starts, `apt-get check` passes, and the fault surfaces only in some other program's words | Repair: the local rung recreates them as real directories (a link is replaced, never written through). Verify names them: `unusableTempDirs` |
| The terminal tab reports DISCONNECTED with status 127 and the card offered no Repair | The program the session was asked to run is not in the rootfs. The ending is about the *userspace*, not the session, but the tab's own view is "the shell ran and exited" | Repair: the ending moves the userspace to NeedsRepair, but only when no other local session is live and only for 127 with no signal — a probe then decides. What the probe decides on is the userspace *itself*: the connection is not part of that verdict, because a userspace that is whole and a network that is down is not a broken userspace, so a probe that fails only on DNS leaves the state as it was (the health row still reports the failure). A probe that cannot run at all is a different case and moves it to NeedsRepair with the reason the probe gave, since a userspace no command can be run in is not one a terminal can use |
| The terminal dies with `Killed` (137) during a build or a package install, and the card offers Repair | The low-memory killer took the largest process on the phone. The userspace is intact | Close other apps and try again. Repair deliberately refuses this one: no rung creates memory, and the probe that would adjudicate forks another proot into the same shortage |
| `apt-get` fails with hash/404 errors | Stale archive pin or interrupted update | Repair. A setup run that fails over apt's own bookkeeping — a `Hash Sum mismatch`, a list it cannot parse, a half-written index — is the one case where the ladder gives up apt's lists, and the packages already downloaded with them, because apt reports a corrupt `.deb` in the same words. A failure that names neither leaves both trees alone and costs the user nothing. Check DNS in the probe report |
| `dpkg: warning: 'rm' not found in PATH or not executable`, then `E: Sub-process /usr/bin/dpkg returned an error code (2)` | Two causes that read identically: the rootfs is genuinely missing one of dpkg's programs (`rm`, `tar`, `sh`), or the guest's own `sudo`, `su -` or login shell rebuilt a short `PATH` from files the app was not writing — `dpkg` is named as the broken sub-process either way | Verify first, and it says which: `missingPrograms` lists every program `command -v` cannot find and `loginPath` is the PATH a login shell actually ended up with. Repair restores anything that is really gone from the pinned, SHA-256-verified tarball *before* it asks dpkg anything, since dpkg cannot answer when dpkg is the broken thing, and re-writes all four PATH files (`/etc/environment`, `/etc/profile.d/00-eclipse-path.sh`, `login.defs`, the sudoers drop-in). A rootfs whose damage is not an absent file — a library replaced by something that does not load — is what the ladder's last two rungs are for (see [What Repair tries](#what-repair-tries)) |
| `proot warning: cant chmod 'bash': Permission denied` (then one line per program), `proot error: cant remove '…/tmp/exec-<pid>-XXXXXX': Directory not empty`, and a health row saying the session runs as something other than `root` | One bug read from three sides, and nothing wrong with the userspace. proot reached its loader through a symlink named after the program being run (patch `0005`), and its teardown chmod'ed that symlink before unlinking it — `chmod` follows the link to the loader, at a path the platform allows the app to `execve` but not to `chmod`, so the chmod was refused, the unlink below it was skipped, and the directory was left holding its links: one per proot process. The warnings and `whoami`'s answer share one pty, so the health check read `root` plus proot's five lines as "the account" and called a working userspace not root | Fixed from both ends by the release that carries this page: proot patch `0006` unlinks a link instead of chmod'ing it, and the probe reads `whoami`'s answer line rather than the whole capture. What is already on disk needs neither — Repair's local rung clears the scratch directories of processes that are gone, and the health row corrects itself on the next probe. Packages install and `su` works the whole time this is showing |
| `whoami` is not `root` (a number, or `ubuntu`) | `/etc/passwd`'s root entry lost, or the shell did not get proot's `-0` — without it `apt install` and `su` cannot work | Repair |
| DNS does not resolve | Network changed since setup wrote `resolv.conf` | Repair rewrites it; the wiring layer passes the live resolvers |
| `groups: cannot find name for group ID 3003` (or 9997, 20504, 50504) | The names for the app's own Android groups are missing from the rootfs's `/etc/group` — an install made before the app wrote them | Nothing to repair: starting the userspace rewrites the file, so opening the terminal once after the update clears it. The IDs are the app's real groups (`inet`, `everybody`, and the cache and shared groups derived from its app id); `id` and `ls -l` print them by number until then |
| A download that fails mid-install | A mirror having a bad minute, a connection dropped mid-body, a read timeout, or a body that arrived truncated or did not match its pin — the verified-tarball reuse covers only downloads that *completed* | The install retries the transfer in place: three attempts over about twenty-five seconds, each one starting its own `.part` file from the first byte. A URL the origin says is *gone* — a 404, a 403 — is not retried, because patience cannot change it, and neither is anything the origin answers with a status that says the request itself was wrong. If every attempt fails, the install ends with *the Ubuntu base system could not be downloaded after N attempts — check the connection and try again; the failure is in the download, not in what is already installed*, and nothing half-extracted is left behind. Repair does not offer a rebuild for it: a rebuild is made of the bytes that would not download |
| Install or Repair fails on space | The tarball plus the extracted rootfs plus apt's caches exceed what the volume has | Repair reclaims apt's caches, its lists, the temporary directories and the rotated logs before it does anything else, and reports how much it freed. If that is still too little for the repair to run, it stops there and says so: the kept archive is not given up, because thirty-four megabytes cannot close a gap measured in hundreds and the rungs below read that archive. Uninstalling with "delete the workspace" is the other half — and the one that really does reclaim the space, since the rootfs is the large item |
| Repair ran and the terminal still fails | The failure is environmental — no network, no DNS, a mirror refusing, an archive that no longer matches its pin, a step timing out, a disk with nothing left to free | Repair says so instead of rebuilding: it hands back the numbered failure the taxonomy names (see [What Repair tries](#what-repair-tries)), and the install log records which rung ran and what each one answered |
| Sessions die when app is backgrounded | The foreground service was stopped by the user or the system | Settings → Ubuntu on this device → Start; sessions cannot be revived (their ptys died) but the workspace is untouched |
| Huge `filesDir` after many installs | A kept backup plus a new rootfs | Settings shows storage used; uninstall deletes the rootfs, keep-workspace keeps only the snapshot |
| Export or Import stops with no result after the app is closed | Transfers are not covered by the foreground service — a copy holds no process, so a process death takes it with it | Nothing installed was lost. An interrupted export is a truncated document to delete (the app deletes its own if it was still running); an interrupted import leaves a `rootfs.import/` staging tree, which the next import deletes before it starts. Start the transfer again |

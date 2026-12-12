# Baton bridge

The bridge is a small background service, run as `baton`, that you install on each computer where
you use **Claude Code** or **Codex**. It lets the Baton Android app see every session on that
computer, follow transcripts live, answer permission prompts, send messages, interrupt, and start or
resume sessions from your phone.

It listens on your local network (port 22866 by default). Phones pair once with a QR code, and from
then on connect over TLS pinned to this computer's certificate. Nothing goes through a cloud service.

## Requirements

- macOS or Linux, with Node.js 22 or newer.
- Claude Code and/or the Codex CLI installed and signed in as usual. The bridge uses your existing
  logins and never asks for API keys.
- `curl`, only for the optional [Claude Code hooks](#approve-from-phone-claude-code-hooks). It
  comes with macOS and most Linux distributions.
- `git`, only for [fan-out runs](#fan-out-runs-and-worktrees) that get their own worktree.
- The Baton app on an Android phone that can reach this computer: the same Wi-Fi/LAN, or both on
  the same [Tailscale](#remote-access-with-tailscale) network.

## Install

```sh
cd bridge
npm install
npm run build
npm link            # or: npm install -g .
baton --version
```

Both `npm link` and `npm install -g .` put a `baton` command on your PATH that points at this
folder, so after a `git pull` you only need to run `npm run build` again.

## First run and pairing

```sh
baton
```

This runs the bridge in the foreground. The banner shows the computer name, the addresses phones
can use, the certificate fingerprint, which agents were found, and, while no phone is paired, a
pairing QR code:

1. In the app, open **Computers › Pair a computer › Scan QR** and scan the code.
2. Or type the 8-character code (`XXXX-XXXX`) shown under the QR code, and check that the
   fingerprint the app shows matches the one in the banner.

Codes work once and expire after 10 minutes. Run `baton pair` (while the bridge is running) any time
you need a new code, for example to add a second phone. Other commands:

| command | what it does |
|---|---|
| `baton status` | whether the bridge is running, its addresses, phones, agents and away state |
| `baton devices` | paired phones and when they were last seen |
| `baton devices revoke <id>` | unpair a phone at once (its open connections are closed) |
| `baton rename "Work laptop"` | rename this computer for every phone; `baton rename --reset` goes back to the host name |
| `baton start --port 3000 --name "Work laptop"` | change the port and the name phones see (both are saved) |
| `baton start --host 100.101.102.103` | listen on one address only, for example only on Tailscale |
| `baton help` | everything else |

Stop a foreground bridge with Ctrl+C. Pending phone approvals are cancelled, so terminal sessions go
back to asking on the computer.

### Renaming the computer

Phones show the name from the bridge, which defaults to the host name. Change it from the app (machine
settings) or on the computer:

```sh
baton rename "Work laptop"    # 1–64 characters, one line
baton rename --reset          # back to the host name
```

The new name is saved in `~/.baton/config.json`, announced again on the local network, and connected
phones show it at once. While the bridge is not running, `baton rename` writes the config file and the
phones see the new name when the bridge starts.

## Run at login

```sh
baton service install     # start now and at every login
baton service status
baton service uninstall
```

- **macOS:** installs a LaunchAgent, `~/Library/LaunchAgents/dev.baton.bridge.plist`, and loads it
  with `launchctl bootstrap gui/<uid>`.
- **Linux:** installs a systemd user unit, `~/.config/systemd/user/baton-bridge.service`, and enables
  it with `systemctl --user enable --now`. User services only run while you are logged in, unless
  you run `loginctl enable-linger $USER`.

The service captures the PATH of your login shell when you install it, so it finds `claude`,
`codex` and `node` the same way your terminal does. If you install new tools in other places, run
`baton service install` again. The service writes its log to `~/.baton/logs/bridge.log`.

## Approve from phone (Claude Code hooks)

Sessions you start or take over from the phone are fully controlled by the bridge, and their
permission prompts reach the phone without any setup. Sessions you start yourself in a terminal or
in the desktop app only ask on the computer, unless you install Baton's Claude Code hooks:

```sh
baton hooks install       # explains the change and asks for confirmation (or pass --yes)
baton hooks status
baton hooks uninstall
```

The app's machine settings can do the same.

**What changes:**

- A small relay script is written to `~/.baton/bin/baton-hook`.
- Entries that run this script are **added** to the `hooks` section of `~/.claude/settings.json`,
  for `PermissionRequest` and for a few status events (`Notification`, `Stop`, `SessionStart`,
  `SessionEnd` and similar). Your existing hooks and settings are kept.
- A timestamped backup of `settings.json` is written next to it first. If the file is not valid
  JSON, nothing is changed.

**What it does:** when a terminal session asks for permission, Claude Code shows its usual prompt
*and* runs the hook, and whichever is answered first wins. When you are away (see below), the prompt
goes to your phone at once. When you are at the computer, the hook waits quietly and only reaches
the phone if the prompt stays unanswered. If the bridge is not running, the relay exits immediately
and Claude Code just asks on the computer.

Sessions that were already open pick up the hooks after a restart.

**Undo:** run `baton hooks uninstall`, which removes exactly Baton's entries and nothing else, or
restore the backup. You can delete `~/.baton/bin/baton-hook` too.

### Away mode

The bridge reports whether you are at the computer. In **auto** (the default), you count as away
after 2 minutes without keyboard or mouse input, or as soon as the screen is locked. You can also
force **on** or **off**, and change the idle time, from the app. On macOS the idle time and lock
state come from `ioreg`. On Linux they come from `loginctl` (or `xprintidle`); where neither is
available you always count as present.

## Fan-out runs and worktrees

The app can run one task on several agents and computers at once and compare the results. When two
runs would work in the same git repository on one computer, the bridge gives each its own
[git worktree](https://git-scm.com/docs/git-worktree), so they cannot step on each other or on your
own checkout:

- The checkout goes to `~/.baton/worktrees/<repo>-<id>-<n>`, on a new branch `baton/<id>-<n>` made
  from the repository's current commit. Your uncommitted changes stay in your checkout; the run only
  sees what is committed. Nothing is pushed anywhere.
- Each worktree is a full checkout without build output or installed dependencies, so the agent may
  have to install them again, and large repositories take disk space for every run.
- The repository's git hooks do not run while the worktree is created.
- The app's **Discard** removes a run's worktree (`git worktree remove --force`) and, if you choose,
  its branch. It only ever touches folders it created in `~/.baton/worktrees` and `baton/` branches,
  and in your repository only that worktree's own bookkeeping (it never runs `git worktree prune`, so
  your own worktrees on a disk that is not mounted stay registered). Work in a worktree that was not
  committed is lost when you discard it. Discard is refused while another session still works in the
  worktree, for example a `claude` you opened in that folder, or the original of a run you took over.
- To keep a run, ask its agent (or merge yourself) to bring the `baton/…` branch into your branch.

You can also clean up by hand: `git worktree list` in the repository shows Baton's worktrees, and
`git worktree remove <path>` / `git branch -D baton/<id>-<n>` remove them.

## Security model

- **TLS with certificate pinning.** On first start the bridge creates a self-signed ECDSA P-256
  certificate in `~/.baton/tls/`. The private key is readable only by you. The pairing QR code
  carries the SHA-256 fingerprint of the certificate, and the app accepts only that exact
  certificate for this computer. If you delete `~/.baton/tls`, a new certificate is created and
  phones must pair again.
- **Pairing codes** are random, used once, valid for 10 minutes, checked in constant time, and
  rate-limited (5 attempts per minute per address, plus a global limit).
- **Device tokens.** Each paired phone gets a random 256-bit token. The bridge stores only its
  SHA-256 hash in `~/.baton/config.json` (mode 0600). Connections without a valid token are refused
  before the WebSocket is opened. `baton devices revoke` takes effect at once.
- **Local-only sockets.** The hook relay and the CLI talk to the bridge over Unix sockets in
  `~/.baton/run/`. The directory is mode 0700 and the sockets are 0600, so other users on the
  computer cannot reach them, and they are never exposed to the network.
- **No cloud.** Phones connect directly to the bridge. The bridge uses your existing Claude Code and
  Codex logins and never reads or sends their credentials.
- `--insecure` serves plain HTTP/WebSocket without TLS. It is for development only: tokens and
  transcripts would cross the network unencrypted.

Files in `~/.baton` (or `$BATON_HOME`):

```
config.json         machine id, name, port, settings, paired devices (token hashes) – 0600
session-meta.json   fan-out group and worktree of each run (so they survive restarts) – 0600
worktrees/          git worktrees of isolated fan-out runs
tls/cert.pem        certificate (public)
tls/key.pem         private key – 0600
run/hook.sock       hook relay socket – 0600
run/control.sock    CLI control socket – 0600
bin/baton-hook      relay script (only after `baton hooks install`)
logs/bridge.log     log of the login service
```

## Remote access with Tailscale

To use Baton away from home (mobile data, another Wi-Fi), install [Tailscale](https://tailscale.com)
on the computer and on the phone, and sign both in to the same tailnet. Nothing is exposed to the
internet and no router ports are opened. The bridge finds its Tailscale address and MagicDNS name by
itself, puts them in the pairing QR code, and keeps telling connected phones its current addresses
(re-checked every minute), so the app falls back to them when the LAN address does not work.
Turning Tailscale on after pairing is fine: the phone picks up the new addresses the next time it
connects, for example while it is still on your Wi-Fi.

To accept connections only over Tailscale, start the bridge with
`baton start --host <tailscale-ip>`.

## Troubleshooting

- **The phone cannot connect.** Check that both devices are on the same network: guest Wi-Fi and
  "client isolation" block device-to-device traffic. Run `baton status` to see the addresses the
  bridge offers. If a firewall is on, allow incoming connections for `node` (macOS: System Settings ›
  Network › Firewall › Options) or for TCP port 22866 (`sudo ufw allow 22866/tcp`). Tailscale avoids
  most network problems.
- **"Another Baton bridge is already running".** Only one bridge runs per user. It may be the login
  service: check with `baton status` and `baton service status`.
- **"Socket path is too long".** Unix socket paths are limited to about 100 characters. Point
  `BATON_HOME` at a shorter directory.
- **The pairing code is rejected.** Codes expire after 10 minutes and work once, so create a new one
  with `baton pair`. After too many wrong attempts, wait a minute.
- **The app warns that the certificate changed.** `~/.baton/tls` was replaced. Remove the computer
  in the app and pair again.
- **Terminal prompts do not reach the phone.** Run `baton hooks status`. The hooks must be installed,
  the bridge must be running, and the session must have started after you installed them. Away mode
  decides how quickly prompts are forwarded.
- **An agent shows as unavailable.** The bridge looks for `claude` and `codex` on its PATH. For the
  login service, that is the PATH captured at `baton service install`, so run it again after you
  install or move the CLIs.
- **Logs.** A foreground bridge logs to the terminal, and the service logs to
  `~/.baton/logs/bridge.log`. Set `BATON_LOG=debug` for more detail.

## Development

```sh
npm run build        # compile to dist/
npm test             # build, then run every test in dist/test/**
npm run typecheck
```

Tests use temporary directories and fake agents. They never touch `~/.claude`, `~/.codex` or
`~/.baton`, and they never start a model.

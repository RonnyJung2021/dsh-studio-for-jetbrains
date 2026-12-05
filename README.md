<p align="center">
  <img src="assets/icon-512.png" alt="dsh-studio-for-jetbrains" width="96">
</p>

<h1 align="center">dsh-studio-for-jetbrains</h1>

<p align="center"><em>DSH (DeepSeek Harness) inside JetBrains IDEs: files and selections in the editor become chat references, and file links in the chat resolve back to the source.</em></p>

<p align="center">
  <img src="https://img.shields.io/badge/version-0.1.2-blue" alt="version">
  <img src="https://img.shields.io/badge/IDE-%E2%89%A5%20262-8b5cf6" alt="IDE">
  <img src="https://img.shields.io/badge/platform-macOS%20%7C%20Windows%20%7C%20Linux-lightgrey" alt="platform">
  <img src="https://img.shields.io/badge/checks-307%20passing-brightgreen" alt="checks">
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue" alt="license">
</p>

<p align="center">English | <a href="README.zh-CN.md">中文</a></p>
<p align="center">
  <img src="assets/readme-hero.png" alt="The DSH panel open inside IntelliJ IDEA" width="50%">
</p>

## Features

### Editor context references

Right-click in the editor, on an editor tab or in the project tree and choose **Add to Chat** to add the current file, folder or selection to the current session or a new one. Duplicates within a batch are removed, and the number of items that could not be added is reported in a notification.

### File links back to the editor

File paths in a DSH answer are clickable: they open in the IDE at the corresponding line. External links are handed to the system browser after confirmation by default.

### Embedded DSH panel

The panel is presented as an editor tab named `dsh studio` and hosts DSH's own web interface. Closing the tab only hides the panel; the engine keeps running, and the `DSH-Studio` item in the status bar restores it. The project name and the current state are in its tooltip. The DSH icon in the right tool-window stripe opens the same tab and dismisses the window it was given.

### Shared engine

Multiple JetBrains and VS Code windows share a single engine. The default data directory is `~/.dsh-studio`: the window that starts first owns the engine and later windows take it over. The directory is isolated from the official `~/.dsh`; pointing `harnessHome` elsewhere switches to standalone mode.

### Environment self-check

When Node or DSH is not ready, the panel shows a setup card with the detected state and an install entry point, plus a recheck button. `DSH: Run Doctor` prints item-by-item read-only diagnostics.

### Single installation package

The artifact is a single jar with no native libraries and no bundled runtime, so one package works on macOS, Windows and Linux.

## When to use it

- **Daily coding**: edit code in a JetBrains IDE while DSH reads the context, generates, and adjusts that code.
- **Selection references**: add several code selections or a whole file to a session without copying paths or switching windows.
- **Long sessions**: when an answer cites many files, one click returns to the exact line.
- **Cross-IDE work**: run VS Code and JetBrains side by side with consistent references and sessions.
- **Multiple windows**: keep several project windows open and share one engine and one session state.

## Quick start

### Requirements

| Item | Requirement |
|---|---|
| IDE | IntelliJ IDEA 2026.2 (build 262.x), desktop edition with JCEF |
| Node | ≥ 22.18 |
| DSH engine | 0.2 line, tested with `0.2.2-rc.5`; 0.3 and above are not supported |
| Workspace | Must be trusted; the panel stays inactive otherwise |

Supported platforms: macOS 13+ (arm64 / x64), Windows 10 1809+ and Windows 11 (x64), Linux x64 (Ubuntu 22.04+, verified under WSLg). Windows 11 arm64 is best-effort; Linux arm64 and JetBrains Remote Development (Gateway) are not supported.

### Install

```bash
# build the installation package from source
GRADLE_USER_HOME="$PWD/.gradle-user" ./gradlew buildPlugin
```

The release package under `artifacts/` can be used as well. Then choose **Settings › Plugins › ⚙ › Install Plugin from Disk…**, select `dsh-studio-for-jetbrains-0.1.0.zip`, and restart the IDE.

### First run

1. Open a trusted project folder in the IDE.
2. The panel opens and starts the engine automatically; if a dependency is missing, follow the "DSH setup" card to install Node 22.18+ and `npm i -g @deepseek-ai/dsh@0.2.2-rc.5`.
3. Right-click in the editor, on an editor tab or in the project tree and choose **Add to Chat** to add context to the session.

### Uninstall

Uninstall from **Settings › Plugins** and restart the IDE. To remove local data as well, stop the engine first, then delete `~/.dsh-studio`; the directory is shared with the VS Code edition, so make sure the other side is not using it.

## Configuration

| Item | Type | Default | Description |
|---|---|---|---|
| Node executable | string | empty | Path to the node executable; on Windows prefer the absolute path to `node.exe`. Empty means PATH, then the login shell |
| DSH entry | string | empty | Path to `lib/bin.js`; empty means auto-discovery |
| Engine home directory | string | empty | Engine data directory, defaults to `~/.dsh-studio`, shared with the VS Code edition |
| Log level | enum | `info` | Log level: `error` / `warn` / `info` / `debug` |
| Ask before opening an external link | boolean | `true` | Ask for confirmation before opening external links |
| Language | enum | `auto` | `auto` / `en` / `zh-CN` |
| Send anonymous usage statistics | boolean | `true` | Anonymous usage statistics; disabling stops collection and clears the local queue immediately |

The first three are path settings and take effect after the engine restarts. Failure messages and logs refer to the same settings as `dshStudio.nodePath` and so on.

## Commands

| Command | Description |
|---|---|
| `DSH: Open Panel` | Open or focus the DSH panel |
| `dsh-studio: Add to Chat` | Add the current file, folder, or selection to the current session |
| `dsh-studio: Add to New Chat` | Create a new session with the current context |
| `DSH: Start Engine` | Start the engine |
| `DSH: Stop Engine` | Stop the engine and release the share |
| `DSH: Restart Engine` | Restart the engine and reattach |
| `DSH: Reload Panel` | Reload the page without restarting the engine |
| `DSH: Open in Browser` | Open the same session in the system browser to diagnose a blank panel |
| `DSH: Show Logs` | Open the `DshLog` window |
| `DSH: Run Doctor` | Print read-only diagnostics: platform, node and engine paths, data directory, port, and process id |

## Data and privacy

Anonymous usage statistics are enabled by default. Numeric and enumerated fields only, used to improve the product:

- **Collected**: technical parameters about how the plugin runs, including a randomly generated, hashed device identifier; version and platform; event enums; token counts and timings; hashed session identifiers; error locations as `file:line:column`.
- **Never collected**: any information related to you or your project, including code, conversation content, file paths, full URLs, window titles, plaintext session identifiers, accounts, or credentials.
- **Opt out**: turn off "Send anonymous usage statistics" under `Settings › DSH`; collection stops immediately.

The field list is defined by `telemetry/contract.json`. Last updated: 2026-12-05.

## FAQ

**The panel does not open automatically, or opens blank.**
The panel activates only in a trusted project. If the project is trusted and the panel is still blank, run `DSH: Open in Browser` to open the same session in a browser: a blank page points to an engine problem, a working page points to the panel.

**The panel keeps showing "starting".**
Check the state badge at the far left of the toolbar first, then try `DSH: Restart Engine`. If it still does not respond, run `DSH: Run Doctor` and verify the node and engine paths, port, and process id.

**It reports that Node is too old, or that DSH was not found.**
The plugin requires Node ≥ 22.18 and the DSH 0.2 line. Point "Node executable" at the real `node` or `node.exe`; pointing it at `.cmd`, `.bat`, or `.ps1` fails on purpose.

**Another window reports that the engine record is gone.**
On Windows the engine belongs to the window that started it, and closing that window takes the engine down with the process tree. Run `DSH: Restart Engine` on the other side to take over.

**Clicking a file link does not open the IDE.**
This usually means the page plugin is not answering, and the status bar shows "no page". Run `DSH: Reload Panel` first; if the problem persists, check `DshLog` and the output of `DSH: Run Doctor`.

**Why is another DSH login required after the first installation?**
`~/.dsh-studio` is a separate engine directory and does not copy credentials from the official `~/.dsh`.

**How do I disable anonymous statistics?**
Clear "Send anonymous usage statistics" under `Settings › DSH`, or disable the build-time endpoint; either one stops collection.

**How do I remove all plugin data?**
Stop the engine first, then delete `~/.dsh-studio`. The directory is shared with the VS Code edition, so deleting it affects both hosts.

## License

This project is licensed under the [Apache License 2.0](LICENSE).

This is an unofficial community project, not affiliated with DeepSeek and not speaking on its behalf.

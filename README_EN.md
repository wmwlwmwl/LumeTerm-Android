# LumeTerm (Android)

**Android client** of the LumeTerm suite.  
Shares servers, credentials, quick commands, proxy nodes, AI providers, and cloud sync with the desktop app.

| | |
|--|--|
| **Product** | LumeTerm |
| **This repo** | Android |
| **Desktop** | [wmwlwmwl/LumeTerm](https://github.com/wmwlwmwl/LumeTerm) |
| **Version** | See `versionName` in [app/build.gradle.kts](app/build.gradle.kts) |

---

## Two-repo model

| Repository | Platform | Release cadence |
|------------|----------|-----------------|
| [LumeTerm](https://github.com/wmwlwmwl/LumeTerm) | Desktop | Independent |
| **This repo** | Android | Independent |

Desktop can ship without an Android release, and the reverse.  
Only **breaking sync/backup format** changes require coordinated notes (e.g. “requires desktop ≥ 1.x”).

See [VERSIONING.md](VERSIONING.md).

---

## Features

**Connections & servers**

- Server groups; drag-and-drop reordering for servers and groups (order is synced)
- Credentials: password, private key (optional passphrase); servers can reference a credential or use custom auth
- Proxy nodes: SOCKS5 / HTTP / HTTPS (HTTPS may skip self-signed cert checks); per-server proxy node or custom proxy
- Host key verification: SHA-256 fingerprint on first connect / key change, "accept once" or "accept and save"; optional legacy ssh-rsa host key support
- Server search (matches server names and group names), show/hide sensitive fields, clone, copy host/port/password/SSH link

**Terminal**

- Built on Termux terminal-emulator
- In-session toolbar: two-row shortcut keys (ESC, TAB, CTRL, ALT, arrows, Home/End, PgUp/PgDn, FN toggles F1–F12, CTRL+C), quick commands, input bar, file manager entry
- Sticky CTRL / ALT modifiers; multi-line input bar
- Long-press text selection: green highlight with start/end handles and a Copy / Paste / Select all / More toolbar; More menu keeps whole-session copy, save/share transcript, keep screen on and clear
- Adjustable font size (settings or volume keys); dark / light / system theme
- Background sessions: up to 5 sessions kept alive via a foreground notification service
- Connection page shows the raw JSch connection log; connection/auth failure dialogs keep the page background

**File manager**

- SFTP file manager: local / remote dual-pane or single-pane browsing, upload, download, create file/folder, rename, delete (multi-select), change permissions and owner/group
- File editor: syntax highlighting; verifies target changes and preserves original owner/permissions on save; reload or overwrite on conflict
- Transfer progress and cancellation, overwrite confirmation; pending-commit records for interrupted transfers/renames/permission changes are kept for review and cleanup
- SFTP host key verification; retry reconnect after disconnects; unsaved passwords are used for the current session only
- Local file management requires all-files access permission

**Quick commands**

- Commands and folders, drag-and-drop reordering; `[p#1 name]` parameter placeholders (prompted on send)
- Optional auto-enter after sending
- Search in the quick command picker and manager, matching folder paths while keeping hierarchy

**Sync & data**

- Cloud sync: WebDAV / R2 / FTP (incl. explicit FTPS) / SFTP; auto-sync, merge sync, delete tombstones, retention count
- Optional recovery-password encryption; writes `.lumeterm2` (PBKDF2 + AES-GCM), reads legacy `.lumin2`; restore from a chosen cloud backup
- Import/export: plain JSON or encrypted `.lumeterm2` (reuse recovery password or custom password)
- Migration guide for legacy Lumin SSH data

**Other**

- UI: unified safe-area and bottom padding for gesture navigation
- Languages: Simplified Chinese / English
- Update check (GitHub Releases, released independently from desktop)
- Diagnostics log: toggle, size, share, clear
- Requires Android 8.0+ (minSdk 26)

---

## Build

JDK 17 + Android SDK (compileSdk 35).

```bash
./gradlew.bat :app:assembleDebug
./gradlew.bat :app:assembleRelease
```

---

## Sync compatibility

| Item | Notes |
|------|-------|
| Synced | Servers (incl. groups), credentials, proxy nodes, quick commands, AI providers (desktop config passed through) |
| Not synced | Terminal/UI settings, file manager settings, AI global settings, images and binary assets |
| Encryption | Optional recovery password; writes `LUMETERM2:` / `.lumeterm2`, reads legacy `LUMIN2:` / `.lumin2`, interoperable with desktop |

Breaking format changes only need a note in this repo's Release notes.

---

## License

See [LICENSE](LICENSE) (**LumeTerm Android Source License 1.2**).

| | |
|--|--|
| **Allowed** | **Internal use** by an individual or an organization (including company-internal deployment and internal modification) |
| **Allowed** | Study, research, and non-commercial **public derivative works** (keep license/attribution; redistribution must be **source-available** and describe the changes) |
| **Not allowed** | **External commercial use** (sale, paid distribution, paid hosting/SaaS, outsourcing/delivery to clients, ad/subscription monetization, releasing as an independent competing product, etc.; see LICENSE 0.4) |
| **Not allowed** | Public distribution only in encrypted/packed/heavily obfuscated form without corresponding readable source |

**Scope:** This license covers **original code in this repo**. Third-party components remain under **their own licenses** (this license must not be used to weaken rights granted by those licenses).

This license is a custom license drafted by the copyright holder and **does not constitute legal advice**. For commercial use or legal disputes, please consult a qualified lawyer.

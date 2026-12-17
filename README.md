# Case Tracker

Kev's own tracker for legal matters: cases, deadlines, to-dos, correspondence (with attachments) and money, with an undo-able history of every change.

- **Server** (`server/`): Python (FastAPI) and SQLite in one Docker container. Serves the API and the web app.
- **PC**: the web app, installed from Edge or Chrome as a desktop app.
- **Android** (`android/`, coming next): native app with its own local copy and on-phone deadline alerts.
- **Claude updates**: through a Google Drive inbox/outbox. See [docs/claude-updates.md](docs/claude-updates.md).

Nothing personal lives in this repo. Case data stays on the server and in its backups.

## Hosting

Runs in its own Debian LXC on Proxmox with Docker, reachable only over Tailscale. Tailscale Serve gives it a real HTTPS address on the tailnet (`https://case-tracker.<tailnet>.ts.net`), which the PC install and the Android app both need. The container listens on 127.0.0.1 only, so nothing is exposed to the LAN or the internet.

GitHub Actions builds `ghcr.io/kevln86/case-tracker:latest` on every push to `main` that touches `server/`.

### Update

```
cd /opt/case-tracker && docker compose pull && docker compose up -d
```

### Files on the server

`/opt/case-tracker/`
- `.env`: the password (`CT_PASSWORD`). `chmod 600`.
- `docker-compose.yml`
- `data/case-tracker.db`: the database
- `data/files/<case id>/`: attachments
- `data/backups/`: nightly copies, last 30 kept
- `data/inbox/`, `data/outbox/`: Claude's update folders (synced with Google Drive once the `drive` profile is on)

## Local development

```
cd server
pip install -r requirements.txt
CT_DATA_DIR=/tmp/ct CT_PASSWORD=test CT_SECURE_COOKIE=0 uvicorn app.main:app --reload --port 8080
```

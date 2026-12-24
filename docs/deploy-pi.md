# Run on a Raspberry Pi

The app, Postgres and Redis on a Raspberry Pi at home, from `deploy/pi/compose.yaml`. Unlike
Render's free plan the app never sleeps, so there is no 1-3 minute cold start.

**Status:** private. Only the Pi itself can reach the app (`127.0.0.1:8080`). The live site
still uses Render (`docs/deploy.md`). Going public (Cloudflare Tunnel) is a later change.

Tested on a Raspberry Pi 5 (8 GB, 64-bit Debian 13, Docker 29).

## Deploy (Terminal 2, on the laptop, repo root)

The image is built on the laptop (an Apple silicon Mac builds for the Pi's CPU type, arm64), so
the Pi does no heavy work. Set `PI` to your own user and address:

```bash
PI=user@pi-address
```

```bash
docker build -t chatgpt-lab .
```

```bash
docker save chatgpt-lab | gzip -1 | ssh "$PI" docker load
```

Expected: `Loaded image: chatgpt-lab:latest`.

First time only: make the folder and a random database password, which stays on the Pi:

```bash
ssh "$PI" 'mkdir -p ~/labs/chatgpt-lab && cd ~/labs/chatgpt-lab && [ -f .env ] || (umask 077; echo "DB_PASSWORD=$(openssl rand -hex 24)" > ~/labs/chatgpt-lab/.env)'
```

```bash
scp deploy/pi/compose.yaml "${PI}:labs/chatgpt-lab/"
```

```bash
ssh "$PI" 'cd ~/labs/chatgpt-lab && docker compose up -d'
```

A new version: build, copy, and `up -d` again. The data stays.

## Check it

```bash
ssh "$PI" curl -s localhost:8080/actuator/health
```

Expected, about 15 seconds after the start: `{"groups":["liveness","readiness"],"status":"UP"}`.

To use it from the laptop, open a private tunnel and leave it running (Terminal 1):

```bash
ssh -N -L 8081:127.0.0.1:8080 "$PI"
```

Then point the web client at it (Terminal 3) and open <http://localhost:5173>:

```bash
API_URL=http://localhost:8081 npm --prefix web run dev
```

## Measured (Pi 5, 2026-12-24, through that tunnel)

| What | Result |
| --- | --- |
| App start | 13 s |
| 20 users at once (`load/stream.js`) | 0 broken answers, first word p95 = 525 ms |
| 20 users, dropped streams (`load/reconnect.js`) | 0 missing, 0 repeated tokens |
| App CPU during the 20-user run (one sample) | 19% of one core |
| App memory after the runs | 329 MB |

The script's first-word target (p95 under 500 ms) is just missed; that includes the SSH tunnel.

## Limits

- **Memory:** Raspberry Pi OS turns Docker's memory limits off, so `mem_limit` is ignored
  (`docker info` says "No memory limit support"). The app is held by `-Xmx384m` and Redis by
  `maxmemory`. To turn limits on, add `cgroup_enable=memory cgroup_memory=1` to the one line in
  `/boot/firmware/cmdline.txt` and reboot. Not done or tested here.
- **SD card:** databases wear SD cards out. Use an SSD if this stays.
- **No backups.** Demo data only.
- Postgres and Redis have no open ports and no route to the internet.

## Stop

```bash
ssh "$PI" 'cd ~/labs/chatgpt-lab && docker compose down'
```

`down -v` also deletes the data.

# Run on a Raspberry Pi

The app, Postgres and Redis on a Raspberry Pi at home, from `deploy/pi/compose.yaml`. Unlike
Render's free plan the app never sleeps, so there is no 1-3 minute cold start.

The live site uses it (ADR-0012): browser -> Vercel (`web/vercel.json`) -> Cloudflare Tunnel ->
the app on the Pi. The Pi connects out to Cloudflare, so the router needs no open port.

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

Also first time only, the tunnel's token (see "Cloudflare Tunnel" below): run this **on the Pi**,
paste the token (nothing shows) and press Enter:

```bash
read -rs T && echo "TUNNEL_TOKEN=$T" >> ~/labs/chatgpt-lab/.env; unset T
```

```bash
scp deploy/pi/compose.yaml "${PI}:labs/chatgpt-lab/"
```

```bash
ssh "$PI" 'cd ~/labs/chatgpt-lab && docker compose up -d'
```

A new version: build, copy, and `up -d` again. The data stays.

## Cloudflare Tunnel (browser, once)

Needs a domain whose DNS is on Cloudflare.

1. Cloudflare dashboard -> **Networking** -> **Tunnels** -> create one. The install command it
   shows ends with the token (`eyJ...`): do not run the command, copy only the token. Keep it
   secret: anyone who has it can run the tunnel.
2. Start the lab on the Pi (above). The tunnel turns **Healthy**.
3. **+ Add route**: the hostname (here `chatgpt-api.daewonstudio.com`), service
   `http://app:8080`. Saving it makes the app public.

`app` is the service name in `compose.yaml`. The tunnel can reach the app, not Postgres or Redis.

## Check it

```bash
ssh "$PI" curl -s localhost:8080/actuator/health
```

Expected, about 15 seconds after the start: `{"groups":["liveness","readiness"],"status":"UP"}`.

From the internet:

```bash
curl -s https://chatgpt-api.daewonstudio.com/actuator/health
```

Expected: the same line. No answer? Read the tunnel's log. "canceled by remote" lines are only
browsers that left in the middle of a stream:

```bash
ssh "$PI" 'cd ~/labs/chatgpt-lab && docker compose logs --tail 20 cloudflared'
```

To use it from the laptop without the internet address, open a private tunnel and leave it running (Terminal 1):

```bash
ssh -N -L 8081:127.0.0.1:8080 "$PI"
```

Then point the web client at it (Terminal 3) and open <http://localhost:5173>:

```bash
API_URL=http://localhost:8081 npm --prefix web run dev
```

## Measured (Pi 5, 2026-12-24)

Through the SSH tunnel:

| What | Result |
| --- | --- |
| App start | 13 s |
| 20 users at once (`load/stream.js`) | 0 broken answers, first word p95 = 525 ms |
| 20 users, dropped streams (`load/reconnect.js`) | 0 missing, 0 repeated tokens |
| App CPU during the 20-user run (one sample) | 19% of one core |
| App memory after the runs | 329 MB |

The script's first-word target (p95 under 500 ms) is just missed; that includes the SSH tunnel.

Through Cloudflare, from the same home network (a few chats, not a load test):

| What | Result |
| --- | --- |
| `GET /chats` | 0.11-0.26 s |
| One chat | first word 0.5 s |
| Stream dropped every 1 s, 5 times | 0 missing, 0 repeated tokens |
| 3 chats at once | all complete, first word 1.4-1.5 s |
| Reboot | SSH back in 37 s, the lab started by itself |

## Limits

- **Home power and internet:** when they are down, the page loads but chats do not work.
- **Memory:** Raspberry Pi OS turns Docker's memory limits off, so `mem_limit` is ignored
  (`docker info` says "No memory limit support"). To turn them on, add
  `cgroup_enable=memory cgroup_memory=1` to the end of the one line in
  `/boot/firmware/cmdline.txt` (back it up first), reboot, then
  `docker compose up -d --force-recreate`. `docker stats` then shows the limits. Done on this Pi.
- **SD card:** databases wear SD cards out. Use an SSD if this stays.
- **No backups.** Demo data only.
- No login: anyone with the URL can call every endpoint, as on Render.
- Postgres and Redis have no open ports and no route to the internet.

## Stop

```bash
ssh "$PI" 'cd ~/labs/chatgpt-lab && docker compose down'
```

`down -v` also deletes the data.

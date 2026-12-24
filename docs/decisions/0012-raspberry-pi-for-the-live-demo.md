# ADR-0012: The live demo runs on a Raspberry Pi behind a Cloudflare Tunnel

- **Status:** accepted
- **Date:** 2026-12-24
- **Step:** none (deploy)

## Context

The live demo is a showcase: it must answer at once, not scale. Render's free app sleeps after
15 idle minutes (a visitor waits 1-3 minutes) and its free Postgres expires after 30 days. Free
plans also allow one Postgres and one Redis per workspace, and more labs are coming.

## Options

| Option | Pros | Cons |
| --- | --- | --- |
| Render free | $0, nothing to run | Cold start, database expires, one lab |
| Render paid | Always on, managed | About $23 / month for this lab |
| Pi + Tailscale Funnel | No domain needed | Beta, 3 ports, unpublished bandwidth limits |
| **Pi + Cloudflare Tunnel** | Always on, one hostname per lab, no open router port | Needs a domain; home power and internet |

## Decision

Pi + Cloudflare Tunnel. The Pi and the domain were already there. Measured through Cloudflare:
first word 0.5 s, and 0 missing or repeated tokens over 5 dropped streams (`docs/deploy-pi.md`).

## Consequences

No cold start and no expiry. We now look after updates, backups (none yet) and a public server at
home, so every container has limits and only the app is reachable. Going back to Render is a change
of URL in `web/vercel.json`. At real scale: a managed platform with more than one instance.

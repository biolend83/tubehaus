## Updating and backups

### Update

```sh
cd tubehaus
git pull
docker compose pull            # newer TubeHaus and Caddy images
docker compose up -d --remove-orphans   # add --build if you build the TubeHaus image yourself
```

Your library and the WARP registration live in Docker volumes, so they survive updates.

**`git pull` says "Your local changes to the following files would be overwritten: docker-compose.yml"?** Your
changes belong in a file of your own that updates never touch: `docker-compose.override.yml` next to it (Docker
Compose reads it on its own, and git ignores it). Move them there, then put the original back and update:

```sh
git diff docker-compose.yml > my-changes.diff   # a copy of what you changed, to redo in the override file
git checkout docker-compose.yml
git pull
```

An override file holds only what differs, e.g. another port for Caddy:

```yaml
services:
  caddy:
    ports: !override
      - "8080:80"
```

**From 1.5 or older to 1.6:** the server now asks YouTube itself, so Invidious, invidious-companion and
PostgreSQL are gone from `docker-compose.yml`. `--remove-orphans` above stops their old containers. Then, if you
like, delete what they left: `docker volume rm tubehaus_postgres-data tubehaus_companion-cache` (the names start
with your folder's name; `docker volume ls` shows them), and the `COMPANION_KEY`, `INVIDIOUS_HMAC_KEY`,
`POSTGRES_PASSWORD`, `TUBEHAUS_DOMAIN`, `TUBEHAUS_HTTPS` and `TUBEHAUS_EXTERNAL_PORT` lines in `.env`.

YouTube changes things often. If videos suddenly stop playing, `docker compose pull && docker compose up -d`
(after a `git pull`) is the first thing to try. Watch this repository's releases
(Watch → Custom → Releases) to hear about TubeHaus updates.

### What to back up

| Volume | Contents | Needed? |
|---|---|---|
| `tubehaus-data` | your library: subscriptions, history, resume points, playlists (`ytlib.json`, or one per account under `users/`), accounts and server settings, recommendation scores (`shorts.json`), subtitle cache | **yes** |
| `warp-data` | the WARP registration; a new one is created if it's missing | no |
| `caddy-data` | HTTPS certificates; Caddy gets new ones if it's missing | no |

The easiest backup is in the app: **Settings → My data → Export → TubeHaus backup**. It's one JSON file with
everything (subscriptions, history, resume points, playlists, likes, Shorts preferences), and **Import from file**
restores it on any TubeHaus.

With accounts (Family or invite sign-in), that export holds the library of the account that makes it. To back
up the whole server, every account's library, the accounts themselves and the server's settings, copy the
data folder from the command line instead:

```sh
docker compose cp tubehaus:/data ./tubehaus-backup
```

It has `ytlib.json` (the shared library, without accounts), `users/<account>/ytlib.json` (one library per account),
`users.json` (the accounts), `config.json` (the server's settings) and `session.key` (keeps everyone signed in).
Keep the copy private: it holds the password hashes and the sign-in key. Use the same Compose file and project
options you start TubeHaus with (`-f deploy/docker-compose.home.yml` for the home setup).

Restore it:

```sh
docker compose cp ./tubehaus-backup/. tubehaus:/data/
docker compose restart tubehaus
```

### Moving to another server

1. Back up the data folder as above
2. Install TubeHaus on the new server with the same `.env`
3. Restore the data folder, then point your DNS at the new server

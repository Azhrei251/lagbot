# lagbot

A self-hosted Discord music bot written in Kotlin. It is driven entirely by slash commands and plays audio from 
your own library first, Soulseek second, and YouTube as a fallback.

- **Slash commands only:** no prefix, no message-content intent, no chat scraping.
- **Library first:** with [slskd](https://github.com/slskd/slskd) connected, tracks are found on Soulseek, saved to a
  local library and played from disk. The next play of the same track is instant.
- **YouTube fallback:** `yt-dlp` + `ffmpeg`, so playback keeps working when Soulseek can't deliver in time.
- **Self-maintaining:** yt-dlp updates itself while the bot runs, and ffmpeg is downloaded on first start if it isn't installed.
- **Spotify links:** track, album and playlist links are expanded into searchable tracks.
- **Encrypted voice:** supports Discord's mandatory DAVE end-to-end encryption (JDA 6 + JDAVE).
- **Runs anywhere:** a multi-arch Docker image (`amd64`, `arm64`), or directly on Windows, Linux and macOS.

Current version: `2.0.1`

## Contents

[Quick start](#quick-start) · [Discord setup](#discord-setup) · [Commands](#commands) · [How playback works](#how-playback-works) ·
[Configuration](#configuration) · [Running](#running) · [Operations](#operations) · [Troubleshooting](#troubleshooting) ·
[Development](#development) · [Limitations](#limitations)

## Quick start

Create the Discord application first ([Discord setup](#discord-setup)), then:

```bash
cp .env.example .env                        # set DISCORD_TOKEN and SLSKD_API_KEY
cp slskd/slskd.yml.example slskd/slskd.yml  # set your Soulseek login, a web password, and the same API key
docker compose up -d
docker compose logs -f lagbot               # look for "Ready."
```

Forward TCP port `50300` to the Docker host so Soulseek peers can reach you. Without it downloads still work, but
fewer peers can send you files.

The compose file builds the image from this repository. To use the published image instead, replace
`build: .` with `image: azhrei251/lagbot:latest` in the `lagbot` service.

Don't want Soulseek? See [Bot only](#bot-only-no-soulseek).

## Discord setup

1. Create an application at <https://discord.com/developers/applications>, add a bot, and copy its token into
   `DISCORD_TOKEN`.
2. Invite it with the scopes `bot` and `applications.commands`, and the permissions  **View Channels**, **Send Messages**, **Embed Links**,
   **Read Message History**, **Connect** and **Speak**.
3. No privileged gateway intents are required.

Slash commands are registered globally on start-up, which can take up to an hour to appear. While developing, set
`DISCORD_GUILD_ID` to register them in a single server instantly.

## Commands

| Command | What it does |
|---|---|
| `/play <link or words>` | Queue a YouTube or Spotify link, or search by words. Starts playing if idle. You must be in a voice channel. |
| `/start` | Start or resume the queue in your voice channel. |
| `/stop` | Stop and leave the voice channel. The queue is kept; `/start` resumes it. |
| `/skip` | Skip the current track. |
| `/queue` | Show the current track and what's coming up. |
| `/clear` | Remove all upcoming tracks. The current track finishes. |
| `/loop [enabled]` | Repeat the whole queue. Toggles if you don't choose on or off. |
| `/help` | Explain the commands in Discord. |

> lagbot keeps a single **player panel** per server: one embed in the channel where a command was last used, which
> it edits as things happen instead of posting new messages. It shows the current track (with thumbnail, requester,
> source and a progress bar), what is happening while a track is being prepared (searching Soulseek, download
> progress, queue position at the peer, falling back to YouTube), the next tracks in the queue, the loop setting, and
> the last few events ("Alice queued …", "Bob skipped …"). Command replies are private to whoever ran the command, so
> the channel stays clean. If the channel changes, the panel moves; if someone deletes it, it is posted again. While
> something is playing, if chat has buried the panel under `PANEL_BUMP_AFTER_MESSAGES` messages it is deleted and
> reposted at the bottom, at most once every `PANEL_BUMP_MIN_INTERVAL_MINUTES`. The bot leaves the voice channel after
> `IDLE_DISCONNECT_SECONDS` of inactivity.

### Spotify links

`/play` accepts Spotify track, album and playlist links. lagbot reads the track list from Spotify's Web API
(client-credentials, so no user login is needed) and finds each track as `Artist Title lyric`. Audio never comes
from Spotify itself. Create an app at <https://developer.spotify.com/dashboard> and set `SPOTIFY_CLIENT_ID` and
`SPOTIFY_CLIENT_SECRET`. Private playlists and Spotify-curated playlists aren't available through the API.

## How playback works

```
/play <link or words>
   └─ yt-dlp (or Spotify) resolves title, duration and id
        └─ queued; the next few queued tracks are looked up in the background
             └─ when a track is due:
                  1. already in the local library?      → play the file
                  2. Soulseek configured?               → search + download (time-boxed, extended while a transfer is running)
                       arrived in time?                 → import into the library, play the file
                       too slow / not found?            → fall back to YouTube; the download keeps going in the
                                                          background, so next time it is local
                  3. YouTube: yt-dlp → ffmpeg → Opus    → play the stream
                       no audio produced?               → update yt-dlp, retry once, otherwise skip the track
```

Whatever the source, audio becomes 20 ms Opus frames (ffmpeg → Ogg → a small demuxer) that JDA sends to Discord
as-is, with no re-encoding in the JVM.

**Soulseek matching.** Search results are filtered by file type, bitrate, duration (within
`SLSKD_DURATION_TOLERANCE_SECONDS` of the video) and peer queue length, then ranked by how well the file name matches
the title and artist. Remixes, live versions and covers are rejected unless the requested title asked for them. A
wrong file is worse than a slow one, so when nothing matches well enough the bot falls back to YouTube.

**Library.** Downloaded tracks are imported into `MUSIC_DIR` as `Artist - Title [id].ext`. The index is rebuilt from
that folder on start-up, so the library is just files: back it up, edit it, or share it with slskd. Tracks that
play from YouTube are not saved.

## Configuration

Everything is an environment variable. For local runs a `.env` file in the working directory is also read (real
environment variables win). `.env.example` lists every setting with comments.

### Discord and paths

| Variable | Default | Description |
|---|---|---|
| `DISCORD_TOKEN` | *required* | Bot token. |
| `DISCORD_GUILD_ID` | unset | Register slash commands in this server only (instant). Unset registers globally. |
| `DATA_DIR` | `./data` (`/data` in Docker) | Holds downloaded tools (`bin/`). |
| `MUSIC_DIR` | `DATA_DIR/music` | The local library. |
| `LOG_LEVEL` | `INFO` | `DEBUG` adds per-poll Soulseek progress. |

### Spotify

| Variable | Default | Description |
|---|---|---|
| `SPOTIFY_CLIENT_ID` | unset | Spotify app client id. |
| `SPOTIFY_CLIENT_SECRET` | unset | Spotify app client secret. |

### yt-dlp

| Variable | Default | Description |
|---|---|---|
| `YTDLP_PATH` | `DATA_DIR/bin/yt-dlp` | Where the binary lives. Must be writable so it can update itself. |
| `YTDLP_AUTO_UPDATE` | `true` | Update on start-up, on a schedule, and after failures. |
| `YTDLP_UPDATE_INTERVAL_HOURS` | `12` | Scheduled update interval. |
| `YTDLP_UPDATE_CHANNEL` | `stable` | `stable`, `nightly` or `master`. Nightly gets YouTube fixes sooner. |
| `YTDLP_MIN_UPDATE_GAP_MINUTES` | `15` | Minimum gap between failure-triggered updates. |
| `YTDLP_COOKIES_FILE` | unset | Netscape-format cookies, if YouTube asks you to sign in. |
| `YTDLP_EXTRA_ARGS` | unset | Extra yt-dlp arguments, space separated (no quoting). |
| `YTDLP_DOWNLOAD_URL` | GitHub latest | Override the binary download URL. |

### ffmpeg and audio

| Variable | Default | Description |
|---|---|---|
| `FFMPEG_PATH` | unset (`ffmpeg` in Docker) | Force a specific binary. When unset: the PATH, then a downloaded copy in `DATA_DIR/bin`. |
| `FFMPEG_AUTO_DOWNLOAD` | `true` | Download a static build on first start if none is found (Windows and Linux). |
| `FFMPEG_DOWNLOAD_URL` | yt-dlp FFmpeg-Builds | Override the download URL (`.zip`, `.tar.xz` or a bare binary). |
| `OPUS_BITRATE_KBPS` | `128` | Opus bitrate sent to Discord. |

### Soulseek (slskd)

Leave `SLSKD_URL` unset to play everything from YouTube.

| Variable | Default | Description |
|---|---|---|
| `SLSKD_URL` | unset | slskd base URL, for example `http://slskd:5030`. |
| `SLSKD_API_KEY` | unset | API key; must match a key in `slskd.yml`. |
| `SLSKD_DOWNLOADS_DIR` | *required with `SLSKD_URL`* | slskd's downloads folder as seen by lagbot. |
| `SLSKD_ENABLED` | `true` | Set `false` to disable without removing the URL. |
| `SLSKD_IMPORT_MODE` | `move` | `move` or `copy` finished downloads into `MUSIC_DIR`. |
| `SLSKD_SEARCH_TIMEOUT_SECONDS` | `12` | How long a search runs. |
| `SLSKD_PLAY_WAIT_SECONDS` | `30` | How long playback waits before falling back to YouTube. A transfer already in progress is waited for beyond this, up to `SLSKD_ATTEMPT_TIMEOUT_SECONDS`. |
| `SLSKD_BACKGROUND_TIMEOUT_SECONDS` | `300` | Total time a background fetch may run. |
| `SLSKD_ATTEMPT_TIMEOUT_SECONDS` | `90` | Per-candidate download timeout. |
| `SLSKD_MAX_ATTEMPTS` | `3` | Candidates to try per track. |
| `SLSKD_MAX_CONCURRENT_FETCHES` | `2` | Simultaneous Soulseek fetches. |
| `SLSKD_FAILURE_COOLDOWN_MINUTES` | `30` | After a miss, skip Soulseek for that track for this long. |
| `SLSKD_MIN_BITRATE` | `192` | Minimum bitrate for lossy files (lossless always passes). |
| `SLSKD_ALLOWED_EXTENSIONS` | `flac,mp3,ogg,opus,m4a` | Accepted file types. |
| `SLSKD_DURATION_TOLERANCE_SECONDS` | `10` | Max difference between file length and video length. |
| `SLSKD_MAX_PEER_QUEUE` | `100` | Ignore peers with a longer upload queue. |
| `SLSKD_MIN_MATCH_SCORE` | `0.6` | Minimum file-name match score (0 to 1). |

### Player

| Variable | Default | Description |
|---|---|---|
| `IDLE_DISCONNECT_SECONDS` | `300` | Leave the voice channel this long after the queue ends. |
| `MAX_QUEUE_SIZE` | `200` | Per-server queue limit. |
| `PREFETCH_DEPTH` | `3` | How many upcoming tracks are looked up on Soulseek ahead of time. |
| `PREBUFFER_TIMEOUT_SECONDS` | `30` | How long to wait for the first audio before treating a stream as failed. |
| `PANEL_BUMP_AFTER_MESSAGES` | `10` | Repost the player panel once this many messages sit below it while the bot is active. `0` disables bumping. |
| `PANEL_BUMP_MIN_INTERVAL_MINUTES` | `10` | Never repost the panel more often than this. |
## Running

### Docker Compose (bot + slskd)

The stack is described in `docker-compose.yml`:

| Volume | Mount | Purpose |
|---|---|---|
| `lagbot-data` | `/data` | The self-updating yt-dlp binary. |
| `music` | `/data/music` | The local library. slskd also shares it read-only so you give back what you download. |
| `slskd-downloads` | `/downloads` | Where slskd saves finished downloads before lagbot imports them. |
| `slskd-app` | `/app` (slskd) | slskd's own state and configuration. |

A one-shot `init` service makes the volumes writable for UID 1000 (the user both containers run as) and installs
`slskd/slskd.yml`. Re-run `docker compose up -d` after editing that file.

### Bot only (no Soulseek)

```bash
docker run -d --name lagbot --restart unless-stopped \
  --env-file .env -v lagbot-data:/data \
  azhrei251/lagbot:latest
```

### Run from source

Requirements: **JDK 25** and [`deno`](https://deno.com) on the PATH (yt-dlp uses a JavaScript runtime to solve
YouTube's challenges). ffmpeg is found or downloaded automatically (on macOS, `brew install ffmpeg`).

```bash
cp .env.example .env     # set DISCORD_TOKEN
./gradlew run
```

If neither `FFMPEG_PATH`, the PATH nor the automatic download gives a working ffmpeg, the bot exits at start-up with a
message saying so.

### Published images

CI publishes to Docker Hub as `azhrei251/lagbot` for `linux/amd64` and `linux/arm64` on every successful push to
`master`, tagged `latest`, the project version (for example `2.0.1`) and `sha-<commit>`. Pin the version tag
if you want to control when you upgrade.

## Operations

**Logs.** `docker compose logs -f lagbot`. Output from yt-dlp and ffmpeg is prefixed `[yt-dlp]` / `[ffmpeg]`, and each
Soulseek search logs how many files and peers it found and why candidates were rejected.

**Upgrading.** `docker compose pull && docker compose up -d`. The library and yt-dlp binary live in volumes and are
kept. The queue is held in memory and is lost on restart.

**yt-dlp updates.** yt-dlp is updated on start-up, every `YTDLP_UPDATE_INTERVAL_HOURS`, and after a playback or lookup
failure that looks like a stale extractor. Each playback starts a fresh process, so an update applies to the next
track with no restart.

**Backups.** The only state worth backing up is the library (`music` volume / `MUSIC_DIR`).

**Security.**
- Treat `DISCORD_TOKEN`, `SLSKD_API_KEY`, the Spotify secret and any cookies file as secrets. A cookies file is
  effectively your Google login.
- slskd's web UI is published on port `5030`. Bind it to `127.0.0.1:5030:5030` if the host is reachable from outside,
  and change the default web login in `slskd.yml`.
- The container runs as an unprivileged user (UID 1000) and the bot needs no privileged gateway intents.

## Troubleshooting

| Symptom | Likely cause and fix |
|---|---|
| Slash commands don't appear | Global commands take up to an hour. Set `DISCORD_GUILD_ID` for instant registration, and check the invite included the `applications.commands` scope. |
| Bot joins voice but is silent | Check it has **Connect** and **Speak**. The logs show `Discord started pulling audio …` once audio flows. If that line never appears, check the voice connection and that the JVM runs with `--enable-native-access` (the start script and image already do). |
| Exits at start-up about ffmpeg | No working ffmpeg was found and the download failed. Install ffmpeg, or set `FFMPEG_PATH`. |
| YouTube playback fails | See [YouTube](#youtube) below. |
| First play of a track uses YouTube, later plays use the library | Expected: Soulseek was too slow for the first play and finished in the background. Raise `SLSKD_PLAY_WAIT_SECONDS` to wait longer. |
| Soulseek never finds anything | Set `LOG_LEVEL=DEBUG` and read the `slskd search` lines. `0 files` points at slskd (login, API key, connection); *found but none acceptable* lists the reasons (extension, bitrate, duration, name mismatch), which you can loosen with the `SLSKD_*` settings. |
| Permission errors on the volumes | The containers run as UID 1000. Make sure the volumes are owned by it (the compose `init` service does this). |
| The player panel doesn't appear | The bot needs **Send Messages** and **Embed Links** in that channel. The logs show `Could not send embed to channel …` when it can't. |
| The panel never moves to the bottom | The bot needs **Read Message History** in the channel. The logs show `Can't check whether the panel … is buried` once if it is missing. |

### YouTube

When a stream produces no audio, the bot says why in Discord (the last error line from yt-dlp or ffmpeg) and logs
it. To reproduce outside the bot:

```bash
docker compose exec lagbot /data/bin/yt-dlp -v -f bestaudio -o /dev/null "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
```

Common causes:
- **"Sign in to confirm you're not a bot":** the host's IP is flagged. Export your browser cookies (Netscape format),
  mount the file writable into the container (yt-dlp refreshes it), and set `YTDLP_COOKIES_FILE`. There is a
  commented example in `docker-compose.yml`.
- **No JavaScript runtime:** start-up logs a warning if `deno` is missing. The Docker image includes it.
- **A stale yt-dlp:** it updates automatically; `YTDLP_UPDATE_CHANNEL=nightly` gets fixes sooner.

## Development

Requirements: JDK 25 and Gradle 9.1+ (the wrapper is used).

```bash
./gradlew test    # unit tests
./gradlew build   # compile, test and package
./gradlew run     # run locally using ./.env
```

Unit tests cover the Ogg/Opus demuxer, title cleaning, candidate ranking, config parsing and the Spotify client
(against a mock HTTP engine). The Discord, yt-dlp, ffmpeg and slskd integrations are exercised by running the bot.

### Layout

```
src/main/kotlin/com/azhapps/lagbot/
  Main.kt                      composition root: the only place that picks concrete implementations
  config/                      environment + .env parsing, typed AppConfig
  discord/                     DiscordGateway, VoiceConnector, CommandInvocation (library-neutral interfaces)
    jda/                       JDA + jda-ktx + JDAVE implementation
  audio/                       Opus frame sources, ffmpeg pipeline and manager, Ogg/Opus demuxer
  media/                       YouTube / library / fetcher interfaces, TrackResolver
    ytdlp/                     yt-dlp lookup and the self-updating binary manager
    slskd/                     Soulseek client (slskd REST API), title parsing, candidate ranking
    spotify/                   Spotify Web API client
  player/                      per-server queue and playback loop
  commands/                    slash commands mapped onto the player, help text
  http/                        Ktor client factory and file downloader
```

Third-party integrations sit behind small interfaces, so replacing one means writing one class and changing one line
in `Main.kt`:

| Integration | Interface | Implementation |
|---|---|---|
| Discord gateway, commands, voice | `DiscordGateway` (`MessageSender`, `VoiceConnector`) | `JdaDiscordGateway` |
| YouTube metadata and streaming | `YoutubeClient` | `YtDlpClient` |
| Audio transcoding | `AudioPipeline` | `FfmpegAudioPipeline` |
| Soulseek | `SoulseekClient` | `SlskdClient` |
| Spotify | `SpotifyClient` | `SpotifyApiClient` |
| File download | `FileDownloader` | `KtorFileDownloader` |

### CI and releases

A single GitHub Actions workflow runs on pull requests and pushes to `master`: unit tests, the Gradle build, and a
multi-arch Docker build. On a push to `master`, and only if the tests passed, it publishes the image to Docker Hub.
Publishing needs the repository secrets `DOCKERHUB_USERNAME` and `DOCKERHUB_TOKEN`. To cut a release, change
`version` in `build.gradle.kts` and merge; the image is tagged with it.

### Design notes

- **JDA, not Kord.** Discord requires DAVE end-to-end encryption for voice, which JDA 6 supports through JDAVE
  (this needs Java 25). Kord's voice module does not.
- **yt-dlp, not Lavaplayer.** YouTube extraction breaks often; yt-dlp is fixed quickly and can be updated at runtime
  without redeploying the bot.
- **Opus passthrough.** ffmpeg produces Opus directly, so the JVM never decodes or encodes audio.

## Limitations

- The queue is in memory and is lost on restart.
- For YouTube playlist links only the first track is used.
- Spotify albums/playlists are limited to 25 tracks; private and Spotify-curated playlists can't be read.
- No pause, seek or volume control.
- Every member who can use the commands can control the queue; there are no per-user permissions.

## Legal

lagbot is meant for private servers. You are responsible for complying with the terms of YouTube, Spotify and the
Soulseek network, and with the copyright law that applies to you.

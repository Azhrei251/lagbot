# lagbot

Version `2.0.0-alpha` · root package `com.azhapps.lagbot`

A private Discord music bot in Kotlin. Slash commands only (it never reads chat), JDA + jda-ktx for Discord,
Ktor for HTTP, `yt-dlp` + `ffmpeg` for YouTube, and optional [slskd](https://github.com/slskd/slskd) so tracks are
played from a local library when possible, with YouTube as the fallback.

> **Status: written but not compiled or run.** It was produced in a sandbox with no network access, so nothing
> here has been through a Gradle build, the unit tests, or a real Discord/slskd/YouTube session. See
> [Things to verify first](#things-to-verify-first).

## How playback works

```
/play <link or words>
   └─ yt-dlp looks up title / duration / id
        └─ queued; the next few queued tracks are prefetched in the background
             └─ when a track is due:
                  1. local library has it?            → play the file
                  2. slskd configured?                → search + download (time-boxed, default 30 s, extended while a transfer is in progress)
                       found in time?                 → import into the library, play the file
                       too slow / not found?          → fall back to YouTube; the download keeps going
                                                        in the background so next time it is local
                  3. YouTube: yt-dlp → ffmpeg → Opus  → play the stream
                       produced no audio?             → update yt-dlp, retry once, else skip the track
```

Whatever the source, audio ends up as 20 ms Opus frames (ffmpeg → Ogg → a small demuxer) that JDA sends as-is.
The bot posts short status messages in the channel where a command was last used (what it is looking up, where
the audio came from, why it fell back, when the queue ends).

### Commands

| Command | What it does |
|---|---|
| `/play <link or words>` | Queue a YouTube link or search; starts playing if idle. You must be in a voice channel. |
| `/start` | Start or resume the queue in your voice channel. |
| `/stop` | Stop and leave the voice channel. The queue is kept; `/start` resumes. |
| `/skip` | Skip the current track. |
| `/queue` | Show the current track and what is next. |
| `/clear` | Remove all upcoming tracks (the current one finishes). |
| `/loop [enabled]` | Repeat the whole queue; toggles if you don't choose. |
| `/help` | Explain the above in Discord. |

Only the first result is used for playlist links. The queue lives in memory and is lost on restart.

### yt-dlp updates without a redeploy

The bot downloads the standalone yt-dlp binary on first start into `YTDLP_PATH` (the `/data` volume in Docker) and
runs `yt-dlp -U` on start-up, every `YTDLP_UPDATE_INTERVAL_HOURS` (default 12), and whenever playback or a lookup
fails in a way that looks like a stale extractor (rate limited by `YTDLP_MIN_UPDATE_GAP_MINUTES`). Each playback
spawns a fresh process, so an update applies to the very next track. Set `YTDLP_UPDATE_CHANNEL=nightly` to get
YouTube fixes sooner. Disable with `YTDLP_AUTO_UPDATE=false`.

## Setup

### Discord application
1. Create an application + bot at <https://discord.com/developers/applications> and copy the bot token.
2. Invite it with the scopes `bot` and `applications.commands` and the permissions *View Channels*,
   *Send Messages*, *Connect*, *Speak*. No privileged intents are needed.

### Run locally
Requirements: **JDK 25** and [`deno`](https://deno.com) on the PATH (yt-dlp uses a JavaScript runtime for YouTube).
ffmpeg is found automatically: `FFMPEG_PATH` if set, else the PATH, else a static build is downloaded once into
`DATA_DIR/bin` on first start (Windows and Linux; on macOS install it with `brew install ffmpeg`). If none of that
works the bot exits at start-up with a message saying so, instead of failing on every track. Linux x64/arm64, Windows x64 and macOS native libraries for DAVE are bundled.

```bash
cp .env.example .env        # set DISCORD_TOKEN (and DISCORD_GUILD_ID for instant command updates)
gradle wrapper              # once, to generate ./gradlew (or just use an installed Gradle 9.1+)
./gradlew run               # settings are read from ./.env and the environment
./gradlew test
```

### Run with Docker (bot + slskd)
```bash
cp .env.example .env                       # DISCORD_TOKEN, SLSKD_API_KEY
cp slskd/slskd.yml.example slskd/slskd.yml # Soulseek login, web login, the same API key
docker compose up -d --build
```
Forward TCP `50300` to the host so Soulseek peers can reach you. The compose file shares the library
(`/data/music`) read-only with slskd so you give back what you download.

Bot only (no slskd): leave `SLSKD_URL` empty.
```bash
docker build -t lagbot .
docker run -d --name lagbot --env-file .env -v lagbot-data:/data lagbot
```

### Configuration
Everything is an environment variable (a local `.env` file is also read; real environment variables win).
`.env.example` lists every setting with its default and a short explanation.

## Troubleshooting YouTube playback

When a stream produces no audio the bot now says why in Discord (the last error line from yt-dlp/ffmpeg) and logs
every stderr line as `[yt-dlp] …` / `[ffmpeg] …`. To reproduce outside the bot, run yt-dlp exactly as it does:

```bash
docker compose exec lagbot /data/bin/yt-dlp -v -f bestaudio -o /dev/null "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
```

Common causes: *"Sign in to confirm you're not a bot"* (the host's IP is flagged; use `YTDLP_COOKIES_FILE`, see
`docker-compose.yml`), no JavaScript runtime (start-up logs a warning if `deno` is missing), or a stale yt-dlp
(the bot updates it automatically, `YTDLP_UPDATE_CHANNEL=nightly` gets fixes sooner).

## Project layout

```
src/main/kotlin/com/azhapps/lagbot/
  Main.kt                      composition root - the only place that picks concrete implementations
  config/                      env + .env parsing, typed AppConfig
  discord/                     DiscordGateway, VoiceConnector, CommandInvocation …  (library-neutral interfaces)
    jda/JdaDiscordGateway.kt   JDA + jda-ktx + JDAVE implementation
  audio/                       OpusFrameSource, ffmpeg pipeline, Ogg/Opus demuxer
  media/                       YoutubeClient, LocalLibrary, TrackFetcher, TrackResolver
    ytdlp/                     yt-dlp lookup + self-updating binary manager
    slskd/                     SoulseekClient (+ Ktor-based slskd client), title parsing, candidate ranking
  player/                      per-guild queue + playback loop
  commands/CommandRouter.kt    slash command → player calls, help text
  http/                        Ktor client factory, file downloader
```

Third-party integrations sit behind small interfaces, so swapping one means writing one class and changing one
line in `Main.kt`:

| Integration | Interface | Current implementation |
|---|---|---|
| Discord gateway, slash commands, voice | `DiscordGateway` (`MessageSender`, `VoiceConnector`) | `JdaDiscordGateway` |
| YouTube metadata + stream | `YoutubeClient` | `YtDlpClient` |
| Audio transcoding | `AudioPipeline` | `FfmpegAudioPipeline` |
| Soulseek | `SoulseekClient` | `SlskdClient` (Ktor) |
| File download (yt-dlp binary) | `FileDownloader` | `KtorFileDownloader` |

## Why JDA rather than Kord

Discord has required end-to-end encrypted voice (DAVE) since March 2026. JDA supports it from 6.3 via
[JDAVE](https://github.com/MinnDevelopment/jdave) (needs Java 25 and `--enable-native-access`, already set in the
start script). I could not find DAVE support in Kord's voice module, so the bot uses JDA for everything.

## Things to verify first

I could not resolve dependencies or compile, so expect to fix a few small things on the first build:

1. **Dependency versions** (`gradle/libs.versions.toml`): the `jda-ktx` version is a guess, so check Maven Central for the
   newest release that targets JDA 6.5. The JDAVE version and native artifact names (`jdave-native-*`) come from its
   README. Kotlin 2.4.0 / coroutines 1.11.0 / JDA 6.5.0 follow jda-ktx's README.
2. **jda-ktx / JDA 6 API usage**: `light(...)`, `listener<T>`, `await()` and the JDA calls in `JdaDiscordGateway` were
   written from memory of the 5.x/6.x API.
3. **slskd API** (`SlskdClient`): the endpoints, request bodies and download/batch models were checked against
   slskd's `swagger.json` (v0); the per-user `POST /transfers/downloads/{username}` is obsolete, so downloads use
   `POST /transfers/downloads/batches`. Searches send only `id` + `searchText` (slskd's own defaults, like its web UI),
   and the bot ends the search itself after `SLSKD_SEARCH_TIMEOUT_SECONDS`, so no timeout unit is involved (the swagger
   says seconds, but an early version of this client that trusted that found nothing). The swagger does not describe
   the JSON of a search's state or responses, nor the `X-API-Key` header, so those follow slskd's docs. Run with
   `LOG_LEVEL=DEBUG` to see per-poll search progress; at INFO each search logs how many files/peers it found and why
   candidates were rejected.
4. **Docker**: the `gradle:jdk25`, `eclipse-temurin:25-jre` and `denoland/deno:bin` tags, the compose volume ownership
   (`init` service, UID 1000), and the slskd config keys are untested.
5. **Behaviour**: the Soulseek ranking thresholds, the 30 s fallback window and the "no audio → update yt-dlp"
   heuristic are reasonable first guesses and will need tuning against real results.

Tests (`./gradlew test`) cover the Ogg demuxer, title cleaning, candidate ranking and config parsing; the
Discord, yt-dlp, ffmpeg and slskd integrations have none.

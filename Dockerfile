# syntax=docker/dockerfile:1

# ---- build -----------------------------------------------------------------
# JDK 25 is required (JDAVE uses the Foreign Function & Memory API). If this tag does not exist,
# pick any gradle image that ships JDK 25 (Gradle 9.1+).
# --platform=$BUILDPLATFORM: the build output (jars) is platform independent, so Gradle always runs natively
# on the build machine instead of under QEMU emulation when building the arm64 image.
FROM --platform=$BUILDPLATFORM gradle:jdk25 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY src ./src
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon installDist -x test

# ---- runtime ---------------------------------------------------------------
FROM eclipse-temurin:25-jre

RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
 && rm -rf /var/lib/apt/lists/*

# yt-dlp needs a JavaScript runtime to solve YouTube's challenges.
COPY --from=denoland/deno:bin /deno /usr/local/bin/deno

# Non-root user. UID 1000 matches the default slskd user so both can share volumes.
RUN (userdel -r ubuntu 2>/dev/null || true) \
 && useradd --uid 1000 --create-home --shell /usr/sbin/nologin lagbot \
 && mkdir -p /data && chown lagbot:lagbot /data

COPY --from=build /src/build/install/lagbot /app

# /data holds the self-updating yt-dlp binary (/data/bin) and the local library (/data/music).
ENV DATA_DIR=/data \
    MUSIC_DIR=/data/music \
    YTDLP_PATH=/data/bin/yt-dlp \
    FFMPEG_PATH=ffmpeg

USER lagbot
WORKDIR /data
VOLUME /data
ENTRYPOINT ["/app/bin/lagbot"]

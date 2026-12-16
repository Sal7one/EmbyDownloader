FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY server/ ./
RUN chmod +x gradlew && ./gradlew --no-daemon installDist

FROM eclipse-temurin:21-jre
RUN groupadd -r embydl && useradd -r -g embydl -d /data embydl \
    && mkdir -p /data/downloads /data/state \
    && chown -R embydl:embydl /data
WORKDIR /app
COPY --from=build /src/build/install/emby-media-downloader-server /app
USER embydl
ENV PORT=8080 \
    BIND_HOST=0.0.0.0 \
    DOWNLOAD_DIR=/data/downloads \
    STATE_DIR=/data/state
EXPOSE 8080
VOLUME ["/data"]
ENTRYPOINT ["/app/bin/emby-media-downloader-server"]

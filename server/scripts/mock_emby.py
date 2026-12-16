#!/usr/bin/env python3
"""Local mock Emby server for manual and integration testing.

Supports authentication, item metadata, PlaybackInfo, season episode lists,
Static=true streaming with Range/If-Range/ETag, and 3-tier subtitle delivery.

Example:
    python3 server/scripts/mock_emby.py --port 8901 --file /tmp/sample.mkv
"""
import argparse
import json
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = "MOCK-TOKEN-123"
SERVER_ID = "mock-server-1"
USER_ID = "user-1"
MOVIE_ID = "movie-1"
SOURCE_ID = "source-1"
SEASON_ID = "season-1"
ETAG = '"mock-etag-v1"'

DATA = b""

SAMPLE_SRT = (
    "\ufeff1\r\n"
    "00:00:01.200 --> 00:00:03.400 align:middle\r\n"
    "Welcome to the sample video.\r\n\r\n"
    "00:00:04.000 --> 00:00:06.500\r\n"
    "مرحبا بك في العرض التجريبي\r\n"
).encode("utf-8")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("mock-emby: " + fmt % args + "\n")

    def _json(self, code, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _bytes(self, code, content_type, body, extra_headers=None):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _authorized(self):
        return self.headers.get("X-Emby-Token") == TOKEN

    def do_POST(self):
        path = self.path.split("?")[0]
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length) if length > 0 else b"{}"
        if path == "/Users/AuthenticateByName":
            if "X-Emby-Authorization" not in self.headers:
                return self._json(401, {"error": "missing client header"})
            body = json.loads(raw or b"{}")
            if body.get("Username") != "demo" or body.get("Pw") != "demo-pass":
                return self._json(401, {"error": "bad credentials"})
            return self._json(200, {
                "AccessToken": TOKEN,
                "ServerId": SERVER_ID,
                "User": {"Id": USER_ID, "Name": "demo"},
            })

        if not self._authorized():
            return self._json(401, {"error": "unauthorized"})

        if path == f"/Items/{MOVIE_ID}/PlaybackInfo":
            return self._json(200, {
                "PlaySessionId": "mock-play-session",
                "MediaSources": [{
                    "Id": SOURCE_ID,
                    "Container": "mkv",
                    "Size": len(DATA),
                    "MediaType": "Video",
                    "SupportsDirectPlay": True,
                    "DefaultSubtitleStreamIndex": 3,
                    "MediaStreams": [
                        {"Type": "Video", "Index": 0, "Codec": "h264"},
                        {"Type": "Audio", "Index": 1, "Codec": "aac", "Language": "eng"},
                        {"Type": "Subtitle", "Index": 2, "Codec": "pgssub", "Language": "eng", "IsTextSubtitleStream": False},
                        {"Type": "Subtitle", "Index": 3, "Codec": "subrip", "Language": "eng", "IsTextSubtitleStream": True, "IsDefault": True},
                        {
                            "Type": "Subtitle", "Index": 4, "Codec": "srt", "Language": "ar",
                            "IsTextSubtitleStream": True, "IsExternal": True,
                            "DeliveryUrl": f"/Videos/{MOVIE_ID}/{SOURCE_ID}/Subtitles/4/0/Stream.srt?api_key={TOKEN}",
                        },
                    ],
                }],
            })

        return self._json(404, {"error": "not found"})

    def do_GET(self):
        if not self._authorized():
            return self._json(401, {"error": "unauthorized"})
        path = self.path.split("?")[0]
        if path == f"/Users/{USER_ID}/Items/{MOVIE_ID}":
            return self._json(200, {
                "Id": MOVIE_ID,
                "Name": "Sample Feature",
                "Type": "Movie",
                "ProductionYear": 2025,
                "MediaType": "Video",
                "Container": "mkv",
                "MediaSources": [{
                    "Id": SOURCE_ID,
                    "Container": "mkv",
                    "Size": len(DATA),
                    "MediaType": "Video",
                    "IsInfiniteStream": False,
                    "MediaStreams": [
                        {"Type": "Subtitle", "Index": 2, "Codec": "pgssub", "Language": "eng", "IsTextSubtitleStream": False},
                        {"Type": "Subtitle", "Index": 3, "Codec": "subrip", "Language": "eng", "IsTextSubtitleStream": True},
                    ],
                }],
            })
        if path == f"/Users/{USER_ID}/Items/{SEASON_ID}":
            return self._json(200, {
                "Id": SEASON_ID,
                "Name": "Season 1",
                "Type": "Season",
                "SeriesId": "series-1",
                "SeriesName": "Sample Show",
            })
        if path == "/Shows/series-1/Episodes":
            return self._json(200, {
                "Items": [{
                    "Id": MOVIE_ID,
                    "Name": "Pilot",
                    "Type": "Episode",
                    "MediaType": "Video",
                    "SeriesName": "Sample Show",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 1,
                    "Container": "mkv",
                    "MediaSources": [{"Id": SOURCE_ID, "Container": "mkv", "Size": len(DATA), "MediaType": "Video"}],
                }],
            })
        if path in (
            f"/Videos/{MOVIE_ID}/{SOURCE_ID}/Subtitles/3/Stream.srt",
            f"/Videos/{MOVIE_ID}/{SOURCE_ID}/Subtitles/4/0/Stream.srt",
        ):
            return self._bytes(200, "application/x-subrip; charset=utf-8", SAMPLE_SRT)
        if path == f"/Videos/{MOVIE_ID}/stream":
            return self._stream()
        return self._json(404, {"error": "not found"})

    def _stream(self):
        total = len(DATA)
        rng = self.headers.get("Range")
        if_range = self.headers.get("If-Range")
        if rng and (not if_range or if_range == ETAG):
            match = re.match(r"bytes=(\d+)-(\d*)$", rng)
            if not match:
                return self._json(416, {"error": "bad range"})
            start = int(match.group(1))
            end = int(match.group(2)) if match.group(2) else total - 1
            end = min(end, total - 1)
            if start > end:
                return self._json(416, {"error": "bad range"})
            chunk = DATA[start:end + 1]
            return self._bytes(
                206,
                "video/x-matroska",
                chunk,
                {"Content-Range": f"bytes {start}-{end}/{total}", "Accept-Ranges": "bytes", "ETag": ETAG},
            )
        return self._bytes(200, "video/x-matroska", DATA, {"Accept-Ranges": "bytes", "ETag": ETAG})


def main():
    global DATA
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8901)
    parser.add_argument("--file", required=True)
    args = parser.parse_args()
    with open(args.file, "rb") as handle:
        DATA = handle.read()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    sys.stderr.write(f"mock-emby: listening on 127.0.0.1:{args.port} ({len(DATA)} bytes)\n")
    server.serve_forever()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""A stand-in for an Immich server, for the check on the TV emulator.

It lists an album's photos the way each version of Immich does (2, 3.0, 3.2 and later, 4), needs a
key, and holds photos that are NOT in the album, which TunaHome must never ask for. Photos are
plain pictures: green in the album, magenta outside it.

  fake-immich.py <port>        /__set?version=3.4&rogue=0 changes it, /__log says what was asked
"""
import json, re, struct, sys, zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

ALBUM = "11111111-1111-4111-8111-111111111111"
SHARED = "22222222-2222-4222-8222-222222222222"
KEYS = {"good-key": {"album.read", "asset.read", "asset.view"}, "small-key": {"album.read", "asset.view"}}
state = {"version": (4, 0), "rogue": False}
log = []


def asset(n, inside, kind="IMAGE"):
    return {"id": "%s-0000-4000-8000-%012d" % ("aaaaaaaa" if inside else "bbbbbbbb", n), "type": kind, "isTrashed": False,
            "originalFileName": "photo%d.jpg" % n, "localDateTime": "2024-05-12T10:00:00.000Z", "tags": [], "duration": None,
            "exifInfo": {"city": "Lisbon", "country": "Portugal", "iso": 100}, "people": [{"name": "Someone"}]}


inside = [asset(1, True), asset(2, True), asset(3, True), asset(4, True, "VIDEO")]
outside = [asset(n, False) for n in range(1, 31)]


def png(width, height, rgb):
    row = b"\0" + bytes(rgb) * width
    def part(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + part(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + part(b"IDAT", zlib.compress(row * height, 1)) + part(b"IEND", b""))


# The second photo is a tall one
pictures = {True: png(2160, 1440, (0, 190, 60)), False: png(2160, 1440, (220, 0, 220))}
tall = png(1440, 2160, (0, 190, 60))


class Immich(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def answer(self, code, body, kind="application/json"):
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def allowed(self, permission):
        may = KEYS.get(self.headers.get("x-api-key", ""))
        if may is None:
            self.answer(401, {"message": "Invalid API key"})
            return False
        if permission not in may:
            self.answer(403, {"message": "Missing required permission: " + permission})
            return False
        return True

    def album(self, full):
        a = {"id": ALBUM, "albumName": "TV wall", "assetCount": len(inside), "shared": False, "description": None,
             "albumUsers": [{"user": {"id": "x", "name": "Owner"}, "role": "editor"}]}
        if full and state["version"][0] < 3:
            a["assets"] = inside
        return a

    def do_GET(self):
        url = urlparse(self.path)
        ask = {k: v[0] for k, v in parse_qs(url.query).items()}
        if url.path == "/__set":
            if "version" in ask:
                state["version"] = tuple(int(x) for x in ask["version"].split("."))
            if "rogue" in ask:
                state["rogue"] = ask["rogue"] == "1"
            if "add" in ask:
                inside.append(asset(int(ask["add"]), True))
            return self.answer(200, {"ok": True})
        if url.path == "/__log":
            return self.answer(200, "\n".join(log).encode(), "text/plain")
        log.append("GET " + self.path)
        major, minor = state["version"]
        if url.path == "/api/server/ping":
            return self.answer(200, {"res": "pong"})
        if url.path == "/api/server/version":
            return self.answer(200, {"major": major, "minor": minor, "patch": 1})
        if url.path == "/api/albums":
            if not self.allowed("album.read"):
                return
            other = {"id": SHARED, "albumName": "Shared with me", "assetCount": 0, "shared": True}
            if ask.get("isShared" if major >= 3 else "shared") == "true":
                return self.answer(200, [other])
            return self.answer(200, [self.album(False)])
        if url.path == "/api/albums/" + ALBUM:
            return self.allowed("album.read") and self.answer(200, self.album(True))
        photo = re.fullmatch(r"/api/assets/([0-9a-f-]+)/thumbnail", url.path)
        if photo:
            if not self.allowed("asset.view"):
                return
            found = [a for a in inside + outside if a["id"] == photo.group(1)]
            if not found or ask.get("size") != "preview":
                return self.answer(400, {"message": "Not found or no asset.view access"})
            is_tall = photo.group(1) == inside[1]["id"]
            return self.answer(200, tall if is_tall else pictures[photo.group(1).startswith("a")], "image/png")
        self.answer(404, {"message": "Cannot GET " + url.path})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        log.append("POST " + self.path + " " + json.dumps(body))
        if self.path != "/api/search/metadata":
            return self.answer(404, {"message": "Cannot POST"})
        if not self.allowed("asset.read"):
            return
        # Pages of two whatever was asked, so there's always more than one
        by_filter = state["version"] >= (3, 2)
        if state["rogue"]:
            # A version that doesn't know the question: everything it has
            chosen = inside + outside
        elif by_filter:
            if "filter" not in body or {"albumIds", "page", "type"} & set(body):
                return self.answer(400, {"message": "Validation failed"})
            f = body["filter"]
            chosen = [a for a in inside if a["type"] == f["type"]["eq"]] if f["albumIds"]["any"] == [ALBUM] else []
        else:
            if set(body) - {"albumIds", "type", "page", "size"}:
                return self.answer(400, {"message": "Validation failed"})
            chosen = [a for a in inside if a["type"] == body["type"]] if body["albumIds"] == [ALBUM] else []
        start = int(str(body.get("cursor", "c0"))[1:]) if by_filter else (body.get("page", 1) - 1) * 2
        items = chosen[start:start + 2]
        more = start + 2 < len(chosen)
        found = {"items": items, "count": len(items)}
        if by_filter:
            found["nextCursor"] = "c%d" % (start + 2) if more else None
            if state["version"] < (4, 0):
                found.update({"total": len(chosen), "nextPage": None, "facets": []})
        else:
            found.update({"total": len(chosen), "nextPage": str(start // 2 + 2) if more else None, "facets": []})
        self.answer(200, {"albums": {"items": [], "count": 0, "total": 0, "facets": []}, "assets": found})


ThreadingHTTPServer(("0.0.0.0", int(sys.argv[1])), Immich).serve_forever()

#!/usr/bin/env python3
"""Serve the scene and Zen's current media on localhost."""
import importlib.util
import json
import mimetypes
import subprocess
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlsplit

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('now_playing', HERE / '../../tools/now-playing/now-playing.py')
now_playing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(now_playing)


class Handler(SimpleHTTPRequestHandler):
    def do_GET(self):
        if urlsplit(self.path).path == '/art':
            return self.art()
        if self.path != '/now-playing':
            return super().do_GET()
        try:
            track = now_playing.current_track()
            data = dict(zip(('status', 'title', 'artist', 'art'), track)) if track else None
        except (subprocess.SubprocessError, OSError, ValueError, KeyError):
            data = None
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)


    def art(self):
        try:
            track = now_playing.current_track()
            url = urlsplit(track[3] if track else '')
            path = Path(unquote(url.path)).resolve()
            cache = (Path.home() / '.zen/firefox-mpris').resolve()
            if url.scheme != 'file' or url.netloc or not path.is_relative_to(cache):
                raise ValueError('Invalid artwork path')
            body = path.read_bytes()
        except (subprocess.SubprocessError, OSError, ValueError, KeyError):
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header('Content-Type', mimetypes.guess_type(path.name)[0] or 'application/octet-stream')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

if __name__ == '__main__':
    print('Starting soon: http://127.0.0.1:8765/', flush=True)
    ThreadingHTTPServer(('127.0.0.1', 8765), partial(Handler, directory=str(HERE))).serve_forever()

#!/usr/bin/env python3
"""A stand-in for Arsenal C2's POST /api/upload, for scripts/test-publish-example-ac2.sh (#156), and its
GET /api/plugins/<pkg>/versions, for scripts/ac2-host-gate.sh in scripts/test-publish-example.sh (#380).

    fake-arsenal.py <dir>

Listens on 127.0.0.1 on a free port and writes the port to <dir>/port. Each POST is answered with
<dir>/status (an HTTP status) and <dir>/response (a JSON body), and recorded in <dir>/request.json:
method, path, query, the Authorization header, the multipart fields in order, and the file part's name,
filename, content type, size and sha256, and appended to <dir>/requests.jsonl. Fields after the file part are
recorded too, flagged, because AC2 ignores them. Each GET is answered with <dir>/get-status and <dir>/get-response, and recorded (method, path,
query, Authorization header) in <dir>/get-request.json. Standard library only.
"""
import hashlib
import json
import os
import sys
from email.parser import BytesParser
from email.policy import HTTP
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qsl, urlsplit

DIR = sys.argv[1]


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        url = urlsplit(self.path)
        record = {
            "method": "POST",
            "path": url.path,
            "query": parse_qsl(url.query, keep_blank_values=True),
            "authorization": self.headers.get("Authorization"),
            "fields": [],
            "file": None,
            "fields_after_file": [],
        }
        msg = BytesParser(policy=HTTP).parsebytes(
            b"Content-Type: " + self.headers.get("Content-Type", "").encode() + b"\r\n\r\n" + raw
        )
        for part in msg.iter_parts() if msg.is_multipart() else []:
            name = part.get_param("name", header="content-disposition")
            filename = part.get_param("filename", header="content-disposition")
            body = part.get_payload(decode=True) or b""
            if filename is not None:
                record["file"] = {
                    "name": name,
                    "filename": filename,
                    "type": part.get_content_type(),
                    "size": len(body),
                    "sha256": hashlib.sha256(body).hexdigest(),
                }
            elif record["file"] is None:
                record["fields"].append([name, body.decode("utf-8")])
            else:
                record["fields_after_file"].append([name, body.decode("utf-8")])
        with open(os.path.join(DIR, "request.json"), "w") as f:
            json.dump(record, f)
        with open(os.path.join(DIR, "requests.jsonl"), "a") as f:
            f.write(json.dumps(record) + "\n")
        with open(os.path.join(DIR, "status")) as f:
            status = int(f.read().strip())
        with open(os.path.join(DIR, "response"), "rb") as f:
            out = f.read()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def do_GET(self):
        url = urlsplit(self.path)
        with open(os.path.join(DIR, "get-request.json"), "w") as f:
            json.dump({
                "method": "GET",
                "path": url.path,
                "query": parse_qsl(url.query, keep_blank_values=True),
                "authorization": self.headers.get("Authorization"),
            }, f)
        with open(os.path.join(DIR, "get-status")) as f:
            status = int(f.read().strip())
        with open(os.path.join(DIR, "get-response"), "rb") as f:
            out = f.read()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *args):
        pass


server = HTTPServer(("127.0.0.1", 0), Handler)
with open(os.path.join(DIR, "port.tmp"), "w") as f:
    f.write(str(server.server_address[1]))
os.replace(os.path.join(DIR, "port.tmp"), os.path.join(DIR, "port"))
server.serve_forever()

"""Verify the monitor's real nginx template against a deterministic JSON upstream."""

import gzip
import json
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, stderr=subprocess.STDOUT).strip()


def main():
    template = Path(__file__).resolve().parents[1] / "monitor/nginx.conf.template"
    body = json.dumps({"items": [{"id": i, "title": "A representative news story " * 8}
                                 for i in range(100)], "total": 100}, separators=(",", ":")).encode()
    error_body = b'{"error":"invalid hours"}'
    config = template.read_text().replace("${ENGINE_URL}", "http://127.0.0.1:8081")
    config += "\nserver { listen 8081; default_type application/json;\n"
    config += "location /stories { alias /fixtures/stories.json; }\n"
    for path, status, payload in [("empty", 200, b"[]"), ("invalid", 400, error_body)]:
        config += f"location /{path} {{ return {status} '{payload.decode()}'; }}\n"
    config += "}\n"
    name = "gem139-compression-" + uuid.uuid4().hex[:8]
    with tempfile.TemporaryDirectory(prefix="gem139-compression-") as temporary:
        Path(temporary).chmod(0o755)  # nginx workers must traverse the bind-mounted fixture on Linux.
        config_path = Path(temporary) / "default.conf"
        config_path.write_text(config, encoding="utf-8")
        (Path(temporary) / "stories.json").write_bytes(body)
        static_body = b"const headline = 'Representative news story';\n" * 2000
        for filename in ["app.js", "app.css", "map.svg"]:
            (Path(temporary) / filename).write_bytes(static_body)
        (Path(temporary) / "image.jpg").write_bytes(b"not-compressible-jpeg-fixture" * 100)
        try:
            docker("run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::80",
                   "-v", f"{config_path.as_posix()}:/etc/nginx/conf.d/default.conf:ro",
                   "-v", f"{Path(temporary).as_posix()}:/fixtures:ro",
                   "-v", f"{Path(temporary).as_posix()}:/usr/share/nginx/html:ro",
                   "nginx:1.29-alpine")
            address = docker("port", name, "80/tcp").splitlines()[0]
            base_url = "http://" + address + "/api/"

            def request(path, encoding, via=False, static=False):
                headers = {"Accept-Encoding": encoding}
                if via:
                    headers["Via"] = "1.1 test-proxy"
                url = "http://" + address + "/" + path if static else base_url + path
                request = urllib.request.Request(url, headers=headers)
                try:
                    response = urllib.request.urlopen(request, timeout=5)
                except urllib.error.HTTPError as error:
                    response = error
                with response:
                    data = response.read()
                    compressed = response.headers.get("Content-Encoding")
                    decoded = gzip.decompress(data) if compressed == "gzip" else data
                    return response.status, response.headers, data, decoded

            for attempt in range(30):
                try:
                    request("empty", "identity")
                    break
                except urllib.error.URLError:
                    if attempt == 29:
                        raise
                    time.sleep(0.1)

            measurements = []
            for encoding, expected_gzip, via in [("gzip", True, False), ("identity", False, False),
                                                  ("gzip;q=0", False, False), ("gzip", True, True)]:
                status, headers, raw, decoded = request("stories", encoding, via)
                assert status == 200 and decoded == body
                assert (headers.get("Content-Encoding") == "gzip") == expected_gzip
                assert "accept-encoding" in headers.get("Vary", "").lower()
                if expected_gzip:
                    assert len(raw) < len(body) / 4
                measurements.append({"encoding": encoding, "via": via, "bytes": len(raw)})

            for path, expected_status, expected_body in [("empty", 200, b"[]"),
                                                         ("invalid", 400, error_body)]:
                for encoding in ["gzip", "identity", "gzip;q=0"]:
                    status, headers, raw, decoded = request(path, encoding)
                    assert status == expected_status and decoded == expected_body
                    assert json.loads(decoded) == json.loads(expected_body)
            static_measurements = []
            for path in ["app.js", "app.css", "map.svg"]:
                for encoding in ["gzip", "identity", "gzip;q=0"]:
                    status, headers, raw, decoded = request(path, encoding, via=True, static=True)
                    assert status == 200 and decoded == static_body
                    assert (headers.get("Content-Encoding") == "gzip") == (encoding == "gzip")
                    assert "accept-encoding" in headers.get("Vary", "").lower()
                    if encoding == "gzip":
                        assert len(raw) < len(static_body) / 4
                    static_measurements.append({"path": path, "encoding": encoding, "bytes": len(raw)})
            status, headers, raw, decoded = request("image.jpg", "gzip", static=True)
            assert status == 200 and headers.get("Content-Encoding") is None
            print(json.dumps({"result": "passed", "fixture_bytes": len(body),
                              "large_json_requests": measurements,
                              "small_and_error_requests": 6,
                              "static_requests": static_measurements,
                              "image_uncompressed": True}))
        finally:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)


if __name__ == "__main__":
    main()

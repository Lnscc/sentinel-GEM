"""Unit checks; add --docker for real nginx TLS ALPN and proxied static gzip checks."""

import gzip
import http.client
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
import uuid

import enable_nginx_http2 as helper

DOCKER = "--docker" in sys.argv
if DOCKER:
    sys.argv.remove("--docker")


class ConfigTests(unittest.TestCase):
    def test_preserves_ipv6_options_comments_certificates_and_proxy_settings(self):
        original = ("server {\r\n    listen 443 ssl default_server; # public\r\n"
                    "    listen [::]:443 ssl ipv6only=on;\r\n    listen 80;\r\n"
                    "    ssl_certificate /etc/cert.pem;\r\n    proxy_pass http://monitor;\r\n}\r\n")
        expected = original.replace("ssl default_server;", "ssl default_server http2;")
        expected = expected.replace("ssl ipv6only=on;", "ssl ipv6only=on http2;")
        self.assertEqual(helper.enable_http2(original), expected)
        self.assertEqual(helper.enable_http2(expected), expected)

    def test_rejects_missing_multiline_or_explicitly_disabled_tls(self):
        for config in ["listen 80;\n", "listen 443\n ssl;\n", "listen 443 ssl;\nhttp2 off;\n",
                       "listen 443 ssl;\nserver { listen 8443 ssl; }\n"]:
            with self.subTest(config=config), self.assertRaises(ValueError):
                helper.enable_http2(config)

    def test_validates_version_modules_and_loaded_target(self):
        target = Path(__file__).resolve()
        good = "nginx version: nginx/1.29.4\n--with-http_v2_module --with-http_ssl_module"
        for info in ["nginx/1.8.0 --with-http_v2_module --with-http_ssl_module", "nginx/1.29.4"]:
            with self.subTest(info=info), patch.object(helper, "run", return_value=
                    subprocess.CompletedProcess([], 0, "", info)), self.assertRaises(ValueError):
                helper.verify_environment("nginx", target)
        with patch.object(helper, "run", side_effect=[subprocess.CompletedProcess([], 0, "", good),
                subprocess.CompletedProcess([], 0, f"# configuration file {target}:\n", "")]):
            helper.verify_environment("nginx", target)
        with patch.object(helper, "run", side_effect=[subprocess.CompletedProcess([], 0, "", good),
                subprocess.CompletedProcess([], 0, "# configuration file /another/site.conf:\n", "")]), \
                self.assertRaises(ValueError):
            helper.verify_environment("nginx", target)

    def test_apply_backups_and_preserves_original_on_validation_or_reload_failure(self):
        for reload in [False, True]:
            with self.subTest(reload=reload), tempfile.TemporaryDirectory() as temporary:
                target = Path(temporary) / "site.conf"
                original = b"server {\n listen 443 ssl;\n}\n"
                target.write_bytes(original)
                commands = []

                def nginx(_binary, *args):
                    commands.append(args)
                    if len(commands) == (2 if reload else 1):
                        raise RuntimeError("rejected")

                with patch.object(helper, "verify_environment"), patch.object(helper, "run", side_effect=nginx), \
                        self.assertRaisesRegex(RuntimeError, "rejected"):
                    helper.apply(target, "nginx", reload, Path(temporary) / "backups")
                self.assertEqual(target.read_bytes(), original)
                self.assertEqual(next((Path(temporary) / "backups").iterdir()).read_bytes(), original)
                self.assertEqual(commands[-1], ("-s", "reload") if reload else ("-t",))

    def test_apply_without_reload_and_later_idempotent_reload(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary) / "site.conf"
            target.write_bytes(b"listen 443 ssl;\n")
            with patch.object(helper, "verify_environment"), patch.object(helper, "run") as nginx:
                backup = helper.apply(target, "nginx", False, Path(temporary) / "backups")
                self.assertIsNotNone(backup)
                self.assertEqual(target.read_bytes(), b"listen 443 ssl http2;\n")
                nginx.assert_called_once_with("nginx", "-t")
                nginx.reset_mock()
                self.assertIsNone(helper.apply(target, "nginx", True, Path(temporary) / "backups"))
                nginx.assert_called_once_with("nginx", "-s", "reload")


@unittest.skipUnless(DOCKER, "Add --docker for real nginx TLS checks")
class NginxTlsTests(unittest.TestCase):
    def test_tls_negotiates_h2_and_http1_with_monitor_gzip(self):
        openssl = shutil.which("openssl")
        if not openssl:
            git_openssl = Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Git/usr/bin/openssl.exe"
            openssl = str(git_openssl) if git_openssl.exists() else None
        self.assertIsNotNone(openssl, "Local openssl is required to create a disposable test certificate")
        image = os.environ.get("NGINX_HTTP2_IMAGE", "nginx:1.29-alpine")
        name = "gem141-http2-" + uuid.uuid4().hex[:8]

        def docker(*args):
            return subprocess.check_output(["docker", *args], text=True, stderr=subprocess.STDOUT).strip()

        with tempfile.TemporaryDirectory(prefix="gem141-http2-") as temporary:
            fixture = Path(temporary)
            fixture.chmod(0o755)  # Bind-mounted static files must be reachable by nginx workers on Linux.
            subprocess.run([openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                            "-subj", "/CN=localhost", "-keyout", str(fixture / "key.pem"),
                            "-out", str(fixture / "cert.pem")], check=True, stdout=subprocess.DEVNULL,
                           stderr=subprocess.PIPE)
            body = b"const headline = 'Representative news story';\n" * 2000
            (fixture / "app.js").write_bytes(body)
            monitor = (Path(__file__).resolve().parents[1] / "monitor/nginx.conf.template").read_text()
            monitor = monitor.replace("${ENGINE_URL}", "http://127.0.0.1:8081")
            monitor = monitor.replace("/usr/share/nginx/html", "/fixtures")
            edge = """
server {
    listen 8443 ssl;
    ssl_certificate /fixtures/cert.pem;
    ssl_certificate_key /fixtures/key.pem;
    location / { proxy_pass http://127.0.0.1:80; }
}
"""
            (fixture / "default.conf").write_text(monitor + helper.enable_http2(edge), encoding="utf-8")
            try:
                docker("run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::8443",
                       "-v", f"{fixture.as_posix()}:/fixtures:ro",
                       "-v", f"{(fixture / 'default.conf').as_posix()}:/etc/nginx/conf.d/default.conf:ro", image)
                address = docker("port", name, "8443/tcp").splitlines()[0]
                host, port = address.rsplit(":", 1)
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                context.check_hostname = False
                context.verify_mode = ssl.CERT_NONE
                context.set_alpn_protocols(["h2", "http/1.1"])
                for attempt in range(30):
                    try:
                        with socket.create_connection((host, int(port)), timeout=5) as raw:
                            with context.wrap_socket(raw, server_hostname="localhost") as tls:
                                self.assertEqual(tls.selected_alpn_protocol(), "h2")
                        break
                    except (ConnectionError, ssl.SSLError):
                        if attempt == 29:
                            raise
                        time.sleep(.1)
                context.set_alpn_protocols(["http/1.1"])
                connection = http.client.HTTPSConnection(host, int(port), context=context, timeout=5)
                try:
                    connection.request("GET", "/app.js", headers={"Accept-Encoding": "gzip"})
                    response = connection.getresponse()
                    self.assertEqual(response.status, 200)
                    self.assertEqual(response.getheader("Content-Encoding"), "gzip")
                    self.assertEqual(gzip.decompress(response.read()), body)
                finally:
                    connection.close()
            finally:
                subprocess.run(["docker", "rm", "-f", name], capture_output=True, check=False)


if __name__ == "__main__":
    unittest.main()

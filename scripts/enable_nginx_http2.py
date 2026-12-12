#!/usr/bin/env python3
"""Review/apply HTTP/2 on an explicitly selected, already loaded nginx TLS site.

Run on the TLS host: python3 enable_nginx_http2.py /etc/nginx/sites-enabled/site
Add --apply to write and validate; add --reload to reload the running nginx.
Only ordinary, single-line ``listen ... ssl;`` directives are supported.
"""

import argparse
import difflib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from datetime import datetime, timezone


def enable_http2(config: str) -> str:
    lines = config.splitlines(keepends=True)
    tls = 0
    result = []
    if re.search(r"(?m)^\s*http2\s+off\s*;", config):
        raise ValueError("Explicit http2 off requires manual review")
    # Fail closed for a TLS listen spanning several lines.
    for directive in re.finditer(r"(?m)^[ \t]*listen\b[^;]*;", config):
        body = directive.group()
        if re.search(r"\bssl\b", body) and ("\n" in body or "\r" in body):
            raise ValueError("Multiline TLS listen requires manual review")
    pattern = re.compile(r"^([ \t]*listen[ \t]+)([^;\r\n]+)(;[ \t]*(?:#.*)?)(\r?\n)?$")
    for line in lines:
        match = pattern.fullmatch(line)
        if match and "ssl" in match[2].split():
            tls += 1
            if "http2" not in match[2].split():
                body = match[2].rstrip()
                spacing = match[2][len(body):]
                line = match[1] + body + " http2" + spacing + match[3] + (match[4] or "")
        result.append(line)
    uncommented = "\n".join(line.split("#", 1)[0] for line in lines)
    tls_directives = sum("ssl" in directive.group().replace(";", "").split()
                         for directive in re.finditer(r"\blisten\s+[^;]*;", uncommented))
    if tls_directives != tls:
        raise ValueError("Unsupported TLS listen layout requires manual review")
    if not tls:
        raise ValueError("No supported TLS listen directives found in selected file")
    return "".join(result)


def run(nginx: str, *args: str) -> subprocess.CompletedProcess:
    completed = subprocess.run([nginx, *args], capture_output=True, text=True, check=False)
    if completed.returncode:
        raise RuntimeError(f"nginx {' '.join(args)} failed: {completed.stderr.strip()}")
    return completed


def verify_environment(nginx: str, target: Path) -> None:
    version = run(nginx, "-V")
    info = version.stdout + version.stderr
    parsed = re.search(r"nginx/(\d+)\.(\d+)\.(\d+)", info)
    if not parsed or tuple(map(int, parsed.groups())) < (1, 9, 5):
        raise ValueError("nginx 1.9.5 or later is required")
    if "--with-http_v2_module" not in info or "--with-http_ssl_module" not in info:
        raise ValueError("Installed nginx must include HTTP/2 and SSL modules")
    loaded = run(nginx, "-T")
    paths = re.findall(r"(?m)^# configuration file (.+):$", loaded.stdout)
    if not any(Path(path).resolve() == target for path in paths):
        raise ValueError("Selected file is not included in the running nginx default configuration")


def replace(target: Path, content: bytes) -> None:
    descriptor, temporary = tempfile.mkstemp(prefix=target.name + ".http2-", dir=target.parent)
    temporary = Path(temporary)
    try:
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        shutil.copystat(target, temporary)
        if hasattr(os, "chown"):
            stat = target.stat()
            os.chown(temporary, stat.st_uid, stat.st_gid)
        os.replace(temporary, target)
    finally:
        temporary.unlink(missing_ok=True)


def apply(target: Path, nginx: str, reload: bool,
          backup_dir: Path = Path("/var/backups/sentinel-gem-nginx")) -> Path | None:
    target = target.resolve(strict=True)
    original = target.read_bytes()
    changed = enable_http2(original.decode("utf-8")).encode("utf-8")
    verify_environment(nginx, target)
    if changed == original:
        if reload:
            run(nginx, "-s", "reload")
        return None
    if target.read_bytes() != original:
        raise RuntimeError("Selected file changed during validation; retry after reviewing it")
    timestamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    # Keep backups outside nginx include globs, which commonly include every sites-enabled file.
    backup_dir.mkdir(parents=True, exist_ok=True)
    if backup_dir.resolve() == target.parent:
        raise ValueError("Backup directory must be outside the selected configuration directory")
    backup = backup_dir / (target.name + ".http2-backup-" + timestamp)
    shutil.copy2(target, backup)
    reloading = False
    try:
        replace(target, changed)
        run(nginx, "-t")
        if reload:
            reloading = True
            run(nginx, "-s", "reload")
    except Exception:
        replace(target, original)
        run(nginx, "-t")
        if reloading:
            run(nginx, "-s", "reload")
        raise
    return backup


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config", type=Path)
    parser.add_argument("--nginx", default="nginx", help="nginx executable using its default main configuration")
    parser.add_argument("--apply", action="store_true", help="back up, write and validate selected file")
    parser.add_argument("--reload", action="store_true", help="reload nginx after successful validation; requires --apply")
    parser.add_argument("--backup-dir", type=Path, default=Path("/var/backups/sentinel-gem-nginx"),
                        help="backup directory outside all nginx include globs")
    args = parser.parse_args()
    if args.reload and not args.apply:
        parser.error("--reload requires --apply")
    try:
        target = args.config.resolve(strict=True)
        original = target.read_bytes().decode("utf-8")
        changed = enable_http2(original)
        if args.apply:
            backup = apply(target, args.nginx, args.reload, args.backup_dir)
            print(f"Validated; backup: {backup}" if backup else "Already enabled; configuration validated")
            if backup and not args.reload:
                print("Not reloaded; add --reload when applying to activate immediately")
        else:
            print("".join(difflib.unified_diff(original.splitlines(keepends=True), changed.splitlines(keepends=True),
                                             fromfile=str(target), tofile=str(target), n=0)), end="")
    except (OSError, ValueError, RuntimeError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()

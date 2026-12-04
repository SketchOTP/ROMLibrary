#!/usr/bin/env python3
"""Configure and check a local ROM Shelf provider without exporting credentials."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


CONFIG_BYTES = 4096
MODELS_BYTES = 1024 * 1024
DEFAULT_CONFIG = Path.home() / ".config" / "rom-shelf" / "provider.json"
ENV_NAME = re.compile(r"ROM_SHELF_[A-Z][A-Z0-9_]{0,53}")
MESSAGES = {
    "unconfigured": "No provider is configured. The phone library can still work offline.",
    "invalid-config": "The local provider configuration is invalid or its permissions are unsafe.",
    "cli-missing": "Install the Codex CLI and make sure it is available in your PATH.",
    "sign-in-required": "Sign in with your ChatGPT account and then recheck.",
    "signed-in": "Codex reports an existing ChatGPT sign-in.",
    "different-login-mode": "Codex is signed in with a method other than ChatGPT OAuth.",
    "check-failed": "The Codex login check failed. Check the CLI installation and try again.",
    "credentials-missing": "Set the configured provider key environment variable and then recheck.",
    "connected": "The configured API returned its model list.",
    "credentials-rejected": "The API rejected the credential or its permissions. Verify the key and try again.",
    "unreachable": "The API could not be reached over HTTPS. Verify the endpoint and your connection.",
    "endpoint-rejected": "The API did not return a supported model list. Verify the endpoint or try again later.",
}


class NoRedirect(HTTPRedirectHandler):
    """Do not forward credentials to a redirect destination."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def api_config(base_url, key_env):
    if not isinstance(base_url, str) or len(base_url) > 1500 or not re.fullmatch(
        r"[!-~]+", base_url
    ):
        raise ValueError("Provide a valid HTTPS API base URL.")
    if not isinstance(key_env, str) or not ENV_NAME.fullmatch(key_env):
        raise ValueError("Use a dedicated ROM_SHELF_ environment variable for this key.")
    parts = urlsplit(base_url)
    # Accessing port also validates its syntax and range.
    if (
        parts.scheme != "https" or not parts.hostname or parts.port == 0
        or parts.username is not None or parts.password is not None
        or any(character in base_url for character in ("?", "#", "\\"))
    ):
        raise ValueError("The API base must be HTTPS without credentials, query, or fragment.")
    return {"provider": "api-key", "base_url": base_url.rstrip("/"), "key_env": key_env}


def write_json(path, payload):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=".rom-shelf-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(payload, stream, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def read_config(path):
    if path.is_symlink():
        raise ValueError("Provider configuration must be a regular local file.")
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0))
    except FileNotFoundError:
        return {"provider": "none"}
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or (os.name == "posix" and (
            info.st_uid != os.getuid() or info.st_mode & 0o077
        )):
            raise ValueError("Provider configuration must be private and owned by the current user.")
        raw = stream.read(CONFIG_BYTES + 1)
    if len(raw) > CONFIG_BYTES:
        raise ValueError("Provider configuration is too large.")
    config = json.loads(raw)
    if config == {"provider": "codex"}:
        return config
    if not isinstance(config, dict) or config.keys() != {"provider", "base_url", "key_env"}:
        raise ValueError("Unknown provider configuration.")
    if config["provider"] != "api-key":
        raise ValueError("Unknown provider configuration.")
    return api_config(config["base_url"], config["key_env"])


def codex_executable():
    cli = shutil.which("codex")
    # Bind the PATH result to this directory before subprocess changes its cwd.
    return str(Path(cli).absolute()) if cli else None


def codex_status():
    cli = codex_executable()
    if not cli:
        return "cli-missing"
    try:
        result = subprocess.run(
            [cli, "login", "status"], cwd=Path.home(), stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
            errors="replace", timeout=8, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return "check-failed"
    lines = result.stdout.splitlines()
    if result.returncode == 0:
        return "signed-in" if "Logged in using ChatGPT" in lines else "different-login-mode"
    return "sign-in-required" if "Not logged in" in lines else "check-failed"


def api_status(config):
    key = os.environ.get(config["key_env"], "")
    if not key or not re.fullmatch(r"[!-~]+", key):
        return "credentials-missing"
    request = Request(
        config["base_url"] + "/models",
        headers={"Authorization": "Bearer " + key, "Accept": "application/json"},
        method="GET",
    )
    try:
        with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=8) as response:
            if response.status != 200:
                return "endpoint-rejected"
            result = response.read(MODELS_BYTES + 1)
            if len(result) > MODELS_BYTES:
                return "endpoint-rejected"
            payload = json.loads(result)
            return "connected" if isinstance(payload, dict) and isinstance(
                payload.get("data"), list
            ) else "endpoint-rejected"
    except HTTPError as error:
        code = error.code
        error.close()
        return "credentials-rejected" if code in (401, 403) else "endpoint-rejected"
    except (URLError, TimeoutError, OSError):
        return "unreachable"
    except (UnicodeError, ValueError, RecursionError):
        return "endpoint-rejected"


def report(provider, status):
    return {"schema": 1, "provider": provider, "status": status, "message": MESSAGES[status]}


def check(config):
    provider = config["provider"]
    if provider == "codex":
        status = codex_status()
    elif provider == "api-key":
        status = api_status(config)
    else:
        status = "unconfigured"
    return report(provider, status)


def login():
    cli = codex_executable()
    if not cli:
        print(MESSAGES["cli-missing"], file=sys.stderr)
        return 1
    try:
        # The provider owns browser consent and token storage. This command is interactive
        # and runs only when the local operator explicitly requests it.
        return subprocess.run([cli, "login"], cwd=Path.home(), check=False).returncode
    except (OSError, KeyboardInterrupt):
        print("Codex sign-in stopped. You can try again.", file=sys.stderr)
        return 1


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG, help="local provider configuration")
    commands = parser.add_subparsers(dest="command", required=True)
    configure = commands.add_parser("configure")
    configure.add_argument("provider", choices=["codex", "api-key"])
    configure.add_argument("--base-url")
    configure.add_argument("--key-env", default="ROM_SHELF_PROVIDER_KEY")
    commands.add_parser("login", help="start an interactive Codex browser sign-in")
    doctor = commands.add_parser("doctor")
    doctor.add_argument("--status-file", type=Path, help="write a credential-free JSON report")
    args = parser.parse_args(argv)
    try:
        if args.command == "configure":
            if args.provider == "api-key":
                if not args.base_url:
                    parser.error("--base-url is required for api-key")
                try:
                    config = api_config(args.base_url, args.key_env)
                except ValueError:
                    parser.error("Use an HTTPS API base URL and a dedicated ROM_SHELF_ key variable.")
            else:
                if args.base_url:
                    parser.error("--base-url is only used with api-key")
                config = {"provider": "codex"}
            write_json(args.config, config)
            print("Provider configuration saved locally. Run doctor to check it.")
            return 0
        try:
            config = read_config(args.config)
        except (OSError, ValueError, RecursionError):
            status = report("none", "invalid-config")
        else:
            if args.command == "login":
                if config["provider"] != "codex":
                    parser.error("Configure the Codex provider before signing in.")
                return login()
            status = check(config)
        if args.command == "doctor" and args.status_file:
            if args.status_file.resolve() == args.config.resolve():
                parser.error("Choose a status output file distinct from the configuration.")
            write_json(args.status_file, status)
        print(json.dumps(status))
        return 0 if status["status"] in ("connected", "signed-in") else 1
    except OSError:
        print("Unable to save local provider settings or status.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

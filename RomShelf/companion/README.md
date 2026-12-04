# Optional ROM Shelf desktop companion

Use Python 3.10 or later. The phone's library, saves, artwork and game launches
work independently of the companion. The companion runs as a local command
and opens no listening port.

## Use an existing Codex sign-in

```sh
python3 rom_shelf_companion.py configure codex
python3 rom_shelf_companion.py doctor
```

If Codex reports that sign-in is required, run
`python3 rom_shelf_companion.py login` from your desktop terminal. Codex opens
its own sign-in flow and manages the credentials. ROM Shelf never reads its
token store and never starts sign-in automatically. The health check reports
the CLI's local sign-in state and does not make an inference request. The
companion currently has one CLI OAuth adapter, Codex.

## Use an API key

Configure the provider's OpenAI-compatible HTTPS base endpoint and the name of
a dedicated environment variable. Use the endpoint documented by the provider
that issued the key. The URL is the base above `/models`.

```sh
python3 rom_shelf_companion.py configure api-key \
  --base-url https://api.openai.com/v1 --key-env ROM_SHELF_PROVIDER_KEY
python3 rom_shelf_companion.py doctor
```

Provide the key to the shell or desktop job environment through your usual
secret manager. For a one-session Bash test, use
`read -rsp 'Provider API key: ' ROM_SHELF_PROVIDER_KEY; export ROM_SHELF_PROVIDER_KEY; printf '\n'`.
Keep the key out of the command line and configuration file. The probe makes
one HTTPS GET to `/models` with the bearer key, with redirects and ambient
proxies disabled. Gateways without a compatible model-list endpoint can be
configured, but the check will report that the endpoint rejected the probe.

## Move a status report to your phone

```sh
python3 rom_shelf_companion.py doctor --status-file provider-status.json
```

Transfer the JSON report with the file transfer method you prefer. It contains
the provider kind and a status from that check. It carries no credentials or
endpoint information and represents a historical report. Keep
`~/.config/rom-shelf/provider.json` on the computer. Use `--config PATH` before
a subcommand if you prefer a different desktop configuration file. The key
variable and sign-in are still resolved in the local user session.

Run the companion tests with `python3 -m unittest discover -s . -v` from this
directory. Provider-specific references are listed below.

- [Codex authentication](https://developers.openai.com/codex/auth/)
- [OpenAI Models API](https://developers.openai.com/api/reference/resources/models/methods/list)

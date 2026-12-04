import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

import rom_shelf_companion as companion


class ProviderTests(unittest.TestCase):
    def test_api_requires_https_without_credentials_or_redirects(self):
        for url in (
            'http://vendor.example/v1', 'https://user@vendor.example/v1',
            'https://vendor.example/v1?key=unsafe', 'https://vendor.example/v1#fragment',
            'https://vendor.example/v1\\models', ' https://vendor.example',
        ):
            with self.subTest(url=url), self.assertRaises(ValueError):
                companion.api_config(url, 'ROM_SHELF_TEST_KEY')
        request = companion.Request('https://vendor.example/v1/models')
        self.assertIsNone(companion.NoRedirect().redirect_request(
            request, None, 302, '', {}, 'https://other.example/'
        ))

    def test_api_probe_sends_explicit_environment_secret_only_to_configured_endpoint(self):
        config = companion.api_config('https://vendor.example/v1/', 'ROM_SHELF_TEST_KEY')
        with patch.dict(os.environ, {'ROM_SHELF_TEST_KEY': 'fake-test-token'}):
            with patch.object(companion, 'build_opener') as opener:
                response = opener.return_value.open.return_value.__enter__.return_value
                response.status = 200
                response.read.return_value = b'{"data": []}'
                self.assertEqual('connected', companion.check(config)['status'])
                request = opener.return_value.open.call_args.args[0]
                self.assertEqual('https://vendor.example/v1/models', request.full_url)
                self.assertEqual('Bearer fake-test-token', request.get_header('Authorization'))
                opener.return_value.open.side_effect = HTTPError(
                    request.full_url, 401, 'server echoed fake-test-token', {}, None
                )
                status = companion.check(config)
                self.assertEqual('credentials-rejected', status['status'])
                self.assertNotIn('fake-test-token', str(status))

    def test_api_missing_credential_and_offline(self):
        config = companion.api_config('https://vendor.example', 'ROM_SHELF_TEST_KEY')
        with patch.dict(os.environ, {}, clear=True):
            with patch.object(companion, 'build_opener') as opener:
                self.assertEqual('credentials-missing', companion.check(config)['status'])
                opener.assert_not_called()
        with patch.dict(os.environ, {'ROM_SHELF_TEST_KEY': 'fake-test-token'}):
            with patch.object(companion, 'build_opener') as opener:
                opener.return_value.open.side_effect = TimeoutError('untrusted')
                self.assertEqual('unreachable', companion.check(config)['status'])

    def test_codex_uses_fixed_status_arguments_and_redacts_output(self):
        with patch.object(companion.shutil, 'which', return_value='/trusted/codex'):
            with patch.object(companion.subprocess, 'run', return_value=subprocess.CompletedProcess(
                ['codex'], 0, stdout='Logged in using ChatGPT\nnever exported'
            )) as run:
                status = companion.check({'provider': 'codex'})
                self.assertEqual('signed-in', status['status'])
                self.assertNotIn('never exported', str(status))
                self.assertEqual(['/trusted/codex', 'login', 'status'], run.call_args.args[0])
                self.assertTrue(run.call_args.kwargs['check'] is False)
        with patch.object(companion.shutil, 'which', return_value=None):
            self.assertEqual('cli-missing', companion.check({'provider': 'codex'})['status'])

    def test_relative_codex_executable_is_bound_before_changing_cwd(self):
        selected = "relative/bin/codex"
        expected = os.path.abspath(selected)
        with patch.object(companion.shutil, "which", return_value=selected):
            with patch.object(companion.subprocess, "run", return_value=subprocess.CompletedProcess(
                [selected], 0, stdout="Logged in using ChatGPT"
            )) as run:
                self.assertEqual("signed-in", companion.check({"provider": "codex"})["status"])
                self.assertEqual([expected, "login", "status"], run.call_args.args[0])
                self.assertEqual(Path.home(), run.call_args.kwargs["cwd"])
                self.assertEqual(0, companion.login())
                self.assertEqual([expected, "login"], run.call_args.args[0])
                self.assertEqual(Path.home(), run.call_args.kwargs["cwd"])

    def test_codex_api_signin_is_not_reported_as_oauth(self):
        with patch.object(companion.shutil, 'which', return_value='/trusted/codex'):
            with patch.object(companion.subprocess, 'run', return_value=subprocess.CompletedProcess(
                ['codex'], 0, stdout='API key configured - fake-test-token'
            )):
                self.assertEqual('different-login-mode', companion.check({'provider': 'codex'})['status'])

    def test_codex_login_is_only_invoked_on_explicit_request(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "settings.json"
            with patch("sys.stdout", new_callable=io.StringIO):
                with patch.object(companion, "login", return_value=0) as login:
                    self.assertEqual(0, companion.main(["--config", str(path), "configure", "codex"]))
                    login.assert_not_called()
                    self.assertEqual(0, companion.main(["--config", str(path), "login"]))
                    login.assert_called_once_with()

    def test_invalid_config_does_not_echo_endpoint_or_input(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "settings.json"
            status_file = Path(tmp) / "status.json"
            companion.write_json(config, {"provider": "invalid-sample-token"})
            with patch("sys.stdout", new_callable=io.StringIO) as result:
                code = companion.main(["--config", str(config), "doctor", "--status-file", str(status_file)])
            self.assertEqual(1, code)
            self.assertIn('"status": "invalid-config"', result.getvalue())
            self.assertNotIn("invalid-sample-token", result.getvalue() + status_file.read_text())

    def test_config_canonical_and_status_secret_free(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'settings.json'
            config = companion.api_config('https://vendor.example/v1/', 'ROM_SHELF_TEST_KEY')
            companion.write_json(path, config)
            self.assertEqual(config, companion.read_config(path))
            self.assertEqual(0o600, path.stat().st_mode & 0o777)
            path.chmod(0o644)
            if os.name == 'posix':
                with self.assertRaises(ValueError):
                    companion.read_config(path)

    def test_status_output_is_machine_readable_when_unconfigured(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'status.json'
            with patch('sys.stdout', new_callable=io.StringIO):
                result = companion.main(['--config', str(Path(tmp) / 'missing'), 'doctor', '--status-file', str(path)])
            self.assertEqual(1, result)
            self.assertIn('"status": "unconfigured"', path.read_text())

#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# dependencies = ["websocket-client"]
# ///
import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import samsung_tizen_tv_control as tv

HOST = "192.0.2.1"


class MainTest(unittest.TestCase):
    def setUp(self):
        token_dir = tempfile.TemporaryDirectory()
        self.addCleanup(token_dir.cleanup)
        self.connection = mock.Mock()
        self.connection.recv.return_value = json.dumps(
            {"event": "ms.channel.connect", "data": {"token": "T1"}}
        )
        self.create_connection = mock.Mock(return_value=self.connection)
        for patcher in (
            mock.patch.object(tv, "TOKEN_DIR", Path(token_dir.name)),
            mock.patch.object(tv, "KEY_SEND_DELAY", 0),
            mock.patch.object(
                tv.websocket, "create_connection", self.create_connection
            ),
        ):
            patcher.start()
            self.addCleanup(patcher.stop)

    def run_main(self, *args, power):
        with (
            mock.patch.object(tv, "get_power_state", return_value=power),
            mock.patch("sys.argv", ["tv", HOST, *args]),
            contextlib.redirect_stdout(io.StringIO()),
            contextlib.redirect_stderr(io.StringIO()),
        ):
            return tv.main()

    def sent_keys(self):
        return [
            json.loads(call.args[0])["params"]["DataOfCmd"]
            for call in self.connection.send.call_args_list
        ]

    def test_power_toggle_is_sent_only_when_the_state_must_change(self):
        for command, power, expected in (
            ("on", "on", []),
            ("on", "off", ["KEY_POWER"]),
            ("off", "off", []),
            ("off", "on", ["KEY_POWER"]),
        ):
            with self.subTest(command=command, power=power):
                self.connection.send.reset_mock()
                self.assertEqual(self.run_main(command, power=power), 0)
                self.assertEqual(self.sent_keys(), expected)

    def test_token_from_first_key_is_reused_for_the_rest_of_the_sequence(self):
        self.assertEqual(self.run_main("input_hdmi1", power="on"), 0)
        has_token = [
            "&token=T1" in call.args[0]
            for call in self.create_connection.call_args_list
        ]
        self.assertEqual(has_token, [False] + [True] * (len(has_token) - 1))


if __name__ == "__main__":
    unittest.main()

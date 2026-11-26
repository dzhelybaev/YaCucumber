import pathlib
import tempfile
import time
import unittest
from unittest.mock import patch

import rigdisk


class Disk:
    def __init__(self, payload):
        self.payload = payload
        self.written = {}
        self.deleted = []

    def read(self, path):
        return self.payload

    def write(self, path, data):
        self.written[path] = data

    def delete(self, path):
        self.deleted.append(path)


class CommandTest(unittest.TestCase):
    name = "a" * 32 + ".json"

    def test_command_targets_one_rig_and_retry_does_not_run_twice(self):
        disk = Disk({"rig": "rig-a", "action": "restart", "expires": int(time.time()) + 100})
        with tempfile.TemporaryDirectory() as state:
            with patch.object(rigdisk, "STATE", pathlib.Path(state)):
                with patch.object(rigdisk.subprocess, "run") as run:
                    run.return_value.returncode = 0
                    rigdisk.command(disk, "rig-b", "queue-b", self.name)
                    run.assert_not_called()
                    rigdisk.command(disk, "rig-a", "queue-a", self.name)
                    rigdisk.command(disk, "rig-a", "queue-a", self.name)
                    run.assert_called_once_with(rigdisk.ACTIONS["restart"], timeout=45, check=False)
        self.assertEqual(disk.written[rigdisk.ROOT + "/rigs/rig-a/result.json"]["status"], "accepted")

    def test_expired_and_unknown_actions_are_discarded(self):
        with patch.object(rigdisk.subprocess, "run") as run:
            for action, expiry in [("reboot", 0), ("unsupported", int(time.time()) + 100)]:
                disk = Disk({"rig": "rig-a", "action": action, "expires": expiry})
                rigdisk.command(disk, "rig-a", "queue", self.name)
                self.assertEqual(disk.deleted, ["queue/" + self.name])
            run.assert_not_called()


class JournalTest(unittest.TestCase):
    @patch.object(rigdisk.subprocess, "run")
    def test_journal_is_scoped_bounded_and_redacted(self, run):
        run.return_value.returncode = 0
        run.return_value.stdout = "\n".join(
            ["old entry"] * 55 + ["token: private-value", "active-oauth-value",
                                   "https://disk.example/?signature=private-value", "x" * 500]
        )
        output = rigdisk.service_journal("active-oauth-value")
        arguments = run.call_args.args[0]
        self.assertEqual(arguments[:6], ["journalctl", "-u", "rigdisk.service", "-n", "50", "--no-pager"])
        self.assertEqual(len(output.splitlines()), 50)
        self.assertEqual(len(output.splitlines()[-1]), 320)
        self.assertNotIn("private-value", output)
        self.assertNotIn("active-oauth-value", output)

    @patch.object(rigdisk.subprocess, "run")
    def test_journal_failure_does_not_pass_through_output(self, run):
        run.return_value.returncode = 1
        self.assertIsNone(rigdisk.service_journal("active-oauth-value"))


if __name__ == "__main__":
    unittest.main()

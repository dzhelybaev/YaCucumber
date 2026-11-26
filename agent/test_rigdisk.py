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


if __name__ == "__main__":
    unittest.main()

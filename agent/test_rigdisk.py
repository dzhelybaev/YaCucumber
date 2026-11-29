import io
import json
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


class WatchdogTest(unittest.TestCase):
    def test_overheat_stops_miner_even_when_hashrate_protection_is_enabled(self):
        config = {"temperature_c": 80, "hashrate_hs": 100}
        rows = ["GPU 1, N/A, 20", "GPU 2, 80, 110"]
        with (patch.object(rigdisk, "watchdog_config", return_value=config),
              patch.object(rigdisk, "miner_status", return_value="active"),
              patch.object(rigdisk, "gpu_status", return_value=(rows, [])),
              patch.object(rigdisk.time, "sleep", side_effect=StopIteration),
              patch.object(rigdisk, "read_miner_stats") as stats,
              patch.object(rigdisk.subprocess, "run") as run,
              patch("builtins.print")):
            with self.assertRaises(StopIteration):
                rigdisk.run_watchdog()
            run.assert_called_once_with(rigdisk.ACTIONS["stop"], timeout=45, check=False)
            stats.assert_not_called()

    def test_restarts_only_after_three_distinct_low_samples(self):
        config = {"hashrate_hs": 100}
        samples = [{"sampled_at": n, "hashrate_hs": 50} for n in (1, 1, 2, 3)]
        with (patch.object(rigdisk, "watchdog_config", return_value=config),
              patch.object(rigdisk, "miner_status", return_value="active"),
              patch.object(rigdisk, "active_flight_sheet"),
              patch.object(rigdisk, "read_miner_stats", side_effect=samples) as stats,
              patch.object(rigdisk.time, "monotonic", side_effect=[0, 60, 70, 80, 90]),
              patch.object(rigdisk.time, "sleep", side_effect=[None] * 4 + [StopIteration]),
              patch.object(rigdisk.subprocess, "run") as run,
              patch("builtins.print")):
            with self.assertRaises(StopIteration):
                rigdisk.run_watchdog()
            self.assertEqual(stats.call_count, 4)
            run.assert_called_once_with(["systemctl", "try-restart", "rig-miner.service"],
                                        timeout=45, check=False)


class ExtendedProtectionTest(unittest.TestCase):
    def test_low_rate_uses_profile_and_escalates_after_restart(self):
        cfg = {**rigdisk.extended_watchdog({"scope": "miner", "thresholds": {"miner-a": 100},
                                           "restart_minutes": 1, "reboot_on_low": True, "reboot_minutes": 1}),
               "hashrate_enabled": True}
        state = {}
        sheet = {"miner": "miner-a"}
        self.assertIsNone(rigdisk.watchdog_decision(cfg, state, 0, [], {"hashrate_hs": 20}, sheet, 0, False))
        self.assertEqual(rigdisk.watchdog_decision(cfg, state, 60, [], {"hashrate_hs": 20}, sheet, 0, False)[0],
                         "restart")
        state["recovering"] = 60
        self.assertIsNone(rigdisk.watchdog_decision(cfg, state, 80, [], None, sheet, 0, False))
        self.assertEqual(rigdisk.watchdog_decision(cfg, state, 120, [], {"hashrate_hs": 20}, sheet, 0, False)[0],
                         "reboot")

    def test_missing_power_telemetry_does_not_trigger_an_action(self):
        cfg = {**rigdisk.extended_watchdog({"power_on": True}), "hashrate_enabled": False}
        state = {}
        self.assertIsNone(rigdisk.watchdog_decision(cfg, state, 0, ["GPU, 50, N/A"], None, None, 0, False))
        self.assertIsNone(rigdisk.watchdog_decision(cfg, state, 90, ["GPU, 50, N/A"], None, None, 0, False))

    def test_autofan_smart_mode_waits_before_slowing_down(self):
        cfg = rigdisk.fan_config({"smart": True})
        self.assertEqual(rigdisk.fan_speed(cfg, 60, 50, 65, 0), (60, 1))
        self.assertEqual(rigdisk.fan_speed(cfg, 60, 50, 65, 2), (58, 3))
        self.assertEqual(rigdisk.fan_speed(cfg, 60, 50, 80, 2), (80, 0))


class SystemInventoryTest(unittest.TestCase):
    def test_publishes_once_per_boot_and_reuses_snapshot_after_agent_restart(self):
        disk = Disk(None)
        path = "rig/system.json"
        with patch.object(disk, "read", side_effect=lambda name: disk.written.get(name)):
            with patch.object(rigdisk, "system_inventory", return_value={"cpu": "Test"}) as collect:
                rigdisk.publish_system_inventory(disk, "rig", "boot-a")
                rigdisk.publish_system_inventory(disk, "rig", "boot-a")
                self.assertEqual(disk.written[path], {"boot_id": "boot-a", "inventory": {"cpu": "Test"}})
                collect.assert_called_once()
                rigdisk.publish_system_inventory(disk, "rig", "boot-b")
                self.assertEqual(disk.written[path]["boot_id"], "boot-b")
                self.assertEqual(collect.call_count, 2)


class PublicIpTest(unittest.TestCase):
    def test_accepts_only_public_unicast_ipv4(self):
        for body, expected in (
            (b"8.8.4.4\n", "8.8.4.4"),
            (b"192.168.1.10", None),
            (b"100.64.0.1", None),
            (b"239.1.2.3", None),
            (b"2001:4860::1", None),
            (b"invalid response", None),
        ):
            with self.subTest(body=body):
                with patch.object(rigdisk.urllib.request, "urlopen", return_value=io.BytesIO(body)):
                    self.assertEqual(rigdisk.public_ipv4(), expected)

    def test_lookup_failure_returns_no_address(self):
        with patch.object(rigdisk.urllib.request, "urlopen", side_effect=TimeoutError):
            self.assertIsNone(rigdisk.public_ipv4())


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


class MaintenanceTest(unittest.TestCase):
    def test_maintenance_runs_only_once_and_publishes_output_for_its_id(self):
        name = "b" * 32 + ".json"
        rig = rigdisk.ROOT + "/rigs/rig-a"
        disk = Disk({"rig": "rig-a", "action": "maintenance", "expires": int(time.time()) + 100,
                     "payload": {"profile": "time", "args": ["untrusted-argument"]}})

        def run_command(args, **options):
            if "stdout" in options:
                options["stdout"].write(b"password=private-value\npackage output\n")
                options["stdout"].flush()
            return rigdisk.subprocess.CompletedProcess(args, 0)

        with tempfile.TemporaryDirectory() as temporary:
            state = pathlib.Path(temporary)
            unit = state / "maintenance.service"
            unit.touch()
            with (patch.object(rigdisk, "STATE", state),
                  patch.object(rigdisk, "MAINTENANCE_UNIT", unit),
                  patch.object(rigdisk.subprocess, "run", side_effect=run_command) as run):
                rigdisk.command(disk, "rig-a", rig + "/commands", name)
                rigdisk.command(disk, "rig-a", rig + "/commands", name)
                run.assert_called_once()
                rigdisk.run_maintenance(name[:-5])
                call_count = run.call_count
                rigdisk.run_maintenance(name[:-5])
                self.assertEqual(run.call_count, call_count)
                self.assertNotIn("untrusted-argument", str(run.call_args_list))
                rigdisk.publish_maintenance(disk, rig)
                receipt = json.loads((state / "maintenance" / name).read_text())
                self.assertEqual(receipt["published"], "done")

        result = disk.written[rig + "/maintenance-results/" + name]
        self.assertEqual(result["id"], name[:-5])
        self.assertEqual(result["exit_code"], 0)
        self.assertIn("package output", result["output"])
        self.assertNotIn("private-value", result["output"])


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


class RigSettingsTest(unittest.TestCase):
    def test_flight_sheet_is_saved_and_reports_only_summary(self):
        sheet = {"name": "Pool", "miner": "xmrig", "algorithm": "rx/0",
                 "wallet": "demo-address", "worker": "", "pool": "example.invalid:3333"}
        with tempfile.TemporaryDirectory() as state:
            with patch.object(rigdisk, "STATE", pathlib.Path(state)):
                self.assertTrue(rigdisk.apply_flight_sheet(sheet))
                path = pathlib.Path(state, "flight-sheet.conf")
                self.assertIn("demo-address", path.read_text())
                self.assertNotIn("wallet", rigdisk.active_flight_sheet())
                self.assertFalse(rigdisk.apply_flight_sheet(dict(sheet, algorithm="bad\nargument")))
                self.assertIn("rx/0", path.read_text())

    @patch.object(rigdisk.subprocess, "run")
    def test_power_limit_checks_driver_range_and_uuid(self, run):
        uuid = "GPU-12345678-1234-1234-1234-123456789abc"
        run.return_value.returncode = 0
        run.return_value.stdout = f"{uuid}, GeForce, 100, 75.5, 150.9\n"
        self.assertFalse(rigdisk.set_gpu_power_limit({"gpu": uuid, "watts": 75}))
        self.assertEqual(run.call_count, 1)
        self.assertTrue(rigdisk.set_gpu_power_limit({"gpu": uuid, "watts": 100}))
        self.assertEqual(run.call_args.args[0], ["nvidia-smi", "-i", uuid, "-pl", "100"])


    @patch.object(rigdisk.subprocess, "run")
    def test_gpu_clock_checks_reported_maximum_and_supported_frequencies(self, run):
        uuid = "GPU-12345678-1234-1234-1234-123456789abc"
        clock = {"gpu": uuid, "kind": "memory", "mhz": 5000}
        info = f"{uuid}, GeForce, 1750, 405, 2200, 8000\n"
        with patch.object(rigdisk, "gpu_clocks", return_value=[
            {"id": uuid, "core_max": 2200, "memory_max": 8000}
        ]):
            self.assertFalse(rigdisk.set_gpu_clock(dict(clock, mhz=8001)))
            run.assert_not_called()
            run.return_value.returncode = 0
            run.return_value.stdout = "5000, 1750\n7000, 2200\n"
            self.assertFalse(rigdisk.set_gpu_clock(dict(clock, mhz=6000)))
            self.assertTrue(rigdisk.set_gpu_clock(clock))
            self.assertEqual(run.call_args.args[0], ["nvidia-smi", "-i", uuid, "-lmc", "5000,5000"])
            self.assertTrue(rigdisk.set_gpu_clock(dict(clock, kind="core", mhz=0)))
            self.assertEqual(run.call_args.args[0], ["nvidia-smi", "-i", uuid, "-rgc"])
        run.return_value.stdout = info
        self.assertEqual(rigdisk.gpu_clocks()[0]["memory"], 405)


class AmdGpuTest(unittest.TestCase):
    def test_amd_inventory_and_optional_hwmon(self):
        with tempfile.TemporaryDirectory() as directory:
            pci = pathlib.Path(directory)
            gpu = pci / "0000:03:00.0"
            monitor = gpu / "hwmon/hwmon0"
            monitor.mkdir(parents=True)
            (gpu / "vendor").write_text("0x1002")
            (gpu / "class").write_text("0x030000")
            (gpu / "device").write_text("0x73df")
            (monitor / "temp1_input").write_text("48500")
            (monitor / "power1_input").write_text("24700000")
            with patch.object(rigdisk.subprocess, "run") as run:
                run.return_value = rigdisk.subprocess.CompletedProcess(
                    [], 0, "0000:03:00.0 VGA compatible controller [0300]: "
                    "Advanced Micro Devices, Inc. [AMD/ATI] Navi 22 [Radeon RX 6700 XT] [1002:73df]\n"
                )
                self.assertEqual(rigdisk.amd_gpu_status(pci),
                                 ["Navi 22 [Radeon RX 6700 XT], 48.5, 24.7"])
                run.side_effect = FileNotFoundError()
                (monitor / "temp1_input").unlink()
                (monitor / "power1_input").unlink()
                self.assertEqual(rigdisk.amd_gpu_status(pci), ["AMD GPU [1002:73df], , "])


class RemoteAdministrationTest(unittest.TestCase):
    def test_alias_can_only_reference_registered_actions(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(
                rigdisk, "STATE", pathlib.Path(directory)):
            self.assertFalse(rigdisk.add_disk_alias({"name": "test", "target": "/bin/sh"}))
            self.assertTrue(rigdisk.add_disk_alias({"name": "Выключить", "target": "poweroff"}))
            self.assertFalse(rigdisk.add_disk_alias({"name": "Выключить", "target": "df -h"}))
            self.assertEqual(rigdisk.disk_commands()["Выключить"], rigdisk.POWEROFF)

    def test_poweroff_waits_for_acknowledgement_and_is_not_repeated(self):
        name = "a" * 32 + ".json"
        disk = Disk({})
        with tempfile.TemporaryDirectory() as directory, patch.object(
                rigdisk, "STATE", pathlib.Path(directory)), patch.object(rigdisk.subprocess, "run") as run:
            expires = int(time.time()) + 100
            with patch.object(disk, "write", side_effect=OSError("offline")):
                with self.assertRaises(OSError):
                    rigdisk.publish_poweroff(disk, "rig", name, expires)
                run.assert_not_called()

            def poweroff(*args, **kwargs):
                self.assertEqual(disk.written["rig/maintenance-results/" + name]["status"], "accepted")
                return rigdisk.subprocess.CompletedProcess(args, 0)

            run.side_effect = poweroff
            rigdisk.publish_poweroff(disk, "rig", name, expires)
            rigdisk.publish_poweroff(disk, "rig", name, expires)
            run.assert_called_once_with(rigdisk.POWEROFF, timeout=10, check=False)


    def test_failed_agent_restart_restores_previous_file(self):
        old = "VERSION = 'old'\n"
        new = b"VERSION = 'new'\n"
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory)
            agent = state / "rigdisk.py"
            agent.write_text(old)
            response = io.BytesIO(new)
            url = rigdisk.AGENT_UPDATE_URL.format(version="v0.6")
            response.geturl = lambda: url
            with (patch.object(rigdisk, "STATE", state),
                  patch.object(rigdisk, "AGENT_PATH", agent),
                  patch.object(rigdisk.urllib.request, "urlopen", return_value=response) as fetch,
                  patch.object(rigdisk.subprocess, "run") as run):
                def invoke(args, **kwargs):
                    return rigdisk.subprocess.CompletedProcess(args, int(agent.read_text() != old))

                run.side_effect = invoke
                self.assertFalse(rigdisk.update_agent("../main")[0])
                fetch.assert_not_called()
                ok, _ = rigdisk.update_agent("v0.6")
                fetch.assert_called_once_with(url, timeout=20)
                self.assertFalse(ok)
                self.assertEqual(agent.read_text(), old)
                self.assertEqual((state / "agent-previous.py").read_text(), old)
                self.assertEqual(run.call_count, 2)


class ExtendedFlightSheetTest(unittest.TestCase):
    def test_miner_settings_are_saved_without_running_an_installer(self):
        sheet = {"name": "Test", "miner": "custom", "algorithm": "test", "wallet": "public-address",
                 "worker": "rig-1", "pool": "pool.example:1000\nbackup.example:1000",
                 "install_url": "https://example.org/miner.tar.gz",
                 "wallet_template": "%WAL%.%WORKER_NAME%", "password": "x", "extra": "--gpu 0"}
        with tempfile.TemporaryDirectory() as directory, patch.object(
                rigdisk, "STATE", pathlib.Path(directory)), patch.object(rigdisk.subprocess, "run") as run:
            self.assertTrue(rigdisk.apply_flight_sheet(sheet))
            self.assertEqual(json.loads((rigdisk.STATE / "flight-sheet.conf").read_text()), sheet)
            self.assertEqual(rigdisk.active_flight_sheet(),
                             {"name": "Test", "miner": "custom", "algorithm": "test"})
            self.assertFalse(rigdisk.apply_flight_sheet({**sheet, "install_url": "file:///tmp/miner"}))
            run.assert_not_called()


class MinerTelemetryTest(unittest.TestCase):
    def test_only_fresh_matching_samples_are_published_and_history_survives_stop(self):
        sheet = {"name": "Main", "miner": "custom", "algorithm": "test"}
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory)
            source = state / "stats.json"
            source.write_text(json.dumps({**sheet, "sampled_at": 1000, "hashrate_hs": 1200,
                                          "accepted": 5, "password": "private-value"}))
            with patch.object(rigdisk, "STATE", state), patch.object(rigdisk, "MINER_STATS", source):
                stats, history = rigdisk.miner_telemetry(sheet, True, 1000)
                self.assertEqual(stats, {"sampled_at": 1000, "hashrate_hs": 1200, "accepted": 5})
                self.assertEqual(history, [[1000, 1200]])
                self.assertEqual(rigdisk.miner_telemetry(sheet, True, 1010), (stats, history))
                self.assertEqual(rigdisk.miner_telemetry(sheet, True, 1061), (None, history))
                self.assertEqual(rigdisk.miner_telemetry(sheet, False, 1020), (None, history))
                self.assertEqual(rigdisk.miner_telemetry({**sheet, "algorithm": "other"}, True, 1010),
                                 (None, []))


class NvidiaRunfileTest(unittest.TestCase):
    url = "https://ru.download.nvidia.com/XFree86/Linux-x86_64/615.78.08/NVIDIA-Linux-x86_64-615.78.08.run"

    def test_restricts_source_and_requires_matching_version(self):
        def request(url):
            return rigdisk.nvidia_runfile_request({"url": url})

        self.assertEqual(request(self.url)["version"], "615.78.08")
        self.assertIsNone(request(self.url.replace("nvidia.com", "nvidia.com.example.org")))
        self.assertIsNone(request(self.url.replace("-615.78.08.run", "-610.10.10.run")))
        self.assertIsNone(rigdisk.nvidia_runfile_request({"url": self.url, "sha256": "missing"}))

    def test_mismatched_digest_never_runs_installer(self):
        with tempfile.TemporaryDirectory() as directory:
            state = pathlib.Path(directory)
            job = {"driver": {"url": self.url}, "status": "running"}
            receipt = state / "receipt.json"
            receipt.write_text(json.dumps(job))
            with (patch.object(rigdisk, "STATE", state),
                  patch.object(rigdisk, "nvidia_install_preflight"),
                  patch.object(rigdisk.urllib.request, "build_opener") as opener,
                  patch.object(rigdisk.subprocess, "run") as run):
                filename = self.url.rsplit("/", 1)[-1]
                checksum = ("1" * 64 + "  " + filename + "\n").encode()
                opener.return_value.open.side_effect = [io.BytesIO(checksum), io.BytesIO(b"unverified")]
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    rigdisk.run_nvidia_install(receipt, job)
                run.assert_not_called()

    def test_fetches_official_checksum_for_exact_filename(self):
        filename = self.url.rsplit("/", 1)[-1]
        canonical = self.url.replace("ru.download", "download") + ".sha256sum"
        for body, result in (
            ("A" * 64 + "  " + filename, "a" * 64),
            ("a" * 64 + "  other.run", None),
            ("<html>Not found</html>", None),
        ):
            with self.subTest(body=body):
                with patch.object(rigdisk.urllib.request, "build_opener") as build:
                    opener = build.return_value
                    opener.open.return_value = io.BytesIO(body.encode())
                    if result is None:
                        with self.assertRaisesRegex(ValueError, "контрольную сумму"):
                            rigdisk.nvidia_published_checksum(opener, self.url)
                    else:
                        self.assertEqual(rigdisk.nvidia_published_checksum(opener, self.url), result)
                    opener.open.assert_called_once_with(canonical, timeout=25)

    def test_verifies_loaded_version_after_reboot(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "job.json"
            waiting = {"status": "reboot-required", "version": "615.78.08", "boot_id": "old"}
            path.write_text(json.dumps(waiting))
            with (patch.object(rigdisk, "linux_boot_id", return_value="new"),
                  patch.object(rigdisk, "system_command", return_value="615.78.08")):
                self.assertEqual(rigdisk.check_nvidia_after_reboot(path, waiting)["status"], "done")

    def test_read_only_clock_command_queries_current_frequencies(self):
        args = rigdisk.DISK_COMMANDS["nvtool --clocks"]
        self.assertEqual(args[0], "/usr/bin/nvidia-smi")
        self.assertIn("clocks.current.graphics", args[1])
        self.assertIn("clocks.current.memory", args[1])


class MinerLogTest(unittest.TestCase):
    def test_reads_matches_and_tail_without_following_links(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(
                rigdisk, "MINER_LOG_ROOT", pathlib.Path(directory)):
            root = pathlib.Path(directory)
            log = root / "pminer.log"
            log.write_text("тест: started\npassword=private\ninfo\nдиагностика OK\n")
            payload = {"path": str(log), "filter": "тест:|диагностика", "lines": 2}
            result = rigdisk.read_miner_log(rigdisk.miner_log_request(payload))
            self.assertIn("тест: started", result)
            self.assertIn("Последние строки:\ninfo\nдиагностика OK", result)
            self.assertNotIn("private", result)
            self.assertIsNone(rigdisk.miner_log_request({**payload, "path": directory + "/../other.log"}))
            linked = root / "linked.log"
            linked.symlink_to(log)
            with self.assertRaises(OSError):
                rigdisk.read_miner_log(rigdisk.miner_log_request({**payload, "path": str(linked)}))


if __name__ == "__main__":
    unittest.main()

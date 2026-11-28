import json
import math
import os
import pathlib
import re
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = "app:/rigdisk-v1"
STATE = pathlib.Path("/var/lib/rigdisk")
API = "https://cloud-api.yandex.net/v1/disk/resources"
ACTIONS = {
    "start": ["systemctl", "start", "rig-miner.service"],
    "stop": ["systemctl", "stop", "rig-miner.service"],
    "restart": ["systemctl", "restart", "rig-miner.service"],
    "reboot": ["systemctl", "reboot"],
}


class Disk:
    def __init__(self, token):
        self.token = token

    def api(self, suffix, method="GET", **params):
        url = API + suffix + "?" + urllib.parse.urlencode(params)
        request = urllib.request.Request(
            url, method=method, headers={"Authorization": "OAuth " + self.token}
        )
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response) if method == "GET" else None

    def mkdir(self, path):
        try:
            self.api("", "PUT", path=path)
        except urllib.error.HTTPError as error:
            if error.code != 409:
                raise

    def link(self, operation, path, **params):
        href = self.api("/" + operation, path=path, **params)["href"]
        parsed = urllib.parse.urlsplit(href)
        if parsed.scheme != "https" or not parsed.hostname:
            raise ValueError("Invalid transfer URL")
        return href

    def write(self, path, data):
        request = urllib.request.Request(
            self.link("upload", path, overwrite="true"),
            data=json.dumps(data).encode(), method="PUT",
            headers={"Content-Type": "application/json"},
        )
        with urllib.request.urlopen(request, timeout=20):
            pass

    def read(self, path):
        with urllib.request.urlopen(self.link("download", path), timeout=20) as response:
            payload = response.read(8193)
            if len(payload) > 8192:
                raise ValueError("Command is too large")
            return json.loads(payload)

    def files(self, path):
        offset = 0
        while True:
            items = self.api("", path=path, limit=100, offset=offset)["_embedded"]["items"]
            yield from items
            if len(items) < 100:
                break
            offset += len(items)

    def delete(self, path):
        self.api("", "DELETE", path=path, permanently="true")


def atomic(path, value):
    temporary = path.with_suffix(".tmp")
    with temporary.open("w") as output:
        output.write(value)
        output.flush()
        os.fsync(output.fileno())
    temporary.replace(path)
    with_fd = os.open(path.parent, os.O_DIRECTORY)
    try:
        os.fsync(with_fd)
    finally:
        os.close(with_fd)


def uptime():
    return int(float(pathlib.Path("/proc/uptime").read_text().split()[0]))


def miner_status():
    result = subprocess.run(
        ["systemctl", "is-active", "rig-miner.service"],
        capture_output=True, text=True, timeout=5,
    )
    return result.stdout.strip() or "unknown"


def service_journal(token):
    try:
        result = subprocess.run(
            ["journalctl", "-u", "rigdisk.service", "-n", "50", "--no-pager",
             "--output=short-iso", "--truncate-newline"],
            capture_output=True, encoding="utf-8", errors="replace", timeout=5,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode != 0:
        return None
    output = result.stdout
    if token:
        output = output.replace(token, "[скрыто]")
    output = re.sub(r"https?://[^\s<>]+", "[URL скрыт]", output, flags=re.I)
    output = re.sub(
        r"(?i)\b(?:authorization|(?:access_|refresh_)?token|client_secret|password|api[_-]?key)"
        r"\s*[:=][^\r\n]*", "[секрет скрыт]", output,
    )
    return "\n".join(line[:320] for line in output.splitlines()[-50:])


def gpu_status():
    try:
        result = subprocess.run(
            ["nvidia-smi", "--query-gpu=name,temperature.gpu,power.draw",
             "--format=csv,noheader,nounits"], capture_output=True, text=True, timeout=5,
        )
        return result.stdout.splitlines()[:64] if result.returncode == 0 else []
    except (FileNotFoundError, subprocess.TimeoutExpired):
        return []


def gpu_power_limits():
    try:
        result = subprocess.run(
            ["nvidia-smi", "--query-gpu=uuid,name,power.limit,power.min_limit,power.max_limit",
             "--format=csv,noheader,nounits"], capture_output=True, text=True, timeout=5,
        )
    except (OSError, subprocess.TimeoutExpired):
        return []
    limits = []
    if result.returncode != 0:
        return limits
    for row in result.stdout.splitlines()[:64]:
        try:
            uuid, name, current, minimum, maximum = [field.strip() for field in row.split(",")]
            low, high = math.ceil(float(minimum)), math.floor(float(maximum))
            current = float(current)
            if re.fullmatch(r"GPU-[0-9a-fA-F-]{36}", uuid) and 0 < low <= high and math.isfinite(current):
                limits.append({"id": uuid, "name": name, "current": current, "min": low, "max": high})
        except (ValueError, OverflowError):
            continue
    return limits


def set_gpu_power_limit(payload):
    if not isinstance(payload, dict):
        return False
    watts = payload.get("watts")
    uuid = payload.get("gpu")
    if not isinstance(uuid, str) or type(watts) is not int:
        return False
    for gpu in gpu_power_limits():
        if gpu["id"] == uuid and gpu["min"] <= watts <= gpu["max"]:
            return subprocess.run(
                ["nvidia-smi", "-i", uuid, "-pl", str(watts)],
                capture_output=True, timeout=10, check=False,
            ).returncode == 0
    return False


CLOCK_OPTIONS = {
    "core": ("-lgc", "-rgc", 1),
    "memory": ("-lmc", "-rmc", 0),
}


def gpu_clocks():
    try:
        result = subprocess.run(
            ["nvidia-smi", "--query-gpu=uuid,name,clocks.current.graphics,clocks.current.memory,"
             "clocks.max.graphics,clocks.max.memory", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=5,
        )
    except (OSError, subprocess.TimeoutExpired):
        return []
    if result.returncode != 0:
        return []
    clocks = []
    for row in result.stdout.splitlines()[:64]:
        fields = [field.strip() for field in row.split(",")]
        if len(fields) != 6 or not re.fullmatch(r"GPU-[0-9a-fA-F-]{36}", fields[0]):
            continue
        uuid, name, *values = fields
        entry = {"id": uuid, "name": name}
        for key, value in zip(("core", "memory", "core_max", "memory_max"), values):
            if value.isascii() and value.isdecimal():
                entry[key] = int(value)
        clocks.append(entry)
    return clocks


def set_gpu_clock(payload):
    if not isinstance(payload, dict):
        return False
    uuid = payload.get("gpu")
    kind = payload.get("kind")
    mhz = payload.get("mhz")
    if not isinstance(uuid, str) or not isinstance(kind, str) or kind not in CLOCK_OPTIONS:
        return False
    if type(mhz) is not int or mhz < 0:
        return False
    gpu = next((item for item in gpu_clocks() if item["id"] == uuid), None)
    if gpu is None:
        return False
    lock, reset, column = CLOCK_OPTIONS[kind]
    command = ["nvidia-smi", "-i", uuid]
    if mhz == 0:
        command.append(reset)
    else:
        if mhz > gpu.get(kind + "_max", 0):
            return False
        result = subprocess.run(
            command + ["--query-supported-clocks=mem,gr", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=5, check=False,
        )
        supported = set()
        if result.returncode == 0:
            for row in result.stdout.splitlines():
                fields = row.split(",")
                if len(fields) == 2 and fields[column].strip().isascii() and fields[column].strip().isdecimal():
                    supported.add(int(fields[column]))
        if supported and mhz not in supported:
            return False
        command.extend((lock, f"{mhz},{mhz}"))
    return subprocess.run(command, capture_output=True, timeout=10, check=False).returncode == 0


def apply_flight_sheet(sheet):
    limits = {"name": 80, "miner": 40, "algorithm": 48, "wallet": 256,
              "worker": 80, "pool": 256}
    if not isinstance(sheet, dict) or sheet.keys() != limits.keys():
        return False
    for field, maximum in limits.items():
        value = sheet[field]
        if (not isinstance(value, str) or len(value) > maximum
                or any(ord(character) < 32 or ord(character) == 127 for character in value)
                or (field != "worker" and not value.strip())):
            return False
    if not re.fullmatch(r"[A-Za-z0-9_.-]+", sheet["miner"]):
        return False
    if not re.fullmatch(r"[A-Za-z0-9_./-]+", sheet["algorithm"]):
        return False
    atomic(STATE / "flight-sheet.conf", json.dumps(sheet, ensure_ascii=False))
    return True


def active_flight_sheet():
    try:
        data = json.loads((STATE / "flight-sheet.conf").read_text())
        return {"name": data["name"], "miner": data["miner"], "algorithm": data["algorithm"]}
    except (FileNotFoundError, ValueError, KeyError, TypeError):
        return None



def command(disk, rig_id, folder, name):
    if not re.fullmatch(r"[0-9a-f]{32}\.json", name):
        return
    path = folder + "/" + name
    data = disk.read(path)
    if not isinstance(data, dict):
        disk.delete(path)
        return
    action = data.get("action")
    expires = data.get("expires")
    if (data.get("rig") != rig_id or not isinstance(action, str)
            or (action not in ACTIONS and action not in ("flight-sheet", "gpu-power-limit", "gpu-clock")) or type(expires) is not int
            or not time.time() < expires <= time.time() + 300):
        disk.delete(path)
        return
    receipt = STATE / name
    if receipt.exists():
        status = receipt.read_text()
    else:
        atomic(receipt, "uncertain")
        try:
            if action == "flight-sheet":
                status = "accepted" if apply_flight_sheet(data.get("sheet")) else "failed"
            elif action == "gpu-power-limit":
                status = "accepted" if set_gpu_power_limit(data.get("payload")) else "failed"
            elif action == "gpu-clock":
                status = "accepted" if set_gpu_clock(data.get("payload")) else "failed"
            else:
                result = subprocess.run(ACTIONS[action], timeout=45, check=False)
                status = "accepted" if result.returncode == 0 else "failed"
        except (OSError, subprocess.TimeoutExpired):
            status = "uncertain"
        atomic(receipt, status)
    disk.write(f"{ROOT}/rigs/{rig_id}/result.json",
               {"id": name[:-5], "action": action, "status": status, "at": int(time.time())})
    disk.delete(path)


def main():
    STATE.mkdir(mode=0o700, exist_ok=True)
    identity = STATE / "id"
    if not identity.exists():
        atomic(identity, uuid.uuid4().hex)
    rig_id = identity.read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{32}", rig_id):
        raise ValueError("Invalid rig ID")
    token = pathlib.Path(os.environ["CREDENTIALS_DIRECTORY"], "token").read_text().strip()
    disk = Disk(token)
    rig = f"{ROOT}/rigs/{rig_id}"
    inbox = rig + "/commands"
    ready = False
    delay = 15
    while True:
        try:
            if not ready:
                for folder in (ROOT, ROOT + "/rigs", rig, inbox):
                    disk.mkdir(folder)
                ready = True
            disk.write(rig + "/status.json", {
                "id": rig_id, "name": socket.gethostname(), "seen": int(time.time()),
                "uptime": uptime(), "miner": miner_status(), "gpu": gpu_status(),
                "journal": service_journal(token),
                "flight_sheet_supported": True, "flight_sheet": active_flight_sheet(),
                "gpu_power_limits": gpu_power_limits(), "gpu_clocks": gpu_clocks(),
            })
            for item in list(disk.files(inbox)):
                if item["type"] == "file":
                    if not re.fullmatch(r"[0-9a-f]{32}\.json", item["name"]):
                        continue
                    try:
                        command(disk, rig_id, inbox, item["name"])
                    except ValueError:
                        disk.delete(inbox + "/" + item["name"])
            cutoff = time.time() - 86400
            for receipt in STATE.glob("*.json"):
                if receipt.stat().st_mtime < cutoff:
                    receipt.unlink()
            delay = 15
        except (OSError, ValueError, KeyError) as error:
            ready = False
            code = getattr(error, "code", "")
            print(f"Disk exchange failed: {type(error).__name__} {code}", flush=True)
            delay = min(delay * 2, 180)
        time.sleep(delay)


if __name__ == "__main__":
    os.umask(0o077)
    main()

import fcntl
import hashlib
import http.client
import ipaddress
import json
import math
import os
import pathlib
import platform
import shutil
import re
import socket
import stat
import subprocess
import ctypes
import sys
import tempfile
import time
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = "app:/rigdisk-v1"
STATE = pathlib.Path("/var/lib/rigdisk")
MINER_LOG_ROOT = pathlib.Path("/var/log/miner")
MINER_STATS = pathlib.Path("/run/rigdisk-miner/stats.json")
API = "https://cloud-api.yandex.net/v1/disk/resources"
NVIDIA_RUNFILE = re.compile(
    r"https://(?:download|[a-z]{2}\.download)\.nvidia\.com/XFree86/Linux-x86_64/"
    r"(?P<version>[0-9]{3}\.[0-9]{2}\.[0-9]{2})/NVIDIA-Linux-x86_64-(?P=version)\.run"
)
NVIDIA_DOWNLOAD_LIMIT = 2 * 1024**3
NVIDIA_DPKG_DRIVER = re.compile(
    r"(?:cuda-drivers|nvidia-(?:open|driver|kernel|dkms|smi|utils|modprobe|tesla|legacy)|"
    r"libnvidia-|libcuda1|firmware-nvidia-gsp)"
)
ACTIONS = {
    "start": ["systemctl", "start", "rig-miner.service"],
    "stop": ["systemctl", "stop", "rig-miner.service"],
    "restart": ["systemctl", "restart", "rig-miner.service"],
    "reboot": ["systemctl", "reboot"],
}


MAINTENANCE_UNIT = pathlib.Path("/etc/systemd/system/rigdisk-maintenance@.service")
MAINTENANCE_PACKAGES = {
    "wifi": ["network-manager", "wpasupplicant", "rfkill", "firmware-atheros",
             "firmware-brcm80211", "firmware-iwlwifi", "firmware-mediatek",
             "firmware-misc-nonfree", "firmware-realtek"],
    "time": ["systemd-timesyncd"],
    "amd": ["firmware-amd-graphics", "mesa-vulkan-drivers", "mesa-opencl-icd"],
    "nvidia-open": ["linux-headers-amd64", "nvidia-open"],
    "nvidia-legacy": ["linux-headers-amd64", "cuda-drivers"],
}
MAINTENANCE_SERVICES = {
    "ssh-start": (["/usr/bin/systemctl", "start", "ssh.service"],),
    "ssh-stop": (["/usr/bin/systemctl", "stop", "ssh.service"],),
}
DISK_COMMAND_NAME = re.compile(r"[\w][\w ./_=-]{0,119}")
POWEROFF = ["/usr/bin/systemctl", "poweroff"]
AGENT_PATH = pathlib.Path("/usr/local/lib/rigdisk/rigdisk.py")
AGENT_UPDATE_URL = "https://raw.githubusercontent.com/dzhelybaev/YaCucumber/refs/heads/version/{version}/agent/rigdisk.py"
AGENT_UPDATE_PROFILE = re.compile(r"agent-update-github:(v[0-9]{1,6}\.[0-9]{1,6})")
UPDATE_DIGEST = re.compile(r"[0-9a-f]{64}")
DISK_COMMANDS_FILE = pathlib.Path("/etc/rigdisk/disk-commands.json")
INSTALL_IPROUTE2 = ["/usr/bin/apt-get", "-o", "DPkg::Lock::Timeout=30", "install", "-y", "iproute2"]
APT_UPDATE = ["/usr/bin/apt-get", "-o", "APT::Update::Error-Mode=any", "update"]
DISK_COMMANDS = {
    "apt install iproute2": INSTALL_IPROUTE2,
    "uname -r": ["/usr/bin/uname", "-r"],
    "ip -br addr": ["/usr/sbin/ip", "-br", "addr"],
    "df -h": ["/usr/bin/df", "-h"],
    "free -h": ["/usr/bin/free", "-h"],
    "timedatectl status": ["/usr/bin/timedatectl", "status"],
    "nvidia-smi": ["/usr/bin/nvidia-smi"],
    "nvtool --clocks": ["/usr/bin/nvidia-smi",
                        "--query-gpu=index,name,pci.bus_id,pstate,clocks.current.graphics,"
                        "clocks.current.sm,clocks.current.memory,clocks.current.video",
                        "--format=csv"],
}


def local_disk_commands():
    commands = dict(DISK_COMMANDS)
    try:
        fd = os.open(DISK_COMMANDS_FILE, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as source:
            info = os.fstat(source.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != 0
                    or info.st_mode & 0o022 or info.st_size > 16384):
                return commands
            data = source.read(16385)
        if len(data) > 16384:
            return commands
        extra = json.loads(data)
    except (OSError, ValueError):
        return commands
    if not isinstance(extra, dict):
        return commands
    for name, args in list(extra.items())[:32]:
        if (name not in commands and DISK_COMMAND_NAME.fullmatch(name)
                and isinstance(args, list) and 1 <= len(args) <= 24
                and all(isinstance(arg, str) and 0 < len(arg) <= 256 and "\0" not in arg for arg in args)
                and args[0].startswith("/")):
            commands[name] = args
    return commands


def disk_commands():
    commands = local_disk_commands()
    catalog = {**commands, "poweroff": POWEROFF}
    try:
        aliases = json.loads((STATE / "command-aliases.json").read_text())
    except (OSError, ValueError):
        return commands
    if not isinstance(aliases, dict):
        return commands
    for name, action in aliases.items():
        if name not in commands and isinstance(action, str) and action in catalog:
            commands[name] = catalog[action]
    return commands


def add_disk_alias(payload):
    name, action = payload.get("name"), payload.get("target")
    catalog = local_disk_commands()
    if (not isinstance(name, str) or not DISK_COMMAND_NAME.fullmatch(name)
            or not isinstance(action, str) or (action != "poweroff" and action not in catalog)
            or name in catalog):
        return False
    path = STATE / "command-aliases.json"
    aliases = json.loads(path.read_text()) if path.exists() else {}
    if name in aliases:
        return aliases[name] == action
    if len(aliases) >= 32:
        return False
    atomic(path, json.dumps({**aliases, name: action}))
    return True


DIAGNOSTICS = (
    ["/usr/bin/uname", "-r"],
    ["/usr/sbin/ip", "-br", "addr"],
    ["/usr/bin/timedatectl", "status"],
    ["/usr/bin/lspci", "-nnk"],
    ["/usr/bin/nvidia-smi"],
)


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


def atomic(path, value, mode=None):
    temporary = path.with_suffix(".tmp")
    with temporary.open("w") as output:
        if mode is not None:
            os.fchmod(output.fileno(), mode)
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


def system_text(path):
    try:
        return pathlib.Path(path).read_text(errors="replace").strip()
    except OSError:
        return ""


def system_command(*args):
    try:
        result = subprocess.run(args, capture_output=True, text=True, timeout=3, check=False)
        return result.stdout.strip() if result.returncode == 0 else ""
    except (OSError, subprocess.TimeoutExpired):
        return ""


def root_disk():
    source = system_command("findmnt", "-n", "-o", "SOURCE", "--target", "/").split("[", 1)[0]
    disks = []
    if source.startswith("/dev/"):
        raw = system_command("lsblk", "--json", "--inverse", "--bytes", "--paths",
                             "--output", "NAME,TYPE,MODEL,SIZE,TRAN", "--", source)
        try:
            entries = list(json.loads(raw)["blockdevices"])
        except (ValueError, KeyError, TypeError):
            entries = []
        while entries and len(disks) < 8:
            item = entries.pop()
            if item["type"] == "disk":
                disk = {"device": item["name"], "model": (item.get("model") or "").strip(),
                        "size": item.get("size"), "transport": item.get("tran")}
                if disk not in disks:
                    disks.append(disk)
            entries.extend(item.get("children", []))
    return {"source": source, "disks": disks}


def public_ipv4():
    try:
        with urllib.request.urlopen("https://api.ipify.org", timeout=3) as response:
            address = ipaddress.IPv4Address(response.read(64).decode("ascii").strip())
        if address.is_global and not address.is_multicast:
            return str(address)
    except (OSError, ValueError, http.client.HTTPException):
        pass
    return None


def system_inventory():
    dmi = pathlib.Path("/sys/class/dmi/id")
    cpu_info = system_text("/proc/cpuinfo")
    match = re.search(r"^model name\s*:\s*(.+)$", cpu_info, re.MULTILINE)
    drivers = {}
    for device in pathlib.Path("/sys/bus/pci/devices").glob("*"):
        if not system_text(device / "class").startswith("0x03"):
            continue
        try:
            driver = (device / "driver").readlink().name
        except OSError:
            continue
        version = system_text(pathlib.Path("/sys/module") / driver / "version")
        drivers[driver] = version or None

    graphics_packages = {}
    if "amdgpu" in drivers or "radeon" in drivers:
        for package in ("mesa-vulkan-drivers", "mesa-opencl-icd"):
            installed = system_command("dpkg-query", "-W", "-f=${Status}\t${Version}", package)
            status, _, version = installed.partition("\t")
            if status == "install ok installed" and version:
                graphics_packages[package] = version

    try:
        os_name = platform.freedesktop_os_release().get("PRETTY_NAME", platform.system())
    except OSError:
        os_name = platform.system()
    return {
        "os": os_name, "kernel": platform.release(), "arch": platform.machine(),
        "cpu": match[1].strip() if match else platform.processor(),
        "cpu_threads": os.cpu_count(), "storage": root_disk(),
        "board_vendor": system_text(dmi / "board_vendor"),
        "board_model": system_text(dmi / "board_name"),
        "bios_version": system_text(dmi / "bios_version"),
        "bios_date": system_text(dmi / "bios_date"),
        "gpu_drivers": drivers, "graphics_packages": graphics_packages,
    }


def publish_system_inventory(disk, rig, boot_id):
    path = rig + "/system.json"
    try:
        snapshot = disk.read(path)
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        snapshot = None
    if (isinstance(snapshot, dict) and snapshot.get("boot_id") == boot_id
            and isinstance(snapshot.get("inventory"), dict)):
        return
    disk.write(path, {"boot_id": boot_id, "inventory": system_inventory()})


def network_addresses():
    addresses = []
    try:
        interfaces = json.loads(system_command("ip", "-j", "address", "show", "up", "scope", "global"))
        for entry in interfaces:
            ips = [item["local"] for item in entry.get("addr_info", [])
                   if item.get("scope") == "global" and "local" in item]
            if ips:
                addresses.append({"name": entry.get("ifname"), "ips": ips[:8],
                                  "mac": entry.get("address")})
    except (ValueError, TypeError):
        pass
    if addresses:
        return addresses[:12]

    output = system_command("nmcli", "-t", "-e", "no", "-f",
                            "GENERAL.DEVICE,GENERAL.HWADDR,IP4.ADDRESS,IP6.ADDRESS",
                            "device", "show")
    interface = None
    for line in output.splitlines():
        key, _, value = line.partition(":")
        if key == "GENERAL.DEVICE":
            interface = None if not value or value == "lo" else {
                "name": value, "ips": [], "mac": None}
            if interface is not None:
                addresses.append(interface)
        elif interface is not None and key == "GENERAL.HWADDR":
            if re.fullmatch(r"(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}", value):
                interface["mac"] = value
        elif interface is not None and key.startswith(("IP4.ADDRESS", "IP6.ADDRESS")):
            try:
                address = ipaddress.ip_interface(value).ip
            except ValueError:
                continue
            if not (address.is_loopback or address.is_link_local or address.is_unspecified):
                if len(interface["ips"]) < 8:
                    interface["ips"].append(str(address))
    return [entry for entry in addresses if entry["ips"]][:12]


def system_status():
    memory = {}
    for line in system_text("/proc/meminfo").splitlines():
        key, _, value = line.partition(":")
        if key in ("MemTotal", "MemAvailable"):
            try:
                memory[key] = int(value.split()[0]) * 1024
            except (IndexError, ValueError):
                continue

    cpu_temps = []
    for sensor in pathlib.Path("/sys/class/hwmon").glob("hwmon*"):
        if system_text(sensor / "name") not in {"coretemp", "k10temp", "zenpower", "cpu_thermal"}:
            continue
        for entry in sensor.glob("temp*_input"):
            try:
                value = int(system_text(entry)) / 1000
                if -40 <= value <= 150:
                    cpu_temps.append(value)
            except ValueError:
                continue

    usage = shutil.disk_usage("/")
    return {
        "cpu_temp_c": max(cpu_temps, default=None),
        "load": os.getloadavg(), "memory_total": memory.get("MemTotal"),
        "memory_available": memory.get("MemAvailable"),
        "storage": {"free": usage.free, "total": usage.total},
        "network": network_addresses(),
    }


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
    output = redact_output(result.stdout, token)
    return "\n".join(line[:320] for line in output.splitlines()[-50:])


def redact_output(output, token):
    if token:
        output = output.replace(token, "[скрыто]")
    output = re.sub(r"https?://[^\s<>]+", "[URL скрыт]", output, flags=re.I)
    return re.sub(
        r"(?i)\b(?:authorization|(?:access_|refresh_)?token|client_secret|password|api[_-]?key)"
        r"\s*[:=][^\r\n]*", "[секрет скрыт]", output,
    )


def amd_gpu_status(pci=pathlib.Path("/sys/bus/pci/devices"), ids=None):
    devices = []
    for device in sorted(pci.glob("*")):
        try:
            if (device.joinpath("vendor").read_text().strip() == "0x1002"
                    and int(device.joinpath("class").read_text(), 16) >> 16 == 0x03):
                device_id = device.joinpath("device").read_text().strip().removeprefix("0x")
                devices.append((device, device_id))
        except (OSError, ValueError):
            continue
    if not devices:
        return []

    names = {}
    try:
        result = subprocess.run(["lspci", "-D", "-nn", "-d", "1002:"],
                                capture_output=True, text=True, timeout=5)
        if result.returncode == 0:
            for line in result.stdout.splitlines():
                match = re.match(r"^(\S+) .*?\[03[0-9a-fA-F]{2}\]: (.+?) \[1002:[0-9a-fA-F]{4}\]", line)
                if match:
                    names[match[1]] = match[2].removeprefix("Advanced Micro Devices, Inc. [AMD/ATI] ")
    except (OSError, subprocess.TimeoutExpired):
        pass

    rows = []
    for device, device_id in devices[:64]:
        model = names.get(device.name) or f"AMD GPU [1002:{device_id}]"
        temperature, power = "", ""
        for monitor in sorted(device.glob("hwmon/hwmon*")):
            for field, divisor in (("temp1_input", 1000), ("power1_average", 1000000),
                                   ("power1_input", 1000000)):
                try:
                    value = str(int(monitor.joinpath(field).read_text()) / divisor)
                except (OSError, ValueError):
                    continue
                if field == "temp1_input":
                    temperature = temperature or value
                else:
                    power = power or value
        if ids is not None:
            ids.append(device.name)
        rows.append(f"{model.replace(',', ' ')}, {temperature}, {power}")
    return rows


def gpu_status():
    nvidia = []
    ids = []
    try:
        result = subprocess.run(
            ["nvidia-smi", "--query-gpu=uuid,name,temperature.gpu,power.draw",
             "--format=csv,noheader,nounits"], capture_output=True, text=True, timeout=5,
        )
        if result.returncode == 0:
            for row in result.stdout.splitlines()[:64]:
                uuid, separator, telemetry = row.partition(",")
                if separator and re.fullmatch(r"GPU-[0-9a-fA-F-]{36}", uuid.strip()):
                    nvidia.append(telemetry.strip())
                    ids.append(uuid.strip())
    except (OSError, subprocess.TimeoutExpired):
        pass
    amd = amd_gpu_status(ids=ids)[:64 - len(nvidia)]
    return nvidia + amd, ids[:len(nvidia) + len(amd)]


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


OFFSET_APIS = {
    "core_offset": "GpcClk",
    "memory_offset": "MemClk",
}


def gpu_clock_offset(uuid, kind, mhz=None):
    """Return the live offset and an error message, if any."""
    suffix = OFFSET_APIS[kind] + "VfOffset"
    try:
        nvml = ctypes.CDLL("libnvidia-ml.so.1")
        read = getattr(nvml, "nvmlDeviceGet" + suffix)
        write = getattr(nvml, "nvmlDeviceSet" + suffix)
    except (OSError, AttributeError):
        return None, "Драйвер NVIDIA не предоставляет API смещения."
    status = nvml.nvmlInit_v2()
    if status:
        return None, f"Ошибка запуска NVML: {status}."
    try:
        device = ctypes.c_void_p()
        status = nvml.nvmlDeviceGetHandleByUUID(uuid.encode("ascii"), ctypes.byref(device))
        if not status and mhz is not None:
            status = write(device, ctypes.c_int(mhz))
        value = ctypes.c_int()
        if not status:
            status = read(device, ctypes.byref(value))
        if status:
            error_string = nvml.nvmlErrorString
            error_string.restype = ctypes.c_char_p
            message = error_string(status)
            return None, message.decode(errors="replace") if message else f"Ошибка NVML: {status}."
        return value.value, ""
    finally:
        nvml.nvmlShutdown()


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
        for kind in OFFSET_APIS:
            offset, _ = gpu_clock_offset(uuid, kind)
            if offset is not None:
                entry[kind] = offset
        clocks.append(entry)
    return clocks


def set_gpu_clock(payload, details=None):
    def fail(message):
        if details is not None:
            details.append(message)
        return False

    if not isinstance(payload, dict):
        return fail("Некорректные параметры частоты.")
    uuid = payload.get("gpu")
    kind = payload.get("kind")
    mhz = payload.get("mhz")
    if not isinstance(uuid, str) or not isinstance(kind, str) or (kind not in CLOCK_OPTIONS and kind not in OFFSET_APIS):
        return fail("Некорректные параметры частоты.")
    if type(mhz) is not int or not -(2**31) <= mhz < 2**31:
        return fail("Некорректное значение частоты.")
    if kind in CLOCK_OPTIONS and mhz < 0:
        return fail("Фиксированная частота не может быть отрицательной.")
    gpu = next((item for item in gpu_clocks() if item["id"] == uuid), None)
    if gpu is None:
        return fail("Видеокарта не найдена в отчёте NVIDIA.")
    if kind in OFFSET_APIS:
        if kind not in gpu:
            return fail("Эта карта или драйвер не поддерживает чтение смещения.")
        applied, error = gpu_clock_offset(uuid, kind, mhz)
        if error:
            return fail(error)
        if applied != mhz:
            return fail(f"Запрошено {mhz} МГц; драйвер сообщает {applied} МГц.")
        return True
    lock, reset, column = CLOCK_OPTIONS[kind]
    command = ["nvidia-smi", "-i", uuid]
    if mhz == 0:
        command.append(reset)
    else:
        if mhz > gpu.get(kind + "_max", 0):
            return fail(f"Запрошено {mhz} МГц, максимум по данным драйвера: {gpu.get(kind + '_max', 0)} МГц.")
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
            return fail(f"В списке поддерживаемых частот драйвера нет {mhz} МГц.")
        command.extend((lock, f"{mhz},{mhz}"))
    result = subprocess.run(command, capture_output=True, text=True, timeout=10, check=False)
    if result.returncode:
        return fail((result.stderr or result.stdout or f"Код выхода nvidia-smi: {result.returncode}").strip()[:500])
    return True


def valid_flight_sheet(sheet):
    limits = {"name": 80, "miner": 40, "algorithm": 48, "wallet": 256,
              "worker": 80, "pool": 1024}
    optional = {"install_url": 1024, "wallet_template": 256, "password": 256, "extra": 256}
    if (not isinstance(sheet, dict) or not limits.keys() <= sheet.keys()
            or not sheet.keys() <= (limits.keys() | optional.keys())):
        return False
    for field, value in sheet.items():
        maximum = limits[field] if field in limits else optional[field]
        if (not isinstance(value, str) or len(value) > maximum
                or any((ord(c) < 32 and not (field == "pool" and c in "\r\n"))
                       or ord(c) == 127 for c in value)
                or (field in limits and field != "worker" and not value.strip())):
            return False
    url = sheet.get("install_url")
    if url:
        try:
            parsed = urllib.parse.urlsplit(url)
            if parsed.scheme != "https" or not parsed.hostname or parsed.username is not None:
                return False
        except ValueError:
            return False
    if not re.fullmatch(r"[A-Za-z0-9_.-]+", sheet["miner"]):
        return False
    if not re.fullmatch(r"[A-Za-z0-9_./-]+", sheet["algorithm"]):
        return False
    return True


def apply_flight_sheet(sheet):
    if not valid_flight_sheet(sheet):
        return False
    atomic(STATE / "flight-sheet.conf", json.dumps(sheet, ensure_ascii=False))
    return True


def read_miner_stats(sheet, now):
    if not sheet:
        return None
    stats = None
    try:
        fd = os.open(MINER_STATS, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW)
        with os.fdopen(fd, "rb") as stream:
            raw = stream.read(8193) if stat.S_ISREG(os.fstat(stream.fileno()).st_mode) else b""
        data = json.loads(raw) if len(raw) <= 8192 else {}
        sampled = data["sampled_at"]
        rate = data["hashrate_hs"]
        if (data["miner"] == sheet["miner"] and data["algorithm"] == sheet["algorithm"]
                and type(sampled) is int and now - 60 <= sampled <= now + 5
                and type(rate) in (int, float) and 0 <= rate <= 1e24):
            stats = {"sampled_at": sampled, "hashrate_hs": rate}
            for key in ("accepted", "rejected", "stale", "uptime_seconds"):
                value = data.get(key)
                if type(value) is int and 0 <= value <= 2**53 - 1:
                    stats[key] = value
            per_gpu = data.get("gpu_hashrate_hs")
            if isinstance(per_gpu, dict):
                stats["gpu_hashrate_hs"] = {
                    key: value for key, value in list(per_gpu.items())[:64]
                    if re.fullmatch(r"(?:GPU-[0-9a-fA-F-]{36}|[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\.[0-7])", key)
                    and type(value) in (int, float) and 0 <= value <= 1e24
                }
            version = data.get("version")
            if isinstance(version, str) and re.fullmatch(r"[A-Za-z0-9_. +()-]{1,64}", version):
                stats["version"] = version
    except (OSError, KeyError, TypeError, ValueError):
        pass
    return stats


def miner_telemetry(sheet, running, now):
    if not sheet:
        return None, []
    identity = [sheet["name"], sheet["miner"], sheet["algorithm"]]
    stats = read_miner_stats(sheet, now) if running else None
    path = STATE / "hashrate-history.json"
    points = []
    try:
        saved = json.loads(path.read_text())
        if saved["sheet"] == identity:
            points = [point for point in saved["points"][-120:] if now - 3600 <= point[0] <= now + 5]
    except (OSError, ValueError, KeyError, TypeError, IndexError):
        pass
    if stats and (not points or points[-1][0] < stats["sampled_at"]):
        points = (points + [[stats["sampled_at"], stats["hashrate_hs"]]])[-120:]
        try:
            atomic(path, json.dumps({"sheet": identity, "points": points}))
        except OSError:
            pass
    return stats, points


def active_flight_sheet():
    try:
        data = json.loads((STATE / "flight-sheet.conf").read_text())
        return {"name": data["name"], "miner": data["miner"], "algorithm": data["algorithm"]}
    except (FileNotFoundError, ValueError, KeyError, TypeError):
        return None



def watchdog_config():
    try:
        data = json.loads((STATE / "watchdog.conf").read_text())
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def protection_fields(payload, flags, ranges, choices):
    result = {}
    for field in flags:
        value = payload.get(field, False)
        if type(value) is not bool:
            raise ValueError(field)
        result[field] = value
    for field, (default, minimum, maximum) in ranges.items():
        value = payload.get(field, default)
        if type(value) not in (int, float) or not minimum <= value <= maximum:
            raise ValueError(field)
        result[field] = value
    for field, values in choices.items():
        value = payload.get(field, values[0])
        if value not in values:
            raise ValueError(field)
        result[field] = value
    return result


def extended_watchdog(payload):
    fields = protection_fields(
        payload, ("reboot_on_low", "gpu_error", "load_on", "asr_on", "shares_on", "power_on", "skip_offline"),
        {"restart_minutes": (3, 1, 120), "reboot_minutes": (5, 1, 120),
         "load_max": (4, 0.01, 10000), "asr_min": (95, 1, 100),
         "share_minutes": (10, 1, 120), "power_min": (180, 0, 100000),
         "power_max": (450, 1, 100000)},
        {"scope": ("rig", "miner", "algorithm"), "power_action": ("reboot", "restart", "stop", "log")})
    if fields["power_min"] >= fields["power_max"]:
        raise ValueError("power")
    thresholds = payload.get("thresholds", {})
    if not isinstance(thresholds, dict) or len(thresholds) > 64:
        raise ValueError("thresholds")
    if any(not isinstance(k, str) or not 1 <= len(k) <= 100
           or type(v) not in (int, float) or not 0 < v <= 1e24 for k, v in thresholds.items()):
        raise ValueError("thresholds")
    fields["thresholds"] = thresholds
    return fields


def total_gpu_power(rows):
    try:
        watts = [float(row.rsplit(",", 1)[1]) for row in rows]
    except (ValueError, IndexError):
        return None
    return sum(watts) if watts and all(0 <= value <= 3000 for value in watts) else None


def watchdog_decision(config, state, now, rows, stats, sheet, load, gpu_error):
    def sustained(key, condition, seconds):
        if not condition:
            state.pop(key, None)
            return False
        return now - state.setdefault(key, now) >= seconds

    threshold = config.get("hashrate_hs")
    if config["scope"] != "rig":
        threshold = config["thresholds"].get((sheet or {}).get(config["scope"]))
    low = bool(config["hashrate_enabled"] and threshold and stats and stats["hashrate_hs"] < threshold)
    if stats and not low:
        state.pop("recovering", None)
    low_ready = sustained("low", low, 60 * config["restart_minutes"])
    if low and "recovering" in state:
        if config["reboot_on_low"] and now - state["recovering"] >= 60 * config["reboot_minutes"]:
            return "reboot", "Хешрейт не восстановился после перезапуска"
    elif low_ready:
        return "restart", "Хешрейт ниже порога"

    if config["gpu_error"] and gpu_error:
        return "reboot", "Ошибка GPU в журнале ядра"
    if sustained("load", config["load_on"] and load >= config["load_max"], 60):
        return "reboot", "Высокая нагрузка системы"
    power = total_gpu_power(rows)
    if sustained("power", config["power_on"] and power is not None
                 and not config["power_min"] <= power <= config["power_max"], 30):
        return config["power_action"], "Мощность GPU вне заданного диапазона"

    counters = None if not stats else (stats.get("accepted"), stats.get("rejected"))
    if not counters or None in counters:
        state.pop("shares", None)
        state.pop("share_time", None)
        state.pop("asr", None)
        return None
    previous = state.get("shares")
    if previous != counters:
        state["shares"] = counters
        state["share_time"] = now
    accepted, rejected = counters
    if config["shares_on"] and now - state.get("share_time", now) >= 60 * config["share_minutes"]:
        return "restart", "Нет новых шар"
    total = accepted + rejected
    if sustained("asr", config["asr_on"] and total >= 10 and accepted * 100 / total < config["asr_min"], 60):
        return "restart", "Доля принятых шар ниже порога"
    return None


def read_gpu_errors():
    output = system_command("journalctl", "-k", "-b", "--since", "45 seconds ago", "-n", "200",
                            "-o", "short-monotonic", "--no-pager")
    return {line for line in output.splitlines() if re.search(
        r"NVRM: Xid|amdgpu.*(?:ring .*timeout|GPU reset begin|GPU fault)", line, re.I)}


def fan_config(payload):
    profile = protection_fields(
        payload, ("enabled", "smart", "reboot_on_error"),
        {"fixed": (45, 0, 100), "minimum": (31, 0, 100), "maximum": (95, 0, 100),
         "core": (60, 1, 125), "memory": (70, 1, 125), "critical": (80, 1, 125)},
        {"mode": ("auto", "fixed"), "critical_action": ("stop", "poweroff", "log")})
    if profile["minimum"] > profile["maximum"] or profile["critical"] <= max(profile["core"], profile["memory"]):
        raise ValueError("fan limits")
    return profile


def fan_monitors():
    for device in pathlib.Path("/sys/bus/pci/devices").glob("*"):
        if not system_text(device / "class").startswith("0x03"):
            continue
        for monitor in device.glob("hwmon/hwmon*"):
            if all(os.access(monitor / field, os.W_OK) for field in ("pwm1", "pwm1_enable")):
                yield monitor


def fan_temperatures(monitor):
    core = float(system_text(monitor / "temp1_input")) / 1000
    memory = None
    for label in monitor.glob("temp*_label"):
        if system_text(label).lower() in ("mem", "memory", "vram"):
            memory = float(system_text(label.with_name(label.name.replace("_label", "_input")))) / 1000
            break
    if not -40 <= core <= 150 or (memory is not None and not -40 <= memory <= 150):
        raise ValueError("fan sensors")
    return core, memory


def fan_speed(profile, current, core, memory, cool_cycles):
    if profile["mode"] == "fixed":
        return profile["fixed"], 0
    delta = core - profile["core"]
    if memory is not None:
        delta = max(delta, memory - profile["memory"])
    if delta > 0:
        current += min(20, max(2, delta * 2))
        cool_cycles = 0
    elif delta <= -3:
        cool_cycles += 1
        if not profile["smart"] or cool_cycles >= 3:
            current -= 2 if profile["smart"] else 5
    else:
        cool_cycles = 0
    return min(profile["maximum"], max(profile["minimum"], current)), cool_cycles


def protection_config(name):
    try:
        value = json.loads((STATE / name).read_text())
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def run_autofan():
    managed = {}
    last_action = None
    state = None
    while True:
        try:
            profile = protection_config("autofan.conf")
            monitors = set(fan_monitors()) if profile.get("enabled") else set()
            for monitor in managed.keys() - monitors:
                if monitor.exists():
                    (monitor / "pwm1_enable").write_text("2")
                del managed[monitor]
            errors = 0
            critical = False
            missing_memory = 0
            for monitor in monitors:
                try:
                    core, memory = fan_temperatures(monitor)
                    missing_memory += memory is None
                    critical |= max(core, memory if memory is not None else core) >= profile["critical"]
                    current = int(system_text(monitor / "pwm1")) * 100 / 255
                    speed, cycles = fan_speed(profile, current, core, memory, managed.get(monitor, 0))
                    if max(core, memory if memory is not None else core) >= profile["critical"]:
                        speed = max(speed, profile["maximum"])
                    (monitor / "pwm1_enable").write_text("1")
                    managed[monitor] = cycles
                    (monitor / "pwm1").write_text(str(round(speed * 255 / 100)))
                except (OSError, ValueError):
                    errors += 1
                    try:
                        (monitor / "pwm1_enable").write_text("2")
                        managed.pop(monitor, None)
                    except OSError:
                        pass
            status = {"cards": len(monitors) - errors, "errors": errors, "without_memory_sensor": missing_memory}
            if state != status:
                atomic(STATE / "autofan-status", json.dumps(status))
                state = status
            action = profile["critical_action"] if critical else (
                "reboot" if errors and profile.get("reboot_on_error") and uptime() >= 300 else None)
            if action and action != last_action:
                print(f"AutoFan: {action}, перегрев={critical}, ошибки={errors}.", flush=True)
                if action != "log":
                    result = subprocess.run(ACTIONS[action] if action != "poweroff" else POWEROFF,
                                            timeout=45, check=False)
                    if result.returncode != 0:
                        action = None
            last_action = action
        except (KeyError, OSError, ValueError, subprocess.TimeoutExpired):
            print("AutoFan: ошибка применения настроек.", flush=True)
        time.sleep(10)


def save_watchdog(payload):
    if not isinstance(payload, dict):
        return False
    temperature, rate = payload.get("temperature_c"), payload.get("hashrate_hs")
    if temperature is not None and (type(temperature) is not int or not 1 <= temperature <= 125):
        return False
    if rate is not None and (type(rate) not in (int, float) or not 0 < rate <= 1e24):
        return False
    config = {"temperature_c": temperature, "hashrate_hs": rate}
    for key, default in (("enabled", bool(temperature or rate)),
                         ("temperature_enabled", temperature is not None),
                         ("hashrate_enabled", rate is not None)):
        value = payload.get(key, default)
        if type(value) is not bool:
            return False
        config[key] = value
    if ((config["temperature_enabled"] and temperature is None)
            or (config["hashrate_enabled"] and rate is None and "extended" not in payload)):
        return False
    if "extended" in payload:
        if not isinstance(payload["extended"], dict):
            return False
        try:
            extra = extended_watchdog(payload["extended"])
            if config["hashrate_enabled"] and not (rate if extra["scope"] == "rig" else extra["thresholds"]):
                return False
            config["extended"] = extra
        except ValueError:
            return False
    atomic(STATE / "watchdog.conf", json.dumps(config))
    return True


def overheated_gpu(rows, threshold):
    for row in rows:
        fields = row.rsplit(",", 2)
        if len(fields) != 3:
            continue
        name, raw, _ = fields
        try:
            temperature = float(raw)
        except ValueError:
            continue
        if threshold <= temperature <= 150:
            return name, temperature
    return None


def run_watchdog():
    # This loop is independent of the Disk exchange and its backoff.
    previous = None
    active_since = last_restart = last_sample = None
    low_samples = 0
    decisions = {}
    seen_errors = set()
    last_action = None
    while True:
        try:
            config = watchdog_config()
            temperature = config.get("temperature_c")
            threshold = config.get("hashrate_hs")
            if not config.get("enabled", True) or not config.get("temperature_enabled", True):
                temperature = None
            if not config.get("enabled", True) or not config.get("hashrate_enabled", True):
                threshold = None
            extended = config.get("extended") if config.get("enabled", True) else None
            if config != previous:
                decisions.clear()
                seen_errors = read_gpu_errors() if extended and extended["gpu_error"] else set()
                active_since = last_sample = None
                low_samples = 0
                previous = config
            if not (temperature or threshold or extended) or miner_status() != "active":
                active_since = last_sample = None
                low_samples = 0
                recovery = decisions.get("recovering")
                decisions.clear()
                if extended and recovery is not None:
                    decisions["recovering"] = recovery
            else:
                now = time.monotonic()
                if active_since is None:
                    active_since = now
                rows = gpu_status()[0] if temperature or (extended and extended["power_on"]) else []
                hot = overheated_gpu(rows, temperature) if temperature else None
                if hot:
                    name, value = hot
                    result = subprocess.run(ACTIONS["stop"], timeout=45, check=False)
                    print(f"Watchdog: {name} {value:g} °C, порог {temperature} °C. "
                          f"Остановка майнера: код {result.returncode}.", flush=True)
                    active_since = last_sample = None
                    low_samples = 0
                elif extended and now - active_since >= 60:
                    sheet = active_flight_sheet()
                    stats = read_miner_stats(sheet, int(time.time()))
                    current_errors = read_gpu_errors() if extended["gpu_error"] else set()
                    rule = watchdog_decision({**config, **extended}, decisions, now, rows, stats, sheet,
                                             os.getloadavg()[0], bool(current_errors - seen_errors))
                    seen_errors = current_errors
                    if rule:
                        action, reason = rule
                        cooldown = 60 if action == "reboot" else 300
                        if ((last_action is None or now - last_action >= cooldown)
                                and (action != "reboot" or uptime() >= 300)
                                and (action != "reboot" or not extended["skip_offline"] or public_ipv4())):
                            last_action = now
                            print(f"Watchdog: {reason}. Действие: {action}.", flush=True)
                            if action != "log":
                                args = ["systemctl", "try-restart", "rig-miner.service"] if action == "restart" else ACTIONS[action]
                                result = subprocess.run(args, timeout=45, check=False)
                                if action == "restart" and result.returncode == 0:
                                    decisions.pop("share_time", None)
                                    decisions["shares"] = None
                                    if reason == "Хешрейт ниже порога":
                                        decisions["recovering"] = now
                elif threshold and now - active_since >= 60:
                    stats = read_miner_stats(active_flight_sheet(), int(time.time()))
                    if stats is None:
                        low_samples = 0
                    elif stats["sampled_at"] != last_sample:
                        last_sample = stats["sampled_at"]
                        low_samples = low_samples + 1 if stats["hashrate_hs"] < threshold else 0
                        if low_samples >= 3 and (last_restart is None or now - last_restart >= 300):
                            last_restart = now
                            low_samples = 0
                            active_since = now
                            result = subprocess.run(["systemctl", "try-restart", "rig-miner.service"],
                                                    timeout=45, check=False)
                            print(f"Watchdog: {stats['hashrate_hs']:g} H/s, порог {threshold:g} H/s. "
                                  f"Перезапуск майнера: код {result.returncode}.", flush=True)
        except (OSError, ValueError, AttributeError, subprocess.TimeoutExpired) as error:
            print(f"Watchdog: ошибка проверки ({type(error).__name__}).", flush=True)
        time.sleep(10)


def maintenance_result(path, status, output="", exit_code=None):
    result = json.loads(path.read_text())
    result.update(status=status, output=output, exit_code=exit_code, at=int(time.time()))
    atomic(path, json.dumps(result))


def update_agent(version):
    if not AGENT_UPDATE_PROFILE.fullmatch("agent-update-github:" + version):
        return False, "Укажите версию агента в формате v0.5."
    url = AGENT_UPDATE_URL.format(version=version)
    try:
        with urllib.request.urlopen(url, timeout=20) as response:
            if response.geturl() != url:
                return False, "GitHub перенаправил загрузку агента. Обновление остановлено."
            binary = response.read(262145)
    except urllib.error.HTTPError as error:
        if error.code in (403, 404):
            return False, f"Файл агента недоступен на GitHub. Проверьте доступ к ветке version/{version}."
        raise
    if not binary or len(binary) > 262144:
        return False, "Недопустимый размер файла агента."
    previous = AGENT_PATH.read_bytes().decode("utf-8")
    digest = hashlib.sha256(binary).hexdigest()
    if previous.encode("utf-8") == binary:
        return True, "Эта версия уже установлена."
    source_text = binary.decode("utf-8")
    compile(source_text, str(AGENT_PATH), "exec")

    heartbeat = STATE / "agent-heartbeat"
    heartbeat.unlink(missing_ok=True)
    atomic(STATE / "agent-previous.py", previous)
    confirmed = False
    try:
        atomic(AGENT_PATH, source_text, 0o644)
        if subprocess.run(["systemctl", "restart", "rigdisk.service"], timeout=30, check=False).returncode == 0:
            deadline = time.monotonic() + 90
            while time.monotonic() < deadline:
                if heartbeat.exists() and heartbeat.read_text().strip() == digest:
                    confirmed = True
                    return True, "Агент обновлён и вышел на связь."
                time.sleep(2)
    finally:
        if not confirmed:
            atomic(AGENT_PATH, previous, 0o644)
            subprocess.run(["systemctl", "restart", "rigdisk.service"], timeout=30, check=True)
    return False, "Новая версия не вышла на связь. Восстановлена предыдущая версия."


def publish_poweroff(disk, rig, name, expires):
    receipt = STATE / "maintenance" / name
    receipt.parent.mkdir(mode=0o700, exist_ok=True)
    if receipt.exists():
        return
    result_path = f"{rig}/maintenance-results/{name}"
    result = {"id": name[:-5], "status": "accepted", "at": int(time.time()),
              "output": "Риг принял команду выключения."}
    disk.write(result_path, result)
    if time.time() >= expires:
        atomic(receipt, json.dumps({**result, "status": "failed", "output": "Срок команды истёк."}))
        return
    atomic(receipt, json.dumps({**result, "published": "accepted"}))
    try:
        launch = subprocess.run(POWEROFF, timeout=10, check=False)
        if launch.returncode == 0:
            return
        status, output = "failed", "systemd отклонил выключение."
    except (OSError, subprocess.TimeoutExpired):
        status, output = "uncertain", "Не удалось проверить запуск выключения."
    maintenance_result(receipt, status, output)


def nvidia_runfile_request(payload):
    url, checksum = payload.get("url"), payload.get("sha256")
    match = NVIDIA_RUNFILE.fullmatch(url) if isinstance(url, str) else None
    if not match:
        return None
    request = {"url": url, "version": match["version"]}
    if "sha256" in payload:
        if not isinstance(checksum, str) or not UPDATE_DIGEST.fullmatch(checksum):
            return None
        request["sha256"] = checksum
    return request


class NvidiaRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urllib.parse.urlsplit(newurl)
        if (target.scheme != "https" or not target.hostname
                or not target.hostname.endswith(".nvidia.com") or target.username is not None
                or target.port not in (None, 443)):
            raise ValueError("Недопустимое перенаправление NVIDIA.")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def nvidia_published_checksum(opener, url):
    path = urllib.parse.urlsplit(url).path
    filename = path.rsplit("/", 1)[-1].encode("ascii")
    try:
        with opener.open("https://download.nvidia.com" + path + ".sha256sum", timeout=25) as response:
            body = response.read(4097)
    except (OSError, http.client.HTTPException) as error:
        raise ValueError("Не удалось получить контрольную сумму с сайта NVIDIA.") from error
    match = re.fullmatch(rb"([0-9a-fA-F]{64}) [ *]" + re.escape(filename), body.strip())
    if len(body) > 4096 or not match:
        raise ValueError("Сайт NVIDIA вернул неверную контрольную сумму установщика.")
    return match[1].decode("ascii").lower()


def nvidia_install_preflight():
    if platform.machine() != "x86_64":
        raise ValueError("Для этого установщика NVIDIA нужна архитектура x86-64.")
    if pathlib.Path("/sys/module/nouveau").exists():
        raise ValueError("Загружен nouveau. Подготовьте риг для установки NVIDIA.")
    for secure_boot in pathlib.Path("/sys/firmware/efi/efivars").glob("SecureBoot-*"):
        if secure_boot.read_bytes()[4:5] == b"\x01":
            raise ValueError("Secure Boot включён. Для этого режима используйте настроенный пакетный драйвер.")
    packages = subprocess.run(["dpkg-query", "-W", "-f=${db:Status-Status}\t${binary:Package}\n"],
                              capture_output=True, text=True, timeout=10, check=True)
    for line in packages.stdout.splitlines():
        state, _, package = line.partition("\t")
        if state in ("installed", "unpacked", "half-installed", "half-configured") and NVIDIA_DPKG_DRIVER.match(package):
            raise ValueError("Обнаружен пакетный драйвер NVIDIA. Обновите его через APT.")
    if not (pathlib.Path("/lib/modules") / platform.release() / "build" / "Makefile").is_file():
        raise ValueError("Нужны заголовки запущенного ядра Linux.")
    missing = [tool for tool in ("gcc", "make", "ld", "dkms") if not shutil.which(tool)]
    if missing:
        raise ValueError("Не установлены инструменты: " + ", ".join(missing))
    for unit in ("display-manager.service", "rig-miner.service"):
        result = subprocess.run(["systemctl", "is-active", unit],
                                capture_output=True, text=True, timeout=5, check=False)
        if result.stdout.strip() in ("active", "activating", "reloading", "deactivating"):
            raise ValueError("Остановите " + unit + " перед установкой.")


def linux_boot_id():
    return system_text("/proc/sys/kernel/random/boot_id")


def run_nvidia_install(path, request):
    driver = request.get("driver")
    expected = nvidia_runfile_request(driver) if isinstance(driver, dict) else None
    if not expected:
        raise ValueError("Укажите официальный HTTPS-адрес установщика NVIDIA.")
    for sibling in path.parent.glob("*.json"):
        if sibling != path and json.loads(sibling.read_text()).get("status") == "reboot-required":
            raise ValueError("Сначала перезагрузите риг для проверки предыдущей установки.")
    nvidia_install_preflight()
    with tempfile.TemporaryDirectory(prefix="rigdisk-nvidia-", dir=STATE) as directory:
        file = pathlib.Path(directory) / "nvidia.run"
        digest = hashlib.sha256()
        size = 0
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NvidiaRedirect())
        checksum = nvidia_published_checksum(opener, expected["url"])
        if "sha256" in expected and expected["sha256"] != checksum:
            raise ValueError("Переданная контрольная сумма SHA-256 отличается от опубликованной NVIDIA.")
        with opener.open(expected["url"], timeout=25) as response, file.open("wb") as output:
            for chunk in iter(lambda: response.read(1024**2), b""):
                size += len(chunk)
                if size > NVIDIA_DOWNLOAD_LIMIT:
                    raise ValueError("Размер установщика превышает 2 ГиБ.")
                digest.update(chunk)
                output.write(chunk)
        if digest.hexdigest() != checksum:
            raise ValueError("Контрольная сумма SHA-256 не совпала.")
        nvidia_install_preflight()
        with tempfile.TemporaryFile() as log:
            install = subprocess.run(["/bin/sh", str(file), "--silent", "--dkms"],
                                     stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                                     timeout=900, check=False)
            end = log.seek(0, os.SEEK_END)
            log.seek(max(0, end - 6000))
            output = redact_output(log.read().decode(errors="replace"),
                                   system_text("/etc/rigdisk/token"))
        if install.returncode:
            maintenance_result(path, "failed", output or "Установщик завершился с ошибкой.", install.returncode)
            return

    result = json.loads(path.read_text())
    result.update(status="reboot-required", at=int(time.time()), exit_code=0,
                  boot_id=linux_boot_id(), version=expected["version"],
                  output="Установлена версия " + expected["version"]
                  + ". Перезагрузите риг и проверьте этот ответ повторно.")
    atomic(path, json.dumps(result))


def check_nvidia_after_reboot(path, result):
    boot_id = linux_boot_id()
    if not boot_id or boot_id == result.get("boot_id"):
        return result
    version = result["version"]
    versions = system_command("nvidia-smi", "--query-gpu=driver_version", "--format=csv,noheader").splitlines()
    if versions and all(line.strip() == version for line in versions):
        maintenance_result(path, "done", "Драйвер NVIDIA " + version + " работает.", 0)
    elif uptime() >= 120:
        running = ", ".join(line for line in dict.fromkeys(versions) if re.fullmatch(r"[0-9.]{1,32}", line))
        maintenance_result(path, "failed", "Версия " + version + " не подтверждена после перезагрузки. "
                           + ("Загружена: " + running if running else "Проверьте nvidia-smi и журнал NVIDIA."))
    return json.loads(path.read_text())


def miner_log_request(payload):
    path = payload.get("path")
    filters = payload.get("filter", "")
    lines = payload.get("lines")
    if (not isinstance(path, str) or not path.startswith(str(MINER_LOG_ROOT) + "/")
            or len(path) > 240 or not isinstance(filters, str) or len(filters) > 128
            or any(ord(c) < 32 for c in filters) or type(lines) is not int or not 1 <= lines <= 50):
        return None
    parts = path[len(str(MINER_LOG_ROOT)) + 1:].split("/")
    if not all(re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]*", part) for part in parts):
        return None
    if not re.search(r"\.(?:log|txt)(?:\.[0-9]+)?$", parts[-1]):
        return None
    return {"path": path, "filter": filters, "lines": lines}


def read_miner_log(request):
    parts = request["path"][len(str(MINER_LOG_ROOT)) + 1:].split("/")
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY
    parent = os.open(MINER_LOG_ROOT, flags)
    try:
        for part in parts[:-1]:
            child = os.open(part, flags, dir_fd=parent)
            os.close(parent)
            parent = child
        descriptor = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
    finally:
        os.close(parent)
    with os.fdopen(descriptor, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ValueError("Нужен обычный файл журнала.")
        offset = max(0, info.st_size - 131072)
        stream.seek(offset)
        raw = stream.read(131072)
    if b"\0" in raw:
        raise ValueError("Журнал должен быть текстовым.")
    lines = redact_output(raw.decode(errors="replace"), system_text("/etc/rigdisk/token")).splitlines()
    if offset and lines:
        lines = lines[1:]
    result = ["Последние строки:"]
    patterns = [term.strip() for term in request["filter"].split("|") if term.strip()]
    if patterns:
        matched = [line for line in lines if any(term in line for term in patterns)]
        result = ["Совпадения в последних 128 КиБ:"] + [line[:300] for line in matched[-25:]]
        if not matched:
            result.append("Совпадений нет.")
        result.extend(("", "Последние строки:"))
    result.extend(line[:300] for line in lines[-request["lines"]:])
    if not lines:
        result.append("Журнал пуст.")
    return "\n".join(result)


def run_maintenance(command_id):
    if not re.fullmatch(r"[0-9a-f]{32}", command_id):
        raise ValueError("Invalid maintenance ID")
    path = STATE / "maintenance" / (command_id + ".json")
    request = json.loads(path.read_text())
    if request["status"] != "queued":
        return
    profile = request["profile"]
    with (path.parent / "worker.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            maintenance_result(path, "failed", "Другая команда обслуживания уже выполняется.")
            return
        maintenance_result(path, "running")
        if profile == "miner-log":
            log = request.get("log_request")
            validated = miner_log_request(log) if isinstance(log, dict) else None
            if not validated:
                maintenance_result(path, "failed", "Укажите файл .log или .txt внутри /var/log/miner.")
                return
            try:
                maintenance_result(path, "done", read_miner_log(validated), 0)
            except (OSError, ValueError):
                maintenance_result(path, "failed", "Не удалось прочитать текстовый журнал. Проверьте путь.")
            return
        if profile == "nvidia-runfile":
            try:
                run_nvidia_install(path, request)
            except ValueError as error:
                maintenance_result(path, "failed", str(error))
            except (OSError, subprocess.SubprocessError) as error:
                maintenance_result(path, "failed", "Ошибка загрузки или установки: " + type(error).__name__)
            return
        update = AGENT_UPDATE_PROFILE.fullmatch(profile)
        if update:
            try:
                success, message = update_agent(update[1])
            except (OSError, ValueError, KeyError, SyntaxError, subprocess.SubprocessError):
                success, message = False, "Ошибка обновления агента. Проверьте журнал службы обслуживания."
            maintenance_result(path, "done" if success else "failed", message)
            return
        install = ["/usr/bin/apt-get", "-o", "DPkg::Lock::Timeout=30", "install", "-y"]
        if profile.startswith("disk:"):
            args = disk_commands().get(profile[5:])
            if args is None:
                maintenance_result(path, "failed", "Команда больше не разрешена на риге.")
                return
            steps = (APT_UPDATE, args) if args == INSTALL_IPROUTE2 else (args,)
        elif profile == "diagnostics":
            steps = DIAGNOSTICS
        elif profile == "amd-driver-check":
            steps = (
                APT_UPDATE,
                ["/usr/bin/apt-cache", "policy", *MAINTENANCE_PACKAGES["amd"]],
            )
        elif profile in MAINTENANCE_SERVICES:
            steps = MAINTENANCE_SERVICES[profile]
        else:
            steps = (
                APT_UPDATE,
                install + MAINTENANCE_PACKAGES[profile],
            )
        if profile == "time":
            steps += (["/usr/bin/systemctl", "enable", "--now", "systemd-timesyncd.service"],
                      ["/usr/bin/timedatectl", "status"])
        code = 0
        with tempfile.TemporaryFile() as output:
            for args in steps:
                if (profile == "diagnostics" and args[0] == "/usr/bin/nvidia-smi"
                        and not pathlib.Path(args[0]).exists()):
                    output.write(b"nvidia-smi: not installed\n")
                    continue
                output.write(("$ " + " ".join(args) + "\n").encode())
                output.flush()
                try:
                    process = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=output,
                                             stderr=subprocess.STDOUT, check=False,
                                             env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin",
                                                  "DEBIAN_FRONTEND": "noninteractive", "LC_ALL": "C.UTF-8",
                                                  "NEEDRESTART_MODE": "l"})
                    step_code = process.returncode
                except OSError as error:
                    output.write((str(error) + "\n").encode())
                    output.flush()
                    step_code = 127
                if step_code:
                    code = step_code
                    if profile != "diagnostics":
                        break
            size = output.seek(0, os.SEEK_END)
            output.seek(max(0, size - 16000))
            body = output.read().decode(errors="replace")
        token_path = pathlib.Path("/etc/rigdisk/token")
        token = token_path.read_text().strip() if token_path.is_file() else ""
        body = redact_output(body, token)
        if size > 16000:
            body = "[Показан конец вывода]\n" + body
        maintenance_result(path, "done" if code == 0 else "failed", body, code)


def publish_maintenance(disk, rig):
    directory = STATE / "maintenance"
    for path in directory.glob("*.json"):
        result = json.loads(path.read_text())
        if result["status"] in ("queued", "running"):
            unit = f"rigdisk-maintenance@{path.stem}.service"
            state = subprocess.run(["systemctl", "show", "-p", "ActiveState", "-p", "Job", unit],
                                   capture_output=True, text=True, timeout=10, check=False)
            properties = dict(line.split("=", 1) for line in state.stdout.splitlines() if "=" in line)
            if (state.returncode == 0 and properties.get("Job", "") in ("", "0")
                    and properties.get("ActiveState") in ("inactive", "failed")):
                # Re-read after checking the unit, which may have just saved the final result.
                result = json.loads(path.read_text())
                if result["status"] in ("queued", "running"):
                    maintenance_result(path, "uncertain", "Команда прервалась. Проверьте состояние рига.")
                    result = json.loads(path.read_text())
        if result["status"] == "reboot-required":
            result = check_nvidia_after_reboot(path, result)
        if result.get("published") != result["status"]:
            disk.write(f"{rig}/maintenance-results/{path.name}",
                       {key: value for key, value in result.items() if key not in ("sheet", "driver", "boot_id", "log_request")})
            # Preserve worker updates that arrived during the upload.
            if result["status"] not in ("queued", "running"):
                result["published"] = result["status"]
                atomic(path, json.dumps(result))
        if result.get("published") and result["status"] != "reboot-required" and result["at"] < time.time() - 86400:
            try:
                disk.delete(f"{rig}/maintenance-results/{path.name}")
            except urllib.error.HTTPError as error:
                if error.code != 404:
                    raise
            path.unlink()


def queue_maintenance(path, profile, **details):
    path.parent.mkdir(mode=0o700, exist_ok=True)
    if path.exists():
        return
    receipt = {"id": path.stem, "profile": profile, "status": "queued", "at": int(time.time())}
    receipt.update(details)
    atomic(path, json.dumps(receipt))
    try:
        launch = subprocess.run(["systemctl", "start", "--no-block",
                                 f"rigdisk-maintenance@{path.stem}.service"],
                                timeout=10, check=False, capture_output=True)
        if launch.returncode:
            maintenance_result(path, "failed", "Не удалось запустить службу обслуживания.")
    except (OSError, subprocess.TimeoutExpired):
        # The request may already have reached systemd. The next poll checks the unit.
        pass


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
            or (action not in ACTIONS and action not in ("flight-sheet", "gpu-power-limit", "gpu-clock", "maintenance", "watchdog-config", "autofan-config")) or type(expires) is not int
            or not time.time() < expires <= time.time() + 300):
        disk.delete(path)
        return
    if action == "maintenance":
        payload = data.get("payload")
        profile = payload.get("profile") if isinstance(payload, dict) else None
        if MAINTENANCE_UNIT.is_file() and isinstance(profile, str):
            rig = f"{ROOT}/rigs/{rig_id}"
            if profile == "poweroff" or (profile.startswith("disk:") and disk_commands().get(profile[5:]) == POWEROFF):
                publish_poweroff(disk, rig, name, expires)
                disk.delete(path)
                return
            if profile == "nvidia-runfile":
                queue_maintenance(STATE / "maintenance" / name, profile, driver=nvidia_runfile_request(payload))
                disk.delete(path)
                return
            if profile == "miner-log":
                queue_maintenance(STATE / "maintenance" / name, profile, log_request=miner_log_request(payload))
                disk.delete(path)
                return
            if profile == "add-command":
                receipt = STATE / "maintenance" / name
                receipt.parent.mkdir(mode=0o700, exist_ok=True)
                if not receipt.exists():
                    success = add_disk_alias(payload)
                    atomic(receipt, json.dumps(
                        {"id": name[:-5], "status": "done" if success else "failed",
                         "at": int(time.time()), "output": "Команда добавлена."
                         if success else "Имя занято или действие недоступно."}))
                disk.delete(path)
                return
        if MAINTENANCE_UNIT.is_file() and isinstance(profile, str) and (
                profile in ("diagnostics", "amd-driver-check") or profile in MAINTENANCE_PACKAGES
                or profile in MAINTENANCE_SERVICES
                or AGENT_UPDATE_PROFILE.fullmatch(profile)
                or (profile.startswith("disk:") and DISK_COMMAND_NAME.fullmatch(profile[5:]))):
            queue_maintenance(STATE / "maintenance" / name, profile)
        disk.delete(path)
        return
    receipt = STATE / name
    details = []
    if receipt.exists():
        status, _, detail = receipt.read_text().partition("\n")
        if detail:
            details.append(detail)
    else:
        atomic(receipt, "uncertain")
        try:
            if action == "flight-sheet":
                status = "accepted" if apply_flight_sheet(data.get("sheet")) else "failed"
            elif action == "gpu-power-limit":
                status = "accepted" if set_gpu_power_limit(data.get("payload")) else "failed"
            elif action == "autofan-config":
                payload = data.get("payload")
                if isinstance(payload, dict):
                    try:
                        profile = fan_config(payload)
                    except ValueError:
                        status = "failed"
                    else:
                        atomic(STATE / "autofan.conf", json.dumps(profile))
                        status = "accepted"
                else:
                    status = "failed"
            elif action == "watchdog-config":
                status = "accepted" if save_watchdog(data.get("payload")) else "failed"
            elif action == "gpu-clock":
                status = "accepted" if set_gpu_clock(data.get("payload"), details) else "failed"
            else:
                result = subprocess.run(ACTIONS[action], timeout=45, check=False)
                status = "accepted" if result.returncode == 0 else "failed"
        except (OSError, subprocess.TimeoutExpired):
            status = "uncertain"
        atomic(receipt, "\n".join([status, *details]))
    result = {"id": name[:-5], "action": action, "status": status, "at": int(time.time())}
    if details:
        result["detail"] = details[0]
    disk.write(f"{ROOT}/rigs/{rig_id}/result.json", result)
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
    agent_digest = hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest()
    ready = False
    delay = 15
    external_ip = None
    next_ip_check = 0
    boot_id = linux_boot_id()
    inventory_published = False
    threading.Thread(target=run_watchdog, name="watchdog", daemon=True).start()
    threading.Thread(target=run_autofan, name="autofan", daemon=True).start()
    while True:
        try:
            if not ready:
                for folder in (ROOT, ROOT + "/rigs", rig, inbox, rig + "/maintenance-results"):
                    disk.mkdir(folder)
                ready = True
            publish_maintenance(disk, rig)
            gpu, gpu_ids = gpu_status()
            miner = miner_status()
            flight_sheet = active_flight_sheet()
            stats, history = miner_telemetry(flight_sheet, miner == "active", int(time.time()))
            if time.monotonic() >= next_ip_check:
                external_ip = public_ipv4()
                next_ip_check = time.monotonic() + (300 if external_ip else 60)
            if boot_id and not inventory_published:
                publish_system_inventory(disk, rig, boot_id)
                inventory_published = True
            system = system_status()
            system["public_ipv4"] = external_ip
            disk.write(rig + "/status.json", {
                "id": rig_id, "name": socket.gethostname(), "seen": int(time.time()),
                "uptime": uptime(), "miner": miner, "gpu": gpu, "gpu_ids": gpu_ids,
                "miner_stats": stats, "hashrate_history": history,
                "journal": service_journal(token),
                "system": system, "system_boot_id": boot_id,
                "flight_sheet_supported": True, "flight_sheet": flight_sheet,
                "maintenance_supported": MAINTENANCE_UNIT.is_file(),
                "poweroff_supported": MAINTENANCE_UNIT.is_file(),
                "extended_flight_sheet_supported": True,
                "ssh_service_supported": MAINTENANCE_UNIT.is_file(),
                "nvidia_runfile_supported": MAINTENANCE_UNIT.is_file(),
                "nvidia_runfile_auto_checksum": MAINTENANCE_UNIT.is_file(),
                "watchdog": watchdog_config(),
                "watchdog_extended": True,
                "autofan": protection_config("autofan.conf"),
                "autofan_status": protection_config("autofan-status"),
                "miner_log_supported": MAINTENANCE_UNIT.is_file(),
                "amd_driver_check_supported": MAINTENANCE_UNIT.is_file(),
                "disk_commands": sorted(disk_commands()) if MAINTENANCE_UNIT.is_file() else [],
                "disk_command_targets": sorted(set(local_disk_commands()) | {"poweroff"})
                if MAINTENANCE_UNIT.is_file() else [],
                "agent_digest": agent_digest,
                "agent_github_update_supported": MAINTENANCE_UNIT.is_file(),
                "gpu_power_limits": gpu_power_limits(), "gpu_clocks": gpu_clocks(),
            })
            heartbeat = STATE / "agent-heartbeat"
            if not heartbeat.exists() or heartbeat.read_text() != agent_digest:
                atomic(heartbeat, agent_digest)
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
        except (OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
            ready = False
            code = getattr(error, "code", "")
            print(f"Disk exchange failed: {type(error).__name__} {code}", flush=True)
            delay = min(delay * 2, 180)
        time.sleep(delay)


if __name__ == "__main__":
    os.umask(0o077)
    if len(sys.argv) == 3 and sys.argv[1] == "--maintenance":
        run_maintenance(sys.argv[2])
    else:
        main()

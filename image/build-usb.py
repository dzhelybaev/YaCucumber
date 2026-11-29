#!/usr/bin/env python3
"""Build the YaCucumber raw USB image inside a disposable Debian QEMU guest."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import time
import urllib.request
import uuid


PROJECT = Path(__file__).resolve().parent.parent
GIB = 1024**3
BIOS_PARTITION = uuid.UUID("21686148-6449-6e6f-744e-656564454649").bytes_le
EFI_PARTITION = uuid.UUID("c12a7328-f81f-11d2-ba4b-00a0c93ec93b").bytes_le

GUEST_SCRIPT = """#!/bin/bash
set -euo pipefail
mkdir -p /mnt/host /mnt/work
mount -t 9p -o trans=virtio,version=9p2000.L yac-build /mnt/host
trap 'status=$?; if ((status != 0)); then echo "$status" > /mnt/host/failed; sync; fi' EXIT

mkfs.ext4 -q /dev/vdb
mount /dev/vdb /mnt/work
cp -a /mnt/host/project /mnt/work/project
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends debootstrap parted dosfstools e2fsprogs util-linux curl ca-certificates
cd /mnt/work/project
YACUCUMBER_SIZE_GIB=IMAGE_GIB NVIDIA_PROFILE=PROFILE bash image/build-usb.sh /mnt/work/yacucumber.img
echo "[87% этапов] Копирование образа из гостевой Debian"
cp --sparse=always /mnt/work/yacucumber.img /mnt/host/yacucumber.img
sync
touch /mnt/host/complete
sync
"""


def run(*args):
    subprocess.run(args, check=True)


def qemu_cpu_seconds(pid):
    try:
        fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")
    except (OSError, ValueError, IndexError):
        return None


def run_qemu(*args):
    started = time.monotonic()
    with subprocess.Popen(args) as guest:
        previous_cpu = qemu_cpu_seconds(guest.pid)
        try:
            while True:
                try:
                    status = guest.wait(timeout=30)
                    break
                except subprocess.TimeoutExpired:
                    minutes, seconds = divmod(int(time.monotonic() - started), 60)
                    cpu = qemu_cpu_seconds(guest.pid)
                    activity = ""
                    if cpu is not None and previous_cpu is not None:
                        activity = f", CPU за интервал: {cpu - previous_cpu:.1f} с"
                    print(f"[QEMU] Запущен {minutes:02d}:{seconds:02d}{activity}", flush=True)
                    previous_cpu = cpu
        except KeyboardInterrupt:
            guest.kill()
            guest.wait()
            raise
    if status:
        raise subprocess.CalledProcessError(status, args)


def cloud_image(source, expected_hash, work):
    if source.startswith("https://"):
        if expected_hash is None:
            raise ValueError("Для загрузки укажите --sha512 из проверенного SHA512SUMS Debian.")
        image = work / "base.qcow2"
        with urllib.request.urlopen(source, timeout=60) as response:
            if not response.geturl().startswith("https://"):
                raise ValueError("Загрузка образа должна оставаться на HTTPS.")
            with image.open("xb") as target:
                shutil.copyfileobj(response, target)
    else:
        image = Path(source).resolve(strict=True)
    if expected_hash:
        with image.open("rb") as stream:
            actual = hashlib.file_digest(stream, "sha512").hexdigest()
        if actual != expected_hash.lower():
            raise ValueError("Контрольная сумма SHA-512 образа Debian не совпала.")
    return image


def make_seed(work, profile, size_gib):
    script = GUEST_SCRIPT.replace("NVIDIA_PROFILE=PROFILE", f"NVIDIA_PROFILE={profile}")
    script = script.replace("YACUCUMBER_SIZE_GIB=IMAGE_GIB", f"YACUCUMBER_SIZE_GIB={size_gib}")
    user_data = (
        "#cloud-config\n"
        "ssh_pwauth: false\n"
        "disable_root: true\n"
        "write_files:\n"
        "  - path: /usr/local/sbin/build-yacucumber\n"
        "    permissions: '0700'\n"
        "    content: |\n"
        + "".join(f"      {line}\n" for line in script.splitlines())
        + "runcmd:\n  - [/usr/local/sbin/build-yacucumber]\n"
        "power_state:\n  mode: poweroff\n  timeout: 30\n"
    )
    (work / "user-data").write_text(user_data, encoding="utf-8")
    (work / "meta-data").write_text(
        "instance-id: yacucumber-build\nlocal-hostname: yacucumber-build\n", encoding="utf-8"
    )
    seed = work / "seed.iso"
    run("xorriso", "-as", "mkisofs", "-quiet", "-output", str(seed), "-volid", "cidata",
        "-joliet", "-rock", str(work / "user-data"), str(work / "meta-data"))
    return seed


def check_image(path, size_gib):
    if path.stat().st_size != size_gib * GIB:
        raise ValueError("Неверный размер собранного образа.")
    with path.open("rb") as stream:
        mbr = stream.read(512)
        gpt = stream.read(512)
        if mbr[510:] != b"\x55\xaa" or not any(mbr[:440]) or gpt[:8] != b"EFI PART":
            raise ValueError("В образе отсутствует загрузочный MBR или GPT.")
        lba, count, entry_size = struct.unpack_from("<QII", gpt, 72)
        if lba < 2 or not 1 <= count <= 1024 or not 128 <= entry_size <= 4096:
            raise ValueError("Повреждена таблица GPT.")
        stream.seek(lba * 512)
        types = {stream.read(entry_size)[:16] for _ in range(count)}
        if not {BIOS_PARTITION, EFI_PARTITION} <= types:
            raise ValueError("В GPT отсутствует раздел BIOS GRUB или EFI.")


def build(args):
    for command in ("qemu-system-x86_64", "qemu-img", "xorriso"):
        if not shutil.which(command):
            raise ValueError(f"Не найдена команда {command}.")
    output = args.output.resolve()
    if output.exists():
        raise FileExistsError(output)
    with tempfile.TemporaryDirectory(prefix=".yac-qemu-", dir=output.parent) as temp:
        work = Path(temp)
        share = work / "share"
        project = share / "project"
        (project / "agent").mkdir(parents=True)
        shutil.copy2(PROJECT / "agent/rigdisk.py", project / "agent/rigdisk.py")
        shutil.copytree(PROJECT / "image", project / "image")
        base = cloud_image(args.debian, args.sha512, work)
        if any("," in str(path) for path in (work, base)):
            raise ValueError("Пути для QEMU не должны содержать запятую.")
        guest = work / "guest.qcow2"
        scratch = work / "scratch.qcow2"
        run("qemu-img", "create", "-f", "qcow2", "-F", "qcow2", "-b", str(base), str(guest), "12G")
        run("qemu-img", "create", "-f", "qcow2", str(scratch), f"{args.size_gib + 4}G")
        seed = make_seed(work, args.nvidia_profile, args.size_gib)
        run_qemu(
            "qemu-system-x86_64", "-machine", f"accel={args.accel}", "-m", "3072", "-smp", str(args.cpus),
            "-display", "none", "-serial", "stdio", "-monitor", "none", "-no-reboot",
            "-drive", f"file={guest},if=virtio,format=qcow2",
            "-drive", f"file={scratch},if=virtio,format=qcow2",
            "-drive", f"file={seed},media=cdrom,format=raw,readonly=on",
            "-nic", "user,model=virtio-net-pci",
            "-virtfs", f"local,path={share},mount_tag=yac-build,security_model=mapped-xattr",
        )
        if not (share / "complete").is_file() or (share / "failed").exists():
            raise ValueError("Гостевая сборка не завершилась. Причина указана в выводе QEMU.")
        result = share / "yacucumber.img"
        check_image(result, args.size_gib)
        os.link(result, output)
    print(f"[100% этапов] Образ сохранён в {output}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--debian", required=True, help="Debian 13 generic amd64 QCOW2: путь или HTTPS URL")
    parser.add_argument("--sha512", help="Проверенная SHA-512 исходного QCOW2")
    parser.add_argument("--size-gib", type=int, choices=range(6, 17), default=8)
    parser.add_argument("--cpus", type=int, default=6, help="Число виртуальных ядер QEMU (по умолчанию 6)")
    parser.add_argument("--accel", choices=("tcg", "kvm"), default="tcg")
    parser.add_argument("--nvidia-profile", choices=("open", "legacy", "none"), default="open")
    args = parser.parse_args()
    if args.cpus < 1:
        parser.error("--cpus должен быть положительным числом.")
    try:
        build(args)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Сборка прервана. {error}\n")


if __name__ == "__main__":
    main()

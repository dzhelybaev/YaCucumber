#!/bin/bash
set -euo pipefail

if ((EUID != 0 || $# != 1)); then
    echo "Usage: sudo $0 output.img" >&2
    exit 2
fi
if [[ $(uname -m) != x86_64 ]]; then
    echo 'Use an x86-64 Linux host.' >&2
    exit 2
fi
size=${YACUCUMBER_SIZE_GIB:-8}
if [[ ! $size =~ ^([6-9]|1[0-6])$ ]]; then
    echo 'YACUCUMBER_SIZE_GIB must be an integer from 6 to 16.' >&2
    exit 2
fi
profile=${NVIDIA_PROFILE:-open}
case "$profile" in
    open|legacy|none) ;;
    *) echo 'NVIDIA_PROFILE must be open, legacy or none.' >&2; exit 2 ;;
esac

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
output=$(realpath -m -- "$1")
[[ ! -e $output && -d $(dirname -- "$output") ]]
for command in debootstrap parted losetup mkfs.vfat mkfs.ext4 blkid curl mountpoint; do
    command -v "$command" >/dev/null || { echo "Missing command: $command" >&2; exit 1; }
done
work=$(mktemp -d "$(dirname -- "$output")/.yacucumber.XXXXXX")
root=$work/root
loop=
cleanup() {
    if mountpoint -q "$root" && ! umount -R "$root"; then
        echo "Could not unmount $root. Temporary files kept." >&2
        return
    fi
    if [[ -n $loop ]]; then losetup -d "$loop"; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
echo "[0% этапов] Разметка USB-образа"
mkdir "$root"
truncate -s "${size}G" "$work/disk.img"
parted --script "$work/disk.img" \
    mklabel gpt \
    mkpart YACONFIG fat32 1MiB 65MiB set 1 msftdata on \
    mkpart bios-grub 65MiB 67MiB set 2 bios_grub on \
    mkpart EFI fat32 67MiB 323MiB set 3 esp on \
    mkpart YaCucumber ext4 323MiB 100%
loop=$(losetup --find --show --partscan "$work/disk.img")
for partition in 1 3 4; do
    for attempt in {1..20}; do
        [[ -b ${loop}p$partition ]] && break
        sleep 0.25
    done
    [[ -b ${loop}p$partition ]]
done
mkfs.vfat -F 32 -n YACONFIG "${loop}p1"
mkfs.vfat -F 32 -n YAEFI "${loop}p3"
mkfs.ext4 -q -L YAROOT "${loop}p4"
mount "${loop}p4" "$root"
bootstrap_debian() {
    local attempt log="$work/bootstrap.log"
    for attempt in 1 2 3; do
        if LC_ALL=C debootstrap --arch=amd64 --variant=minbase \
            --components=main,contrib,non-free,non-free-firmware \
            trixie "$root" https://deb.debian.org/debian 2>&1 | tee "$log"; then
            return 0
        fi
        if (( attempt == 3 )) || ! grep -q "^E: Couldn't download" "$log"; then
            return 1
        fi
        echo "Debian package download failed (attempt $attempt/3). Retrying in 10 seconds." >&2
        sleep 10
    done
}
echo "[12% этапов] Установка базовой Debian"
bootstrap_debian

mkdir -p "$root"/{boot/efi,run/yaconfig,usr/local/lib/rigdisk,usr/local/sbin,etc/systemd/system}
mount "${loop}p3" "$root/boot/efi"
mount "${loop}p1" "$root/run/yaconfig"
: > "$root/run/yaconfig/token.txt"
umount "$root/run/yaconfig"
for directory in dev proc sys; do
    mount --rbind "/$directory" "$root/$directory"
    mount --make-rslave "$root/$directory"
done
cat > "$root/etc/fstab" <<FSTAB
UUID=$(blkid -s UUID -o value "${loop}p4") / ext4 defaults 0 1
UUID=$(blkid -s UUID -o value "${loop}p3") /boot/efi vfat umask=0077 0 2
UUID=$(blkid -s UUID -o value "${loop}p1") /run/yaconfig vfat ro,nofail,umask=0077,x-systemd.device-timeout=5s 0 0
FSTAB
printf 'yacucumber\n' > "$root/etc/hostname"
printf '127.0.0.1 localhost\n127.0.1.1 yacucumber\n' > "$root/etc/hosts"
printf '#!/bin/sh\nexit 101\n' > "$root/usr/sbin/policy-rc.d"
chmod 0755 "$root/usr/sbin/policy-rc.d"
run() {
    chroot "$root" env DEBIAN_FRONTEND=noninteractive "$@"
}
cat >> "$root/etc/apt/sources.list" <<'SOURCES'
deb https://deb.debian.org/debian trixie-updates main contrib non-free non-free-firmware
deb https://security.debian.org/debian-security trixie-security main contrib non-free non-free-firmware
SOURCES
echo "[25% этапов] Установка ядра, пакетов и прошивок AMD"
run apt-get update
run apt-get install -y --no-install-recommends \
    linux-image-amd64 grub-pc-bin grub-efi-amd64-bin grub2-common initramfs-tools \
    ca-certificates python3 sudo systemd-sysv iproute2 network-manager wpasupplicant rfkill systemd-timesyncd \
    amd64-microcode intel-microcode firmware-amd-graphics firmware-intel-graphics \
    firmware-atheros firmware-ath9k-htc firmware-brcm80211 firmware-iwlwifi \
    firmware-libertas firmware-mediatek firmware-realtek firmware-zd1211 \
    libgl1-mesa-dri mesa-vulkan-drivers mesa-opencl-icd cloud-guest-utils

echo "[37% этапов] Подготовка драйвера NVIDIA (профиль $profile)"
if [[ $profile == open ]]; then
    version=610.43.03
    installer=NVIDIA-Linux-x86_64-$version.run
    checksum=45e2d4c134a23c35e50f253a4aa63e7e5e8d17e3d185d4a07c8a58e9612ed392
    run apt-get install -y --no-install-recommends linux-headers-amd64 libc6-dev gcc make binutils dkms libglvnd0
    # The image has a fresh kernel. Build for that kernel without loading modules on the host.
    kernels=("$root"/boot/vmlinuz-*)
    [[ ${#kernels[@]} == 1 && -f ${kernels[0]} ]]
    kernel=${kernels[0]##*/vmlinuz-}
    curl --fail --silent --show-error --proto '=https' --location \
        "https://download.nvidia.com/XFree86/Linux-x86_64/$version/$installer" \
        -o "$root/tmp/$installer"
    if ! printf '%s  %s\n' "$checksum" "$root/tmp/$installer" | sha256sum --check --status; then
        echo "NVIDIA $version installer checksum mismatch." >&2
        exit 1
    fi
    echo "[50% этапов] Установка NVIDIA и сборка модуля ядра"
    run setpriv --bounding-set=-sys_module /bin/sh "/tmp/$installer" --silent \
        --kernel-name="$kernel" --kernel-module-type=open --dkms --skip-module-load \
        --no-x-check --no-nouveau-check --no-install-compat32-libs
    rm "$root/tmp/$installer"
    mkdir -p "$root/etc/modprobe.d"
    printf 'blacklist nouveau\noptions nouveau modeset=0\n' > "$root/etc/modprobe.d/yacucumber-nvidia.conf"
    run depmod "$kernel"
    [[ $(run modinfo -k "$kernel" -F version nvidia) == "$version" ]]
    [[ -x $root/usr/bin/nvidia-smi ]]
elif [[ $profile == legacy ]]; then
    curl --fail --silent --show-error --location \
        https://developer.download.nvidia.com/compute/cuda/repos/debian13/x86_64/cuda-keyring_1.1-1_all.deb \
        -o "$root/tmp/cuda-keyring.deb"
    run dpkg -i /tmp/cuda-keyring.deb
    rm "$root/tmp/cuda-keyring.deb"
    run apt-get update
    # Install the pin before asking APT to resolve the driver metapackage.
    run apt-get install -y --no-install-recommends nvidia-driver-pinning-580
    echo "[50% этапов] Установка NVIDIA и сборка модуля ядра"
    run apt-get install -y --no-install-recommends linux-headers-amd64 cuda-drivers
    kernels=("$root"/lib/modules/*/modules.dep)
    for modules in "${kernels[@]}"; do
        kernel=$(basename -- "$(dirname -- "$modules")")
        run modinfo -k "$kernel" nvidia >/dev/null
    done
    [[ -x $root/usr/bin/nvidia-smi ]]
fi

echo "[62% этапов] Настройка YaCucumber"
install -m 0644 "$here/../agent/rigdisk.py" "$root/usr/local/lib/rigdisk/rigdisk.py"
install -m 0755 "$here"/{rigdisk-configure,usb-first-boot.sh,usb-grow-root.sh} "$root/usr/local/sbin/"
install -m 0755 "$here/provision-token.sh" "$root/usr/local/lib/rigdisk/provision-token.sh"
install -m 0644 "$here"/{rigdisk.service,rigdisk-maintenance@.service,yacucumber-token.service,yacucumber-setup.service,yacucumber-grow-root.service} "$root/etc/systemd/system/"
run useradd --create-home --groups sudo --shell /bin/bash rig
run systemctl enable NetworkManager.service systemd-timesyncd.service rigdisk.service \
    yacucumber-token.service yacucumber-setup.service yacucumber-grow-root.service
printf '\nGRUB_DISABLE_OS_PROBER=true\n' >> "$root/etc/default/grub"
echo "[75% этапов] Подготовка initramfs и загрузчиков BIOS/UEFI"
run update-initramfs -u -k all
run grub-install --target=i386-pc "$loop"
run grub-install --target=x86_64-efi --efi-directory=/boot/efi --removable --no-nvram
run update-grub
run apt-get clean
rm "$root/usr/sbin/policy-rc.d"
: > "$root/etc/machine-id"
if [[ -d $root/var/lib/dbus ]]; then
    ln -sfn /etc/machine-id "$root/var/lib/dbus/machine-id"
fi
umount -R "$root"
losetup -d "$loop"
loop=
ln -- "$work/disk.img" "$output"
echo "USB image saved to $output"

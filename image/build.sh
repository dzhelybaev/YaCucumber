#!/bin/bash
set -euo pipefail
if [[ $# != 2 ]]; then
    echo 'Usage: build.sh verified-debian-netinst.iso yacucumber-amd64.iso' >&2
    exit 2
fi
[[ -f $1 && ! -e $2 ]]
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
temp=$(mktemp -d)
trap 'rm -rf -- "$temp"' EXIT
mkdir -p "$temp/isolinux" "$temp/boot/grub" "$temp/rigdisk"
xorriso -osirrox on -indev "$1" \
    -extract /isolinux/txt.cfg "$temp/isolinux/txt.cfg" \
    -extract /boot/grub/grub.cfg "$temp/boot/grub/grub.cfg" \
    -extract /md5sum.txt "$temp/md5sum.txt"
chmod u+w "$temp/isolinux/txt.cfg" "$temp/boot/grub/grub.cfg" "$temp/md5sum.txt"
option=preseed/file=/cdrom/rigdisk/preseed.cfg
sed -i "/^[[:space:]]*append /s@ --- quiet@ $option --- quiet@" "$temp/isolinux/txt.cfg"
sed -i "/^[[:space:]]*linux .*vga=788 --- quiet/s@ --- quiet@ $option --- quiet@" "$temp/boot/grub/grub.cfg"
grep -qF "$option" "$temp/isolinux/txt.cfg"
grep -qF "$option" "$temp/boot/grub/grub.cfg"
cp "$here"/{preseed.cfg,rigdisk.service,rigdisk-configure,install-agent.sh} "$temp/rigdisk/"
cp "$here/../agent/rigdisk.py" "$temp/rigdisk/"
(
    cd "$temp"
    sed -i '\|  \(\./\)\?isolinux/txt\.cfg$|d; \|  \(\./\)\?boot/grub/grub\.cfg$|d' md5sum.txt
    md5sum ./isolinux/txt.cfg ./boot/grub/grub.cfg ./rigdisk/* >> md5sum.txt
)
xorriso -indev "$1" -outdev "$2" \
    -map "$temp/isolinux/txt.cfg" /isolinux/txt.cfg \
    -map "$temp/boot/grub/grub.cfg" /boot/grub/grub.cfg \
    -map "$temp/md5sum.txt" /md5sum.txt \
    -map "$temp/rigdisk" /rigdisk \
    -boot_image any replay -volid YACUCUMBER_0_1_AMD64

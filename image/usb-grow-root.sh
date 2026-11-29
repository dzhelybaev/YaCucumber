#!/bin/bash
set -euo pipefail
export LC_ALL=C

root=$(findmnt -n -o SOURCE /)
[[ -b $root && $(findmnt -n -o FSTYPE /) == ext4 ]]
[[ $(blkid -s LABEL -o value "$root") == YAROOT ]]
parent=$(lsblk -dn -o PKNAME "$root")
number=$(lsblk -dn -o PARTN "$root")
[[ -n $parent && $number == 4 ]]
disk=/dev/$parent
[[ $(lsblk -dn -o PTTYPE "$disk") == gpt ]]

status=0
message=$(growpart "$disk" "$number" 2>&1) || status=$?
printf '%s\n' "$message"
if (( status != 0 )); then
    [[ $status == 1 && $message == NOCHANGE:* ]]
fi

# Refresh the running kernel's view if an earlier boot wrote the GPT but
# stopped before updating the partition device.
sectors=$(partx --show --raw --noheadings --nr "$number" --output SECTORS "$disk")
[[ $sectors =~ ^[0-9]+$ ]]
if [[ $(blockdev --getsz "$root") != "$sectors" ]]; then
    partx --update --nr "$number" "$disk"
    [[ $(blockdev --getsz "$root") == "$sectors" ]]
fi

resize2fs "$root"
install -d -m 0700 /var/lib/yacucumber
touch /var/lib/yacucumber/root-grown

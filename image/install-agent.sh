#!/bin/sh
set -eu
mkdir -p /target/usr/local/lib/rigdisk /target/usr/local/sbin /target/etc/systemd/system
cp /cdrom/rigdisk/rigdisk.py /target/usr/local/lib/rigdisk/
cp /cdrom/rigdisk/rigdisk.service /target/etc/systemd/system/
cp /cdrom/rigdisk/rigdisk-maintenance@.service /target/etc/systemd/system/
cp /cdrom/rigdisk/rigdisk-configure /target/usr/local/sbin/
chmod 0755 /target/usr/local/sbin/rigdisk-configure
/bin/sh /cdrom/rigdisk/provision-token.sh /cdrom/token.txt /target/etc/rigdisk
in-target systemctl enable rigdisk.service

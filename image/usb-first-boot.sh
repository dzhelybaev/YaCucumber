#!/bin/sh
set -eu
echo 'YaCucumber: set the local password for user rig.'
until passwd rig; do
    echo 'Password was not saved. Try again.'
done
install -d -m 0700 /var/lib/yacucumber
touch /var/lib/yacucumber/account-ready

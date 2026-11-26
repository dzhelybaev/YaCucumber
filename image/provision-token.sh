#!/bin/sh
set -eu

source_file=$1
config_dir=$2
if [ ! -f "$source_file" ] || [ -L "$source_file" ]; then
    exit 0
fi

# Accept a single OAuth token pasted from Windows Notepad (UTF-8, LF or CRLF).
LC_ALL=C
export LC_ALL
bom=$(printf '\357\273\277')
cr=$(printf '\r')
token=$(dd if="$source_file" bs=4097 count=1 2>/dev/null)
token=${token#"$bom"}
token=${token%"$cr"}
[ -n "$token" ] || exit 0
case "$token" in
    *[!A-Za-z0-9._~-]*)
        echo 'YaCucumber: invalid token.txt. Configure the token after installation.' >&2
        exit 0
        ;;
esac
if [ "${#token}" -gt 4096 ] || [ "$(wc -c < "$source_file")" -gt 4096 ]; then
    echo 'YaCucumber: token.txt is too large. Configure the token after installation.' >&2
    exit 0
fi

umask 077
mkdir -p "$config_dir"
chmod 0700 "$config_dir"
temp=$(mktemp "$config_dir/.token.XXXXXX")
trap 'rm -f "$temp"' EXIT
printf '%s\n' "$token" > "$temp"
mv -f "$temp" "$config_dir/token"

#!/usr/bin/env bash
# Compresses the Telegram bot's banners and welcome animation (issue #160).
#
#   scripts/telegram/compress-banners.sh <source dir> [output dir]
#
# Source files (any of them may be missing; the bot then shows that screen as text):
#   welcome.gif (or .mp4/.mov), menu.png, connect.png, pay.png, invite.png, settings.png, help.png
#   (.png, .jpg or .jpeg; the design is 2172x724).
# Output (default server/src/main/resources/telegram/banners):
#   welcome.mp4  H.264 without sound, sent as an animation, at most 300 KB
#   <name>.jpg   1280x427, JPEG quality 85, at most 150 KB
#
# Needs ffmpeg and ImageMagick (convert or magick). The bot uploads each file to Telegram once and
# then sends it by file_id; a changed file is uploaded again automatically (the key is a hash of it).
set -euo pipefail

src="${1:?usage: $0 <source dir> [output dir]}"
out="${2:-$(cd "$(dirname "$0")/../.." && pwd)/server/src/main/resources/telegram/banners}"
mkdir -p "$out"

im=$(command -v magick || command -v convert || true)
[ -n "$im" ] || { echo "ImageMagick (magick or convert) is needed" >&2; exit 1; }
command -v ffmpeg >/dev/null || { echo "ffmpeg is needed" >&2; exit 1; }

first() { for f in "$@"; do [ -f "$f" ] && { echo "$f"; return 0; }; done; return 0; }
fail=0
check() { # file limit
    local size; size=$(wc -c < "$1")
    printf '%-14s %7d bytes\n' "$(basename "$1")" "$size"
    if [ "$size" -gt "$2" ]; then echo "  too big: the limit is $2 bytes" >&2; fail=1; fi
}

for name in menu connect pay invite settings help; do
    f=$(first "$src/$name.png" "$src/$name.jpg" "$src/$name.jpeg")
    [ -n "$f" ] || { echo "$name: no source, skipped (the screen stays text)"; continue; }
    # Fill 1280x427 (the design's 3:1), centre crop, no metadata, progressive.
    "$im" "$f" -resize 1280x427^ -gravity center -extent 1280x427 -strip -sampling-factor 4:2:0 -interlace JPEG -quality 85 "$out/$name.jpg"
    check "$out/$name.jpg" 150000
done

w=$(first "$src/welcome.gif" "$src/welcome.mp4" "$src/welcome.mov")
if [ -n "$w" ]; then
    # Even sizes for H.264, yuv420p and baseline for every Telegram client, moov first for instant start.
    ffmpeg -loglevel error -y -i "$w" -an -c:v libx264 -preset veryslow -crf 28 -pix_fmt yuv420p -profile:v baseline \
        -vf "scale=trunc(iw/2)*2:trunc(ih/2)*2" -movflags +faststart "$out/welcome.mp4"
    check "$out/welcome.mp4" 300000
else
    echo "welcome: no source, skipped (the welcome goes as text)"
fi

exit $fail

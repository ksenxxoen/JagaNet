# Telegram bot banners (issue #160)

The bot looks here for `welcome.mp4`, `menu.jpg`, `connect.jpg`, `pay.jpg`, `invite.jpg`,
`settings.jpg` and `help.jpg`. Any file that is missing makes that screen plain text.

Make them from the design's sources with `scripts/telegram/compress-banners.sh <sources dir>`:
JPEG 1280x427 up to 150 KB, MP4 H.264 without sound up to 300 KB (TelegramSpeedTest checks the sizes).
Details: docs/WEB-AND-TELEGRAM.md, "Banners and the welcome animation".

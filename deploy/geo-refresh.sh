#!/bin/sh
# Refresh geoip.dat and geosite.dat into GEO_FILES_DIR from GEO_FILES_SOURCE_URL.
# Each file is checked against its published .sha256sum, written to a temp file in
# the same directory, and renamed into place only after both checks pass. A failure
# leaves the previous files as they are.
#
# Optional: when GEO_HOME_CIDRS_URL is set, the text list is saved to
# GEO_HOME_CIDRS_FILE the same way (no checksum; an empty body is refused).
#
# GEO_FILES_DIR           directory to write (required)
# GEO_FILES_SOURCE_URL    base URL, with or without a trailing slash (required)
# GEO_HOME_CIDRS_URL      optional URL of a text list, one CIDR per line
# GEO_HOME_CIDRS_FILE     where that list is written (required if the URL is set)
set -eu

if [ -z "${GEO_FILES_DIR:-}" ] || [ -z "${GEO_FILES_SOURCE_URL:-}" ]; then
  echo "geo-refresh: GEO_FILES_DIR and GEO_FILES_SOURCE_URL are required" >&2
  exit 1
fi

base="${GEO_FILES_SOURCE_URL%/}/"
mkdir -p "$GEO_FILES_DIR"

# Prints the temp path on stdout after the file and its checksum agree.
stage() {
  name=$1
  tmp=$(mktemp "$GEO_FILES_DIR/.$name.XXXXXX")
  sum=$(mktemp "$GEO_FILES_DIR/.$name.sha.XXXXXX")
  if ! curl -fsSL --retry 3 --max-time 180 -o "$tmp" "${base}${name}"; then
    echo "geo-refresh: download failed: $name" >&2
    rm -f "$tmp" "$sum"
    return 1
  fi
  if ! curl -fsSL --retry 3 --max-time 60 -o "$sum" "${base}${name}.sha256sum"; then
    echo "geo-refresh: checksum download failed: $name" >&2
    rm -f "$tmp" "$sum"
    return 1
  fi
  hash=$(awk 'NF && $1 !~ /^#/ { print tolower($1); exit }' "$sum")
  got=$(sha256sum "$tmp" | awk '{ print $1 }')
  rm -f "$sum"
  ok=$(printf '%s' "$hash" | awk 'length($0) == 64 && $0 ~ /^[0-9a-f]+$/ { print "yes" }')
  if [ "$ok" != "yes" ]; then
    echo "geo-refresh: checksum missing: $name" >&2
    rm -f "$tmp"
    return 1
  fi
  if [ "$hash" != "$got" ]; then
    echo "geo-refresh: checksum mismatch: $name" >&2
    rm -f "$tmp"
    return 1
  fi
  chmod 644 "$tmp"
  printf '%s\n' "$tmp"
}

fail=0
ip_tmp=$(stage geoip.dat) || fail=1
site_tmp=$(stage geosite.dat) || fail=1

if [ "$fail" -eq 0 ]; then
  mv -f "$ip_tmp" "$GEO_FILES_DIR/geoip.dat"
  mv -f "$site_tmp" "$GEO_FILES_DIR/geosite.dat"
else
  [ -n "${ip_tmp:-}" ] && rm -f "$ip_tmp"
  [ -n "${site_tmp:-}" ] && rm -f "$site_tmp"
fi

if [ -n "${GEO_HOME_CIDRS_URL:-}" ]; then
  if [ -z "${GEO_HOME_CIDRS_FILE:-}" ]; then
    echo "geo-refresh: GEO_HOME_CIDRS_FILE is required when GEO_HOME_CIDRS_URL is set" >&2
    fail=1
  else
    parent=$(dirname "$GEO_HOME_CIDRS_FILE")
    mkdir -p "$parent"
    ctmp=$(mktemp "$parent/.cidrs.XXXXXX")
    if ! curl -fsSL --retry 3 --max-time 60 -o "$ctmp" "$GEO_HOME_CIDRS_URL"; then
      echo "geo-refresh: CIDR list download failed" >&2
      rm -f "$ctmp"
      fail=1
    elif ! grep -q '[^[:space:]]' "$ctmp"; then
      echo "geo-refresh: CIDR list is empty" >&2
      rm -f "$ctmp"
      fail=1
    else
      chmod 644 "$ctmp"
      mv -f "$ctmp" "$GEO_HOME_CIDRS_FILE"
    fi
  fi
fi

exit "$fail"

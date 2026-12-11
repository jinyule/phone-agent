#!/usr/bin/env bash
# Pairs this computer with the PhoneAgent ToolServer on a device over adb and forwards its port, so
# MCP clients on this computer reach it at http://127.0.0.1:<port>/mcp (docs/adr/2026-11-13-toolserver.md).
#
#   scripts/toolserver.sh [-s <serial>] [--package <package>] [--timeout <1..600 s>]
#                         [--rotate | --remove | --print-config]
#
#   (no option)     pair if the phone is not paired, forward the port, print the address and the token
#   --rotate        pair a new token: the old one stops working and the phone's server restarts
#   --remove        unpair the phone, remove the port forward and delete the token kept here
#   --print-config  print the address and the token again; changes nothing
#
# Without -s (or ANDROID_SERIAL), the one attached device is used; with several, the script refuses.
# The token is made here (32 random bytes, base64url without padding) and kept, readable only by
# you, in $PHONEAGENT_CONFIG_DIR (default: $XDG_CONFIG_HOME/phoneagent, else ~/.config/phoneagent),
# one per package and device serial. The phone gets and keeps only its SHA-256: other shell-uid
# processes on the phone can read every command line there, as processes here can read adb's, so
# the digest is the only thing in an adb argument. The ToolServer itself is turned on only by you,
# in the app; when it is off, the script opens the app's Computer page and stops.
#
# Exit status: 0 done; 1 failed or the phone needs you first (the reason is printed).
set -euo pipefail

usage() {
  sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'
}

die() {
  echo "toolserver: $*" >&2
  exit 1
}

serial="${ANDROID_SERIAL:-}"
package="dev.phoneagent"
timeout_s=30
mode=pair
while [ $# -gt 0 ]; do
  case "$1" in
    -s) serial="${2:?-s needs a serial}"; shift 2 ;;
    --package) package="${2:?--package needs a package}"; shift 2 ;;
    --timeout) timeout_s="${2:?--timeout needs seconds}"; shift 2 ;;
    --rotate | --remove | --print-config)
      [ "$mode" = pair ] || die "$1 cannot be combined with --$mode"
      mode="${1#--}"
      shift ;;
    -h | --help) usage; exit 0 ;;
    *) die "unknown argument '$1' (see --help)" ;;
  esac
done

# Every argument is checked here, before anything touches the device.
[[ "$package" =~ ^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$ ]] || die "invalid package name '$package'"
[[ "$timeout_s" =~ ^[0-9]{1,3}$ ]] && [ "$((10#$timeout_s))" -ge 1 ] && [ "$((10#$timeout_s))" -le 600 ] ||
  die "--timeout must be 1..600 seconds, was '$timeout_s'"
command -v adb > /dev/null 2>&1 || die "adb is not on PATH"

# Never guess among several devices: a bare `adb` would hit the wrong one or fail.
if [ -z "$serial" ]; then
  attached="$(adb devices | tr -d '\r' | awk -F '\t' 'NR > 1 && NF >= 2 && $1 != "" { print $1 }')"
  count="$(printf '%s' "$attached" | grep -c . || true)"
  [ "$count" -gt 0 ] || die "no device attached"
  [ "$count" -eq 1 ] || die "several devices attached ($(printf '%s' "$attached" | tr '\n' ' ')); pass -s <serial>"
  serial="$attached"
fi

adbs() { adb -s "$serial" "$@"; }

sha256() {
  if command -v sha256sum > /dev/null 2>&1; then sha256sum; else shasum -a 256; fi
}

authority="content://$package.toolserver"
config_dir="${PHONEAGENT_CONFIG_DIR:-${XDG_CONFIG_HOME:-$HOME/.config}/phoneagent}"
token_file="$config_dir/toolserver-$package-${serial//[^A-Za-z0-9._-]/_}.token"

# call <method> [<arg>]: the provider's answer, one line (`Result: Bundle[{key=value, ...}]`).
call() {
  adbs shell content call --uri "$authority" --method "$1" ${2:+--arg "$2"} | tr -d '\r'
}

# field <key> <answer>: the value of one key of a Bundle answer, empty when it has none.
field() {
  sed -n "s/.*[{ ]$1=\([^,}]*\).*/\1/p" <<< "$2" | head -n 1
}

# Reads the ToolServer's status into state, enabled, serving (its service runs, restarts included),
# paired and port.
status() {
  answer="$(call status || true)"
  state="$(field state "$answer")"
  enabled="$(field enabled "$answer")"
  serving="$(field serving "$answer")"
  paired="$(field paired "$answer")"
  port="$(field port "$answer")"
  [ -n "$state" ] || die "$package on $serial does not answer the ToolServer's status (is it installed and up to date?): $answer"
}

# Opens the app's Computer page, where the ToolServer is turned on and from where it is started.
open_page() {
  local out
  out="$(adbs shell am start -n "$package/dev.phoneagent.app.MainActivity" --es dev.phoneagent.extra.PAGE computer 2>&1 | tr -d '\r' || true)"
  [[ "$out" != *Error* ]] || die "could not open the app's Computer page: $out"
  opened=1
}

# Reads the token kept here into token, empty when there is none.
read_token() {
  token=""
  [ -f "$token_file" ] || return 0
  IFS= read -r token < "$token_file" || true
  [[ "$token" =~ ^[A-Za-z0-9_-]{43}$ ]] || die "the token kept in $token_file is malformed; run with --rotate"
}

# The address, the token and a client config on stdout; only shell builtins see the token.
print_config() {
  local url="http://127.0.0.1:$port/mcp"
  [ "$state" != paused ] || echo "toolserver: it is paused: the phone refuses calls until you let it continue there" >&2
  printf '%s\n' \
    "ToolServer of $package on $serial" \
    "URL:    $url" \
    "Token:  $token" \
    "Header: Authorization: Bearer $token" \
    "" \
    "A typical client config (the exact form is in your client's documentation):" \
    "{\"mcpServers\": {\"phoneagent\": {\"type\": \"http\", \"url\": \"$url\", \"headers\": {\"Authorization\": \"Bearer $token\"}}}}"
}

opened=""
status
case "$mode" in
  remove)
    result="$(field result "$(call unpair || true)")"
    [ "$result" = ok ] || die "the phone did not unpair (result: ${result:-none}); the token stays in $token_file"
    if [[ "$port" =~ ^[0-9]{1,5}$ ]] && ! adbs forward --remove "tcp:$port" > /dev/null 2>&1; then
      echo "toolserver: there was no forward of port $port to remove" >&2
    fi
    rm -f "$token_file"
    echo "toolserver: unpaired $package on $serial and deleted the token kept here" >&2
    exit 0 ;;
  print-config)
    read_token
    [ -n "$token" ] || die "no token kept here for $package on $serial; run without options to pair"
    [ "$paired" = true ] || echo "toolserver: the phone is not paired; run without options to pair it" >&2
    print_config
    exit 0 ;;
esac

[ "$state" != settings_broken ] || die "the app cannot read its ToolServer settings; open the app on the phone"
if [ "$enabled" != true ]; then
  open_page
  die "the ToolServer is off: turn it on in the app's Computer page (now open on the phone), then run this again"
fi

# Pair when the phone is not paired, or when a new token is asked for. A new token is kept only once
# the phone has taken its digest, so a refused pairing leaves the token here and the phone as they were.
read_token
if [ "$mode" = rotate ] || [ "$paired" != true ]; then
  new=""
  if [ "$mode" = rotate ] || [ -z "$token" ]; then
    token="$(head -c 32 /dev/urandom | base64 | tr -d '\n=' | tr '/+' '_-')"
    [[ "$token" =~ ^[A-Za-z0-9_-]{43}$ ]] || die "could not generate a token"
    (umask 077 && mkdir -p "$config_dir")
    new="$(mktemp "$config_dir/.token.XXXXXX")"
    trap 'rm -f "$new"' EXIT
    printf '%s\n' "$token" > "$new"
  fi
  digest="$(printf '%s' "$token" | sha256 | cut -d ' ' -f 1)"
  [[ "$digest" =~ ^[0-9a-f]{64}$ ]] || die "could not hash the token"
  result="$(field result "$(call pair "$digest" || true)")"
  [ "$result" = ok ] || die "the phone did not take the token (result: ${result:-none})"
  [ -z "$new" ] || mv -f "$new" "$token_file"
  status
elif [ -z "$token" ]; then
  die "the phone is paired with a token not kept here (another computer's, or one deleted); run with --rotate to pair a new one, which stops the old one working"
fi

# Wait until the server listens. A service that runs starts or restarts its server by itself (after
# a pairing, say); one that does not is started by opening the Computer page, which the provider
# cannot do from the background.
started=$SECONDS
while [ "$state" != listening ] && [ "$state" != paused ]; do
  case "$state" in
    port_taken) die "port $port is taken on the phone by another app; pick another port in the app's Computer page" ;;
    settings_broken) die "the app cannot read its ToolServer settings; open the app on the phone" ;;
  esac
  [ "$enabled" = true ] || die "the ToolServer was turned off on the phone"
  [ $((SECONDS - started)) -lt "$timeout_s" ] || die "the ToolServer did not start within ${timeout_s}s (state: $state)"
  [ "$serving" = true ] || [ -n "$opened" ] || open_page
  sleep 0.5
  status
done

[[ "$port" =~ ^[0-9]{1,5}$ ]] || die "the phone reported no usable port: $answer"
adbs forward "tcp:$port" "tcp:$port" > /dev/null || die "could not forward port $port (is it taken on this computer?)"
print_config

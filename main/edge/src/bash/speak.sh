#!/bin/bash
# EchoVision — speak.sh
# TTS daemon: reads lines from a named pipe and speaks them via espeak-ng.
# Volume is read from settings.json each time before speaking.
#
# Usage: bash speak.sh <tts_pipe_path>
# The pipe is created by bootstrap.sh before this script starts.

set -euo pipefail

TTS_PIPE="${1:?Usage: speak.sh <tts_pipe_path>}"
SETTINGS_FILE="$HOME/.config/echovision/settings.json"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') [speak] $*"; }

get_setting() {
    # Reads a value from settings.json using jq (installed via apt).
    # Falls back to default if jq or the key is unavailable.
    local key="$1" default="$2"
    jq -r ".$key // \"$default\"" "$SETTINGS_FILE" 2>/dev/null || echo "$default"
}

speak() {
    local text="$1"
    [[ -n "$text" ]] || return 0

    local vol lang voice
    vol=$(get_setting "volume" "50")
    lang=$(get_setting "language" "en")
    voice="$lang"
    [ "$lang" = "hi" ] && voice="hi"

    # Set ALSA volume before speaking
    timeout -k 1 3 amixer -q sset Headphone "${vol}%" 2>/dev/null ||
        timeout -k 1 3 amixer -q sset PCM "${vol}%" 2>/dev/null || true

    # A stalled audio driver must not block the speech pipe indefinitely.
    if ! printf '%s\n' "$text" | timeout -k 2 45 espeak-ng -v "$voice" --stdin; then
        log "Speech failed or timed out. Check ALSA and audio group access."
    fi
}

log "TTS daemon started — reading from $TTS_PIPE"

# Keep the pipe open by holding a write fd (prevents EOF on reader side
# when the last writer closes, which would cause `cat` to exit).
exec 3<>"$TTS_PIPE"

# Read lines forever
while IFS= read -r line <&3; do
    [ -z "$line" ] && continue
    speak "$line"
done

# Should never reach here in normal operation
log "TTS pipe closed — exiting"
exec 3>&-

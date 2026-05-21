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
    [ -z "$text" ] && return

    local vol lang voice
    vol=$(get_setting "volume" "50")
    lang=$(get_setting "language" "en")
    voice="$lang"
    [ "$lang" = "hi" ] && voice="hi"

    # Set ALSA volume before speaking
    sudo amixer -q sset PCM "${vol}%" 2>/dev/null || true

    # Speak (kill previous espeak if still running)
    sudo pkill -x espeak-ng 2>/dev/null || true
    sudo espeak-ng -v "$voice" "$text" 2>/dev/null || true
}

log "TTS daemon started — reading from $TTS_PIPE"

# Keep the pipe open by holding a write fd (prevents EOF on reader side
# when the last writer closes, which would cause `cat` to exit).
exec 3>"$TTS_PIPE"

# Read lines forever
while IFS= read -r line <"$TTS_PIPE"; do
    [ -z "$line" ] && continue
    log "Speaking: $line"
    speak "$line"
done

# Should never reach here in normal operation
log "TTS pipe closed — exiting"
exec 3>&-

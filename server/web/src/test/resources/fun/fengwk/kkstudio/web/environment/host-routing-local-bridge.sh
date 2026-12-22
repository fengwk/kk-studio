#!/bin/bash
set -eu

if [[ "${1:-}" == "--probe" ]]; then
  runtime="${2:?runtime required}"
  # The test keeps one probe in flight while probe.hold exists beside this script.
  fixture="$(dirname "$0")"
  if [[ -e "$fixture/probe.hold" ]]; then
    : > "$fixture/probe.waiting"
    while [[ -e "$fixture/probe.hold" ]]; do sleep 0.02; done
    rm -f "$fixture/probe.waiting"
  fi
  if [[ "$runtime" == "claude" ]]; then
    printf '{"runtime":"%s","installed":true,"supported":true,"version":"1.2.3","capabilities":{"answer":false,"steer":"none","compact":true,"nativeAgent":true,"piExtensions":false}}\n' "$runtime"
  else
    printf '{"runtime":"%s","installed":true,"supported":false,"version":"","capabilities":{"answer":false,"steer":"none","compact":false,"nativeAgent":false,"piExtensions":false}}\n' "$runtime"
  fi
  exit 0
fi

IFS= read -r command || exit 31
stream_epoch="$(printf '%s' "$command" | sed -n 's/.*"streamEpoch":"\([^"]*\)".*/\1/p')"
command_type="$(printf '%s' "$command" | sed -n 's/.*"type":"\([^"]*\)".*/\1/p')"
native_session_id="$(printf '%s' "$command" | sed -n 's/.*"nativeSessionId":"\([^"]*\)".*/\1/p')"
if [[ -z "$stream_epoch" ]]; then
  exit 32
fi
if [[ "$command_type" == "start" ]]; then
  native_session_id="host-routing-native-session"
elif [[ "$command_type" != "compact" || "$native_session_id" != "host-routing-native-session" ]]; then
  exit 33
fi
printf '{"type":"session","streamEpoch":"%s","seq":1,"nativeSessionId":"%s","capabilities":{"answer":false,"steer":false,"compact":true,"stopJob":false}}\n' "$stream_epoch" "$native_session_id"
if [[ "$command_type" == "start" ]]; then
  printf '{"type":"ended","streamEpoch":"%s","seq":2,"outcome":{"kind":"completed"}}\n' "$stream_epoch"
else
  printf '{"type":"ended","streamEpoch":"%s","seq":2,"outcome":{"kind":"completed"}}\n' "$stream_epoch"
fi

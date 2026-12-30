# Use the same monotonic millisecond clock on all Bash versions.
_http_now_ms() {
  node -p 'Number(process.hrtime.bigint() / 1000000n)'
}

# Poll HTTP readiness. Return 2 when the optional process exits, 1 on timeout.
poll_http() {
  local url=$1 seconds=$2 pid=${3:-} pid_file=${4:-}
  local now end deadline remaining duration
  now=$(_http_now_ms) || return 1
  end=$now
  deadline=$((now + seconds * 1000))
  # One second per probe, including the delay before the next probe.
  while ((now < deadline && end < deadline)); do
    end=$((end + 1000))
    remaining=$((deadline - now))
    duration=1
    if ((remaining < 1000)); then
      printf -v duration '0.%03d' "$remaining"
    fi
    if curl -fsS --max-time "$duration" "$url" >/dev/null 2>&1; then
      return 0
    fi
    if [ -n "$pid_file" ]; then
      pid=$(cat "$pid_file" 2>/dev/null || true)
      [ -n "$pid" ] || return 2
    fi
    if [ -n "$pid" ] && ! kill -0 "$pid" >/dev/null 2>&1; then
      return 2
    fi
    now=$(_http_now_ms) || return 1
    remaining=$((end - now))
    if ((remaining > 0)); then
      printf -v duration '%d.%03d' "$((remaining / 1000))" "$((remaining % 1000))"
      sleep "$duration"
      now=$(_http_now_ms) || return 1
    fi
  done
  return 1
}

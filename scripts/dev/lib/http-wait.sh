# Poll HTTP readiness. Return 2 when the optional process exits, 1 on timeout.
poll_http() {
  local url=$1 seconds=$2 pid=${3:-} pid_file=${4:-}
  local LC_ALL=C now end deadline remaining duration
  # One second per probe including its delay. Older Bash has only whole seconds.
  now=${EPOCHREALTIME:-$SECONDS.000000}
  end=${now/./}
  deadline=$((end + seconds * 1000000))
  while ((end < deadline)); do
    end=$((end + 1000000))
    now=${EPOCHREALTIME:-$SECONDS.000000}
    remaining=$((deadline - ${now/./}))
    ((remaining >= 1000)) || break
    duration=1
    if ((remaining < 1000000)); then
      printf -v duration '0.%03d' "$((remaining / 1000))"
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
    now=${EPOCHREALTIME:-$SECONDS.000000}
    remaining=$((end - ${now/./}))
    if ((remaining > 0)); then
      printf -v duration '%d.%06d' "$((remaining / 1000000))" "$((remaining % 1000000))"
      sleep "$duration"
    fi
  done
  return 1
}

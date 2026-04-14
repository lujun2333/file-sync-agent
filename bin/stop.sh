#!/usr/bin/env sh

set -eu

SCRIPT_DIR=$(dirname -- "$0")
APP_HOME=$(cd -- "$SCRIPT_DIR/.." >/dev/null 2>&1 && pwd)
PID_DIR="$APP_HOME/run"

stop_pid_file() {
  PID_FILE="$1"
  if [ ! -f "$PID_FILE" ]; then
    return
  fi

  PID=$(cat "$PID_FILE")
  if kill -0 "$PID" >/dev/null 2>&1; then
    kill "$PID"
    echo "stopped pid=$PID"
  else
    echo "stale pid file removed: $PID_FILE"
  fi
  rm -f "$PID_FILE"
}

if [ $# -gt 0 ]; then
  stop_pid_file "$PID_DIR/file-sync-agent-$1.pid"
else
  stop_pid_file "$PID_DIR/file-sync-agent-client.pid"
  stop_pid_file "$PID_DIR/file-sync-agent-server.pid"
fi

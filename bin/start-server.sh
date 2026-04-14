#!/usr/bin/env sh

set -eu

SCRIPT_DIR=$(dirname -- "$0")
APP_HOME=$(cd -- "$SCRIPT_DIR/.." >/dev/null 2>&1 && pwd)
APP_NAME=file-sync-agent-server
PID_DIR="$APP_HOME/run"
PID_FILE="$PID_DIR/$APP_NAME.pid"
CONFIG_FILE="${1:-$APP_HOME/conf/sync-receiver.properties}"
LOG_DIR="${LOG_DIR:-$APP_HOME/logs}"
APP_JAR=$(find "$APP_HOME/lib" -maxdepth 1 -type f -name 'file-sync-agent-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort | tail -n 1)

mkdir -p "$PID_DIR" "$LOG_DIR"

if [ -z "${APP_JAR:-}" ]; then
  echo "main jar not found under $APP_HOME/lib"
  exit 1
fi

if [ -f "$PID_FILE" ]; then
  PID=$(cat "$PID_FILE")
  if kill -0 "$PID" >/dev/null 2>&1; then
    echo "$APP_NAME is already running, pid=$PID"
    exit 1
  fi
  rm -f "$PID_FILE"
fi

nohup java -DLOG_DIR="$LOG_DIR" -jar "$APP_JAR" "$CONFIG_FILE" \
  >> "$LOG_DIR/$APP_NAME.out.log" 2>&1 &
PID=$!
echo "$PID" > "$PID_FILE"
echo "$APP_NAME started, pid=$PID, jar=$APP_JAR, config=$CONFIG_FILE"

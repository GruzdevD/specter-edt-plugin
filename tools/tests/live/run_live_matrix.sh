#!/usr/bin/env bash
# Живой матричный прогон Specter на реальной ИБ (B3/B4/B5).
#
# Запуск:
#   SPECTER_USER=<пользователь> SPECTER_PASSWORD=<пароль> \
#     tools/tests/live/run_live_matrix.sh <каталог-обмена> <путь-к-ИБ> [платформа-1cv8c] [макс-секунд]
#
# Предусловия: установленный тонкий клиент 1С (1cv8c) в PATH или передан третьим
# аргументом; ИБ с подключённым расширением СП_Тестирование; каталог обмена доступен
# на запись. SPECTER_USER/SPECTER_PASSWORD нужны, если в ИБ включена аутентификация.
#
# Проверки (exit != 0 при провале):
#   1. битый bridge-commands.json -> есть bridge-error-*.log и status=aborted в bridge-result-*.json;
#   2. несуществующий модуль в targets -> итоговый status не passed;
#   3. после прогонов нет висящего клиента (pgrep -f "Documents/<basename ИБ>").
#
# В unittest discover не входит: запускать только вручную на стенде.

set -u

EXCHANGE_DIR="${1:-}"
IB_PATH="${2:-}"
PLATFORM="${3:-1cv8c}"
MAX_WAIT="${4:-180}"
SPECTER_USER="${SPECTER_USER:-}"
SPECTER_PASSWORD="${SPECTER_PASSWORD:-}"

if [ -z "$EXCHANGE_DIR" ] || [ -z "$IB_PATH" ]; then
  echo "usage: $0 <exchange-dir> <ib-path> [platform] [max-seconds]" >&2
  exit 2
fi

if [ ! -e "$IB_PATH" ]; then
  echo "FAIL: путь к ИБ не существует: $IB_PATH" >&2
  exit 2
fi

if ! command -v "$PLATFORM" >/dev/null 2>&1; then
  echo "FAIL: платформа 1С не найдена: $PLATFORM" >&2
  exit 2
fi

mkdir -p "$EXCHANGE_DIR" || exit 2

FAILURES=0
CLIENT_PID=""

fail() {
  echo "FAIL: $*"
  FAILURES=$((FAILURES + 1))
}

ok() {
  echo "OK: $*"
}

cleanup_artifacts() {
  rm -f "$EXCHANGE_DIR"/bridge-commands.json \
        "$EXCHANGE_DIR"/bridge-result-*.json \
        "$EXCHANGE_DIR"/bridge-error-*.log \
        "$EXCHANGE_DIR"/bridge-log.txt \
        "$EXCHANGE_DIR"/runner-trace.log \
        "$EXCHANGE_DIR"/specter-bridge-diagnostic.log
}

client_command() {
  CLIENT_CMD=("$PLATFORM" ENTERPRISE /IBConnectionString "File=\"$IB_PATH\"")
  if [ -n "$SPECTER_USER" ]; then
    CLIENT_CMD+=(/N "$SPECTER_USER")
  fi
  if [ -n "$SPECTER_PASSWORD" ]; then
    CLIENT_CMD+=(/P "$SPECTER_PASSWORD")
  fi
  CLIENT_CMD+=(/C "SPECTER_START_BRIDGE|outDir=$EXCHANGE_DIR")
}

run_client() {
  "${CLIENT_CMD[@]}" >/dev/null 2>&1 &
  CLIENT_PID=$!
  local waited=0
  while kill -0 "$CLIENT_PID" 2>/dev/null; do
    if [ "$waited" -ge "$MAX_WAIT" ]; then
      echo "TIMEOUT: клиент не завершился за ${MAX_WAIT}s, kill"
      kill "$CLIENT_PID" 2>/dev/null || true
      sleep 2
      kill -9 "$CLIENT_PID" 2>/dev/null || true
      wait "$CLIENT_PID" 2>/dev/null
      CLIENT_PID=""
      return 124
    fi
    sleep 1
    waited=$((waited + 1))
  done
  wait "$CLIENT_PID"
  local rc=$?
  CLIENT_PID=""
  return "$rc"
}

latest_result() {
  ls -t "$EXCHANGE_DIR"/bridge-result-*.json 2>/dev/null | head -n 1
}

result_status() {
  local file
  file="$(latest_result)"
  if [ -z "$file" ]; then
    return 1
  fi
  python3 - "$file" <<'PY'
import json
import sys

try:
    with open(sys.argv[1], encoding="utf-8-sig") as stream:
        data = json.load(stream)
except Exception:
    print("unreadable")
    sys.exit(0)
print(str(data.get("status", "")).lower())
PY
}

check_no_hanging_client() {
  local pattern="Documents/$(basename "$IB_PATH")"
  local own=" $$ $PPID "
  local hanging=""
  local pid
  while read -r pid; do
    [ -z "$pid" ] && continue
    case "$own" in
      *" $pid "*) continue ;;
    esac
    hanging="$hanging $pid"
  done < <(pgrep -f "$pattern" 2>/dev/null)
  if [ -n "$hanging" ]; then
    fail "после прогона остался висящий клиент (pid:$hanging, pgrep -f '$pattern')"
  else
    ok "висящего клиента нет"
  fi
}

client_command

echo "=== case 1: битый bridge-commands.json ==="
cleanup_artifacts
printf '{"runId": "broken", "targets": [' > "$EXCHANGE_DIR/bridge-commands.json"
if run_client; then
  ok "клиент завершился"
else
  echo "WARN: клиент завершился с ненулевым кодом (ожидаемо для aborted)"
fi
STATUS="$(result_status || true)"
if [ -z "$STATUS" ]; then
  fail "нет bridge-result-*.json после битого bridge-commands.json"
elif [ "$STATUS" = "unreadable" ]; then
  fail "bridge-result-*.json не читается после битого bridge-commands.json"
elif [ "$STATUS" != "aborted" ]; then
  fail "битый bridge-commands.json: status=$STATUS, ожидался aborted"
else
  ok "битый bridge-commands.json -> status=aborted"
fi
if find "$EXCHANGE_DIR" -maxdepth 1 -name 'bridge-error-*.log' -print 2>/dev/null | grep -q .; then
  ok "bridge-error-*.log создан"
else
  fail "нет bridge-error-*.log после битого bridge-commands.json"
fi

echo "=== case 2: несуществующий модуль в targets ==="
cleanup_artifacts
RUN_ID="live-$(date +%s)-missing"
cat > "$EXCHANGE_DIR/bridge-commands.json" <<JSON
{
  "runId": "$RUN_ID",
  "module": "СП_Тест_НесуществующийМодуль",
  "test": "",
  "timestamp": 0,
  "commands": [],
  "targets": [{"module": "СП_Тест_НесуществующийМодуль", "method": "Тест_Несуществующий"}]
}
JSON
if run_client; then
  ok "клиент завершился"
else
  echo "WARN: клиент завершился с ненулевым кодом (ожидаемо для aborted)"
fi
STATUS="$(result_status || true)"
if [ -z "$STATUS" ]; then
  fail "нет bridge-result-*.json после несуществующего модуля"
elif [ "$STATUS" = "unreadable" ]; then
  fail "bridge-result-*.json не читается после несуществующего модуля"
elif [ "$STATUS" = "passed" ]; then
  fail "несуществующий модуль дал status=passed"
else
  ok "несуществующий модуль -> status=$STATUS (не passed)"
fi

echo "=== case 3: висящий клиент ==="
check_no_hanging_client

cleanup_artifacts

if [ "$FAILURES" -ne 0 ]; then
  echo "LIVE MATRIX: FAILED ($FAILURES)"
  exit 1
fi
echo "LIVE MATRIX: OK"

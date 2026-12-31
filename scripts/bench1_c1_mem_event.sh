#!/usr/bin/env bash
# =============================================================================
# bench1_c1_mem_event.sh — bench1 MemoryEventDriven モード C=1 自動実験
# C=1 × 5セット
# 使い方: tmux new -s bench1-c1-event 'bash scripts/bench1_c1_mem_event.sh'
# 停止:   make bench1-stop
# =============================================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BENCH_DIR="${PROJECT_ROOT}/src/bench"
MODE_NAME="Mem_event"
WORKER_MODE_ID=3
METHOD_ID=1          # 経路探索手法: 1=Dijkstra, 2=PS, 6=Bisectional PG-EPS
SIM_ID=3
TOTAL_TRIALS=5
CF_CHOICE=1       # bench1 stdin: 1 = C=1
CF_NAME="c1"
JVM_OPTS="-Xms2g -Xmx4g"

LOG_FILE="${BENCH_DIR}/bench1_c1_mem_event.log"
PID_FILE="${BENCH_DIR}/.bench1_c1_mem_event.pid"

# --- ユーティリティ ---
timestamp() { date '+%Y-%m-%d %H:%M:%S'; }
log() { echo "[$(timestamp)] [${MODE_NAME}] $*" | tee -a "$LOG_FILE"; }

# --- シグナルハンドラ ---
cleanup() {
    echo ""
    log "中断シグナル受信 — 停止します..."
    rm -f "$PID_FILE"
    log "停止完了"
    exit 1
}
trap cleanup SIGINT SIGTERM

# --- メイン ---
mkdir -p "$BENCH_DIR"
echo $$ > "$PID_FILE"

log "=========================================="
log "自動実験開始 (C=1 × ${TOTAL_TRIALS}セット)"
log "=========================================="

cd "$PROJECT_ROOT"
log "コンパイル中..."
mvn compile -q 2>>"$LOG_FILE"
log "コンパイル完了"

for trial in $(seq 1 "$TOTAL_TRIALS"); do
    log "--- セット ${trial}/${TOTAL_TRIALS} ---"

    out_dir="${BENCH_DIR}/${MODE_NAME}/${trial}/${CF_NAME}"

    if [[ -f "${out_dir}/bench1_result.csv" ]]; then
        log "Trial ${trial} ${CF_NAME}: スキップ（既存結果あり）"
        continue
    fi

    mkdir -p "$out_dir"
    log "Trial ${trial} ${CF_NAME}: 開始"

    printf "%s\n%s\n%s\n" "$WORKER_MODE_ID" "$METHOD_ID" "$CF_CHOICE" | \
        BENCH_MODE=bench1 \
        RESULT_DIR="${out_dir}" \
        LOG_DIR="${out_dir}" \
        SIM_ID=$SIM_ID \
        MAVEN_OPTS="$JVM_OPTS" \
        mvn exec:java -pl operator -q 2>>"$LOG_FILE" || {
        log "Trial ${trial} ${CF_NAME}: 実行失敗"
        continue
    }

    log "Trial ${trial} ${CF_NAME}: 完了"
    sleep 2
done

log "=========================================="
log "全セット完了"
log "=========================================="
rm -f "$PID_FILE"

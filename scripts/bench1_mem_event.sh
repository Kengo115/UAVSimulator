#!/usr/bin/env bash
# =============================================================================
# bench1_mem_event.sh — bench1 MemoryEventDriven モード自動実験
# 6倍速順次 × 5セット = 30回
# 使い方: tmux new -s bench1-event 'bash scripts/bench1_mem_event.sh'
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
CF_CHOICES=(2 3 4 5 6 7)
CF_NAMES=("c5" "c10" "c50" "c100" "c500" "c1000")
CF_VALUES=(5 10 50 100 500 1000)
JVM_OPTS="-Xms2g -Xmx4g"

LOG_FILE="${BENCH_DIR}/bench1_mem_event.log"
PID_FILE="${BENCH_DIR}/.bench1_mem_event.pid"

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
log "自動実験開始 (${TOTAL_TRIALS}セット × ${#CF_CHOICES[@]}倍速)"
log "=========================================="

cd "$PROJECT_ROOT"
log "コンパイル中..."
mvn compile -q 2>>"$LOG_FILE"
log "コンパイル完了"

for trial in $(seq 1 "$TOTAL_TRIALS"); do
    log "--- セット ${trial}/${TOTAL_TRIALS} ---"

    for idx in "${!CF_CHOICES[@]}"; do
        cf_choice="${CF_CHOICES[$idx]}"
        cf_name="${CF_NAMES[$idx]}"
        out_dir="${BENCH_DIR}/${MODE_NAME}/${trial}/${cf_name}"

        if [[ -f "${out_dir}/bench1_result.csv" ]]; then
            log "Trial ${trial} ${cf_name}: スキップ（既存結果あり）"
            continue
        fi

        mkdir -p "$out_dir"
        log "Trial ${trial} ${cf_name}: 開始"

        printf "%s\n%s\n%s\n" "$WORKER_MODE_ID" "$METHOD_ID" "$cf_choice" | \
            BENCH_MODE=bench1 \
            RESULT_DIR="${out_dir}" \
            LOG_DIR="${out_dir}" \
            SIM_ID=$SIM_ID \
            MAVEN_OPTS="$JVM_OPTS" \
            mvn exec:java -pl operator -q 2>>"$LOG_FILE" || {
            log "Trial ${trial} ${cf_name}: 実行失敗"
            continue
        }

        log "Trial ${trial} ${cf_name}: 完了"
        sleep 2
    done
done

log "=========================================="
log "全セット完了"
log "=========================================="
rm -f "$PID_FILE"

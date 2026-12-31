#!/usr/bin/env bash
# =============================================================================
# bench1_c1_redis.sh — bench1 Redis モード C=1 自動実験
# C=1 × 5セット
# 使い方: tmux new -s bench1-c1-redis 'bash scripts/bench1_c1_redis.sh'
# 停止:   make bench1-stop
# =============================================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BENCH_DIR="${PROJECT_ROOT}/src/bench"
MODE_NAME="Redis"
METHOD_ID=1          # 経路探索手法: 1=Dijkstra, 2=PS, 6=Bisectional PG-EPS
TOTAL_TRIALS=5
CF_CHOICE=1       # bench1 stdin: 1 = C=1
CF_NAME="c1"
CF_VALUE=1

# Docker 用 SIM_ID
REDIS_SIM_ID=1
REDIS_PORT=$((6378 + REDIS_SIM_ID))
DOCKER_PROJECT="uav-sim-${REDIS_SIM_ID}"
RESULT_DIR_REDIS="${PROJECT_ROOT}/src/result/sim_${REDIS_SIM_ID}"
LOG_DIR_REDIS="${PROJECT_ROOT}/src/log/sim_${REDIS_SIM_ID}"

LOG_FILE="${BENCH_DIR}/bench1_c1_redis.log"
PID_FILE="${BENCH_DIR}/.bench1_c1_redis.pid"

# --- ユーティリティ ---
timestamp() { date '+%Y-%m-%d %H:%M:%S'; }
log() { echo "[$(timestamp)] [${MODE_NAME}] $*" | tee -a "$LOG_FILE"; }

docker_compose() {
    REDIS_EXTERNAL_PORT=$REDIS_PORT \
    COMMANDER_PORT=$((8080 + REDIS_SIM_ID)) \
    HOST_RESULT_DIR="./src/result/sim_${REDIS_SIM_ID}" \
    HOST_LOG_DIR="./src/log/sim_${REDIS_SIM_ID}" \
    docker compose -p "$DOCKER_PROJECT" "$@"
}

# --- シグナルハンドラ ---
cleanup() {
    echo ""
    log "中断シグナル受信 — 停止します..."
    cd "$PROJECT_ROOT" 2>/dev/null || true
    docker ps -q --filter "name=uav-sim-${REDIS_SIM_ID}" 2>/dev/null | xargs -r docker kill 2>/dev/null || true
    docker_compose down 2>/dev/null || true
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

for trial in $(seq 1 "$TOTAL_TRIALS"); do
    log "--- セット ${trial}/${TOTAL_TRIALS} ---"

    # 前回の残留データをクリア
    rm -f "${RESULT_DIR_REDIS}/bench1_result.csv"
    rm -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf"*.csv

    out_dir="${BENCH_DIR}/${MODE_NAME}/${trial}/${CF_NAME}"

    if [[ -f "${out_dir}/bench1_result.csv" ]]; then
        log "Trial ${trial} ${CF_NAME}: スキップ（既存結果あり）"
        continue
    fi

    mkdir -p "$out_dir" "$RESULT_DIR_REDIS" "$LOG_DIR_REDIS"
    log "Trial ${trial} ${CF_NAME}: 開始"

    # コンテナ起動
    docker_compose up -d --build redis 2>>"$LOG_FILE"
    sleep 3
    docker_compose up -d --build network-manager 2>>"$LOG_FILE"
    sleep 2

    # Operator 実行（stdin で CF 選択を渡す）
    printf "%s\n%s\n" "$METHOD_ID" "$CF_CHOICE" | docker_compose run --rm --build -T \
        -e BENCH_MODE=bench1 \
        operator 2>>"$LOG_FILE" || {
        log "Trial ${trial} ${CF_NAME}: 実行失敗"
        docker_compose down 2>>"$LOG_FILE" || true
        continue
    }

    # コンテナ停止
    docker_compose down 2>>"$LOG_FILE" || true

    # 結果をコピー
    [[ -f "${RESULT_DIR_REDIS}/bench1_result.csv" ]] && \
        cp "${RESULT_DIR_REDIS}/bench1_result.csv" "${out_dir}/"
    [[ -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf${CF_VALUE}.csv" ]] && \
        cp "${RESULT_DIR_REDIS}/bench1_commandstats_cf${CF_VALUE}.csv" "${out_dir}/"

    log "Trial ${trial} ${CF_NAME}: 完了"

    # クリア
    rm -f "${RESULT_DIR_REDIS}/bench1_result.csv"
    rm -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf"*.csv
    sleep 2
done

log "=========================================="
log "全セット完了"
log "=========================================="
rm -f "$PID_FILE"

#!/usr/bin/env bash
# =============================================================================
# bench1_redis.sh — bench1 Redis モード自動実験
# 6倍速順次 × 5セット = 30回
# 使い方: tmux new -s bench1-redis 'bash scripts/bench1_redis.sh'
# 停止:   make bench1-stop
# =============================================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BENCH_DIR="${PROJECT_ROOT}/src/bench"
MODE_NAME="Redis"
METHOD_ID=1          # 経路探索手法: 1=Dijkstra, 2=PS, 6=Bisectional PG-EPS
TOTAL_TRIALS=5
CF_CHOICES=(2 3 4 5 6 7)
CF_NAMES=("c5" "c10" "c50" "c100" "c500" "c1000")
CF_VALUES=(5 10 50 100 500 1000)

# Docker 用 SIM_ID
REDIS_SIM_ID=1
REDIS_PORT=$((6378 + REDIS_SIM_ID))
DOCKER_PROJECT="uav-sim-${REDIS_SIM_ID}"
RESULT_DIR_REDIS="${PROJECT_ROOT}/src/result/sim_${REDIS_SIM_ID}"
LOG_DIR_REDIS="${PROJECT_ROOT}/src/log/sim_${REDIS_SIM_ID}"

LOG_FILE="${BENCH_DIR}/bench1_redis.log"
PID_FILE="${BENCH_DIR}/.bench1_redis.pid"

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
    # docker compose run で起動中の operator コンテナも強制停止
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
log "自動実験開始 (${TOTAL_TRIALS}セット × ${#CF_CHOICES[@]}倍速)"
log "=========================================="

cd "$PROJECT_ROOT"

for trial in $(seq 1 "$TOTAL_TRIALS"); do
    log "--- セット ${trial}/${TOTAL_TRIALS} ---"

    # 前回の残留データをクリア
    rm -f "${RESULT_DIR_REDIS}/bench1_result.csv"
    rm -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf"*.csv

    for idx in "${!CF_CHOICES[@]}"; do
        cf_choice="${CF_CHOICES[$idx]}"
        cf_name="${CF_NAMES[$idx]}"
        cf_val="${CF_VALUES[$idx]}"
        out_dir="${BENCH_DIR}/${MODE_NAME}/${trial}/${cf_name}"

        if [[ -f "${out_dir}/bench1_result.csv" ]]; then
            log "Trial ${trial} ${cf_name}: スキップ（既存結果あり）"
            continue
        fi

        mkdir -p "$out_dir" "$RESULT_DIR_REDIS" "$LOG_DIR_REDIS"
        log "Trial ${trial} ${cf_name}: 開始"

        # コンテナ起動
        docker_compose up -d --build redis 2>>"$LOG_FILE"
        sleep 3
        docker_compose up -d --build network-manager 2>>"$LOG_FILE"
        sleep 2

        # Operator 実行（stdin で CF 選択を渡す）
        printf "%s\n%s\n" "$METHOD_ID" "$cf_choice" | docker_compose run --rm --build -T \
            -e BENCH_MODE=bench1 \
            operator 2>>"$LOG_FILE" || {
            log "Trial ${trial} ${cf_name}: 実行失敗"
            docker_compose down 2>>"$LOG_FILE" || true
            continue
        }

        # コンテナ停止
        docker_compose down 2>>"$LOG_FILE" || true

        # 結果をコピー
        [[ -f "${RESULT_DIR_REDIS}/bench1_result.csv" ]] && \
            cp "${RESULT_DIR_REDIS}/bench1_result.csv" "${out_dir}/"
        [[ -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf${cf_val}.csv" ]] && \
            cp "${RESULT_DIR_REDIS}/bench1_commandstats_cf${cf_val}.csv" "${out_dir}/"

        log "Trial ${trial} ${cf_name}: 完了"

        # クリア
        rm -f "${RESULT_DIR_REDIS}/bench1_result.csv"
        rm -f "${RESULT_DIR_REDIS}/bench1_commandstats_cf"*.csv
        sleep 2
    done
done

log "=========================================="
log "全セット完了"
log "=========================================="
rm -f "$PID_FILE"

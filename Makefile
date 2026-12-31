.PHONY: up down down-all down-debug down-sim restart run run-debug run-debug-quick compile clean status logs kill-sim viz \
       heatmap heatmap-all extract-links venv-setup plot-congestion heatmap-video plot-link \
       plot-topology plot-topology-labels ensure-redis ensure-debug-redis plot-method-comparison \
       plot-flight-cdf-comparison plot-real-flight-cdf-comparison \
       plot-preflight-wait-cdf-comparison plot-inflight-wait-cdf-comparison \
       plot-distance-cdf-comparison plot-exceeded-rate-comparison \
       plot-exceeded-rate-comparison-jp \
       plot-iteration plot-waiting plot-waiting-comparison \
       plot-flying plot-flying-comparison \
       plot-uav plot-uav-comparison \
       plot-load-ranking-comparison plot-load-cdf-comparison plot-link-load-comparison \
       plot-selection-rate-cdf plot-selection-gini plot-selection-boxplot plot-selection-top-share \
       generate-topology plot-lag-comparison \
       docker-build docker-run docker-down docker-down-all docker-logs \
       run-bench1 docker-run-bench1

# =============================================================================
# 並列シミュレーション設定
# =============================================================================
# シミュレーションID（デフォルト: 1）
# 使用例: make run SIM_ID=2
SIM_ID := 1

# SIM_IDに基づくポートとディレクトリ設定
# SIM_ID=1 → Redis:6379, SIM_ID=2 → Redis:6380, ...
REDIS_PORT_NUM := $(shell expr 6378 + $(SIM_ID))
RESULT_DIR_SIM := src/result/sim_$(SIM_ID)
LOG_DIR_SIM := src/log/sim_$(SIM_ID)

# PIDファイルのパス（SIM_ID別プロセス管理用）
PID_FILE := .sim_$(SIM_ID).pid
VIZ_PID_FILE := $(RESULT_DIR_SIM)/viz/server.pid

# =============================================================================
# Dockerコンテナ管理
# =============================================================================

# Dockerコンテナを起動（SIM_ID=1のデフォルト用、Redisのみ）
up:
	@echo "Redisコンテナを起動します..."
	docker compose up -d redis redis-commander
	@echo "✓ Redisコンテナが起動しました"
	@echo "  Redis: http://localhost:6379"
	@echo "  Redis Commander: http://localhost:8081"

# Dockerコンテナを停止（SIM_ID=1のみ）
down:
	@echo "Redisコンテナを停止します..."
	docker compose down
	@echo "✓ Redisコンテナが停止しました"

# 全SIM_ID用Redisコンテナとシミュレータを停止
down-all:
	@$(MAKE) stop-all || true
	@echo "全Redisコンテナを停止します..."
	@docker compose down 2>/dev/null || true
	@for container in $$(docker ps --format '{{.Names}}' | grep '^uav-redis-sim'); do \
		echo "  $$container を停止..."; \
		docker stop $$container && docker rm $$container; \
	done
	@if docker ps --format '{{.Names}}' | grep -q "^uav-redis-debug$$"; then \
		echo "  uav-redis-debug を停止..."; \
		docker stop uav-redis-debug && docker rm uav-redis-debug; \
	fi
	@echo "✓ 全Redisコンテナが停止しました"

# デバッグモード専用Redisコンテナを停止
down-debug:
	@if docker ps --format '{{.Names}}' | grep -q "^uav-redis-debug$$"; then \
		echo "uav-redis-debug を停止します..."; \
		docker stop uav-redis-debug && docker rm uav-redis-debug; \
		echo "✓ uav-redis-debug が停止しました"; \
	else \
		echo "uav-redis-debug は起動していません"; \
	fi

# SIM_ID用Redisコンテナを停止（SIM_ID=1はdocker compose管理のためdownを使用）
# 使用例: make down-sim SIM_ID=2
down-sim:
ifeq ($(SIM_ID),1)
	@$(MAKE) down
else
	@if docker ps --format '{{.Names}}' | grep -q "^uav-redis-sim$(SIM_ID)$$"; then \
		echo "uav-redis-sim$(SIM_ID) を停止します..."; \
		docker stop uav-redis-sim$(SIM_ID) && docker rm uav-redis-sim$(SIM_ID); \
		echo "✓ uav-redis-sim$(SIM_ID) が停止しました"; \
	else \
		echo "uav-redis-sim$(SIM_ID) は起動していません"; \
	fi
endif

# Dockerコンテナを再起動
restart:
	@echo "Redisコンテナを再起動します..."
	docker compose restart
	@echo "✓ Redisコンテナが再起動しました"

# Dockerコンテナの状態を確認
status:
	@echo "=== Dockerコンテナの状態 ==="
	@docker ps --format "table {{.Names}}\t{{.Ports}}\t{{.Status}}" | grep -E "redis|NAMES"

# Dockerコンテナのログを表示
logs:
	docker compose logs -f

# =============================================================================
# Redis自動起動（SIM_ID別）
# =============================================================================

# SIM_ID用のRedisが起動していなければ自動起動
ensure-redis:
ifeq ($(SIM_ID),1)
	@if ! docker compose ps redis --format '{{.Status}}' 2>/dev/null | grep -qi "up"; then \
		echo "SIM_ID=1: Redisコンテナを起動します..."; \
		docker compose up -d redis redis-commander; \
		echo "✓ Redis起動完了 (ポート: 6379)"; \
		sleep 1; \
	else \
		echo "✓ Redis既に起動中 (ポート: 6379)"; \
	fi
else
	@if ! docker ps --format '{{.Names}}' | grep -q "^uav-redis-sim$(SIM_ID)$$"; then \
		echo "SIM_ID=$(SIM_ID): Redisコンテナを起動します..."; \
		docker run -d --name uav-redis-sim$(SIM_ID) \
			-p $(REDIS_PORT_NUM):6379 \
			redis:7.2-alpine \
			redis-server --appendonly yes --maxmemory 256mb --maxmemory-policy allkeys-lru; \
		echo "✓ Redis起動完了 (ポート: $(REDIS_PORT_NUM))"; \
		sleep 1; \
	else \
		echo "✓ Redis既に起動中 (ポート: $(REDIS_PORT_NUM))"; \
	fi
endif

# デバッグモード専用Redis（ポート6399、通常シミュレーションとは独立）
ensure-debug-redis:
	@if ! docker ps --format '{{.Names}}' | grep -q "^uav-redis-debug$$"; then \
		echo "デバッグモード用Redisを起動します (port: $(DEBUG_REDIS_PORT))..."; \
		docker run -d --name uav-redis-debug \
			-p $(DEBUG_REDIS_PORT):6379 \
			redis:7.2-alpine \
			redis-server --appendonly yes --maxmemory 256mb --maxmemory-policy allkeys-lru; \
		echo "✓ デバッグRedis起動完了 (ポート: $(DEBUG_REDIS_PORT))"; \
		sleep 1; \
	else \
		echo "✓ デバッグRedis既に起動中 (ポート: $(DEBUG_REDIS_PORT))"; \
	fi

# =============================================================================
# プロセス管理（SIM_ID別）
# =============================================================================

# 該当SIM_IDの古いプロセスのみを停止
kill-sim:
	@if [ -f $(PID_FILE) ]; then \
		OLD_PID=$$(cat $(PID_FILE)); \
		if ps -p $$OLD_PID > /dev/null 2>&1; then \
			echo "SIM_ID=$(SIM_ID): 古いプロセス (PID=$$OLD_PID) を停止します..."; \
			kill $$OLD_PID 2>/dev/null || true; \
			sleep 2; \
		fi; \
		rm -f $(PID_FILE); \
	fi
	@if [ -f $(VIZ_PID_FILE) ]; then \
		OLD_VIZ_PID=$$(cat $(VIZ_PID_FILE)); \
		if ps -p $$OLD_VIZ_PID > /dev/null 2>&1; then \
			kill $$OLD_VIZ_PID 2>/dev/null || true; \
		fi; \
		rm -f $(VIZ_PID_FILE); \
	fi

# シミュレーション終了後の録画再閲覧用
# 使用例: make viz SIM_ID=1
viz:
	@$(MAKE) kill-sim
	@TIMESTAMP=$$(date +%Y%m%d_%H%M%S); \
	 mkdir -p $(RESULT_DIR_SIM)/viz/$$TIMESTAMP; \
	 PYTHONCMD=$$([ -f .venv/bin/python ] && echo .venv/bin/python || echo python3); \
	 $$PYTHONCMD scripts/viz_server.py \
	    --sim-id $(SIM_ID) \
	    --topology $(TOPOLOGY) \
	    --port $$(expr 8000 + $(SIM_ID)) \
	    --redis-port $(REDIS_PORT_NUM) \
	    --session-dir $(RESULT_DIR_SIM)/viz/$$TIMESTAMP & \
	 echo $$! > $(VIZ_PID_FILE)
	@echo "✓ 可視化サーバーを起動しました (履歴参照モード)"
	@echo "  URL: http://localhost:$$(expr 8000 + $(SIM_ID))"

# 全シミュレーションを停止
stop-all:
	@echo "全シミュレーションを停止します..."
	@for f in .sim_*.pid; do \
		if [ -f "$$f" ]; then \
			PID=$$(cat "$$f"); \
			SID=$$(echo "$$f" | sed 's/.sim_\(.*\).pid/\1/'); \
			if ps -p $$PID > /dev/null 2>&1; then \
				echo "  SIM_ID=$$SID (PID=$$PID) を停止..."; \
				kill $$PID 2>/dev/null || true; \
			fi; \
			rm -f "$$f"; \
		fi; \
	done
	@if [ -f .debug.pid ]; then \
		OLD_PID=$$(cat .debug.pid); \
		if ps -p $$OLD_PID > /dev/null 2>&1; then \
			kill $$OLD_PID 2>/dev/null || true; \
		fi; \
		rm -f .debug.pid; \
	fi
	@pkill -f "scripts/viz_server.py" 2>/dev/null || true
	@jps 2>/dev/null | awk '/BoundaryController/{print $$1}' | xargs -r kill 2>/dev/null || true
	@echo "✓ 全シミュレーション停止完了"

# プロジェクトをコンパイル
compile:
	@echo "プロジェクトをコンパイルします..."
	mvn compile

# JVMメモリ設定（長時間シミュレーション用）
JVM_OPTS := -Xms2g -Xmx4g

# =============================================================================
# シミュレータ実行
# =============================================================================

# シミュレータを実行（コンパイル後）
# 使用例: make run SIM_ID=2
run: compile ensure-redis kill-sim
	@echo "UAVシミュレータを起動します..."
	@echo "  SIM_ID: $(SIM_ID)"
	@echo "  Redisポート: $(REDIS_PORT_NUM)"
	@echo "  結果出力先: $(RESULT_DIR_SIM)"
	@echo "  ログ出力先: $(LOG_DIR_SIM)"
	@echo "  JVM設定: $(JVM_OPTS)"
	@rm -rf $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	REDIS_PORT=$(REDIS_PORT_NUM) RESULT_DIR=$(RESULT_DIR_SIM) LOG_DIR=$(LOG_DIR_SIM) SIM_ID=$(SIM_ID) \
		MAVEN_OPTS="$(JVM_OPTS)" mvn exec:java -pl operator

# シミュレータを実行（コンパイルなし）
# 使用例: make run-quick SIM_ID=2
run-quick: ensure-redis kill-sim
	@echo "UAVシミュレータを起動します..."
	@echo "  SIM_ID: $(SIM_ID)"
	@echo "  Redisポート: $(REDIS_PORT_NUM)"
	@echo "  結果出力先: $(RESULT_DIR_SIM)"
	@echo "  ログ出力先: $(LOG_DIR_SIM)"
	@echo "  JVM設定: $(JVM_OPTS)"
	@rm -rf $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	REDIS_PORT=$(REDIS_PORT_NUM) RESULT_DIR=$(RESULT_DIR_SIM) LOG_DIR=$(LOG_DIR_SIM) SIM_ID=$(SIM_ID) \
		MAVEN_OPTS="$(JVM_OPTS)" mvn exec:java -pl operator

# シミュレータを実行（メモリ制限なし、短時間テスト用）
run-light: compile ensure-redis kill-sim
	@echo "UAVシミュレータを起動します（軽量モード）..."
	@rm -rf $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	REDIS_PORT=$(REDIS_PORT_NUM) RESULT_DIR=$(RESULT_DIR_SIM) LOG_DIR=$(LOG_DIR_SIM) SIM_ID=$(SIM_ID) \
		mvn exec:java -pl operator

# =============================================================================
# デバッグモード実行
# =============================================================================

# デバッグモードで起動（コンパイル込み）
# 使用例: make run-debug
# ポート 9001 固定、トポロジ koriyama 固定、専用Redis (port 6399)
DEBUG_REDIS_PORT := 6399
DEBUG_PID_FILE   := .debug.pid

run-debug: compile ensure-debug-redis
	@echo "UAVデバッグモードを起動します..."
	@echo "  UIポート: 9001 (http://localhost:9001)"
	@echo "  Redisポート: $(DEBUG_REDIS_PORT)"
	@mkdir -p src/result
	@if [ -f $(DEBUG_PID_FILE) ]; then \
		OLD_PID=$$(cat $(DEBUG_PID_FILE)); \
		if ps -p $$OLD_PID > /dev/null 2>&1; then \
			kill $$OLD_PID 2>/dev/null || true; sleep 1; \
		fi; \
		rm -f $(DEBUG_PID_FILE); \
	fi
	@jps 2>/dev/null | awk '/BoundaryController/{print $$1}' | xargs -r kill 2>/dev/null || true
	REDIS_PORT=$(DEBUG_REDIS_PORT) SIM_ID=1 DEBUG_MODE=true \
		MAVEN_OPTS="$(JVM_OPTS)" mvn exec:java -pl operator & \
	MVN_PID=$$!; \
	echo $$MVN_PID > $(DEBUG_PID_FILE); \
	wait $$MVN_PID; \
	rm -f $(DEBUG_PID_FILE)

# デバッグモードで起動（コンパイルなし）
run-debug-quick: ensure-debug-redis
	@echo "UAVデバッグモードを起動します（コンパイルなし）..."
	@mkdir -p src/result
	@if [ -f $(DEBUG_PID_FILE) ]; then \
		OLD_PID=$$(cat $(DEBUG_PID_FILE)); \
		if ps -p $$OLD_PID > /dev/null 2>&1; then \
			kill $$OLD_PID 2>/dev/null || true; sleep 1; \
		fi; \
		rm -f $(DEBUG_PID_FILE); \
	fi
	@jps 2>/dev/null | awk '/BoundaryController/{print $$1}' | xargs -r kill 2>/dev/null || true
	REDIS_PORT=$(DEBUG_REDIS_PORT) SIM_ID=1 DEBUG_MODE=true \
		MAVEN_OPTS="$(JVM_OPTS)" mvn exec:java -pl operator & \
	MVN_PID=$$!; \
	echo $$MVN_PID > $(DEBUG_PID_FILE); \
	wait $$MVN_PID; \
	rm -f $(DEBUG_PID_FILE)

# ビルド成果物をクリーンアップ
clean:
	@echo "ビルド成果物をクリーンアップします..."
	mvn clean

# Redisデータをクリア
redis-clear:
	@echo "Redisデータをクリアします..."
	docker compose exec redis redis-cli FLUSHALL
	@echo "✓ Redisデータがクリアされました"

# ヘルプ
help:
	@echo "==============================================================================="
	@echo "                        UAVシミュレータ Makefile"
	@echo "==============================================================================="
	@echo ""
	@echo "【シミュレーション実行】"
	@echo "  make run SIM_ID=N         シミュレータを実行（Redis自動起動、コンパイル込み）"
	@echo "  make run-quick SIM_ID=N   シミュレータを実行（コンパイルなし）"
	@echo "  make run-light SIM_ID=N   シミュレータを実行（メモリ制限なし）"
	@echo ""
	@echo "  ※ SIM_ID省略時はSIM_ID=1として実行"
	@echo "  ※ make run SIM_ID=N だけで以下が自動実行されます:"
	@echo "      1. Redis未起動なら自動起動（SIM_ID=1→6379, SIM_ID=2→6380, ...）"
	@echo "      2. 該当SIM_IDの古いプロセスを停止（他SIM_IDには影響なし）"
	@echo "      3. シミュレーション開始"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【並列シミュレーション】"
	@echo "-------------------------------------------------------------------------------"
	@echo "  複数ターミナルで同時実行可能:"
	@echo ""
	@echo "    ターミナル1: make run SIM_ID=1"
	@echo "    ターミナル2: make run SIM_ID=2"
	@echo "    ターミナル3: make run SIM_ID=3"
	@echo ""
	@echo "  各SIM_IDのリソース割り当て:"
	@echo "    SIM_ID  Redisポート  結果出力先              ログ出力先"
	@echo "    ------  ----------  ----------------------  ----------------"
	@echo "    1       6379        src/result/sim_1/       src/log/sim_1/"
	@echo "    2       6380        src/result/sim_2/       src/log/sim_2/"
	@echo "    N       6378+N      src/result/sim_N/       src/log/sim_N/"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【分析ツール】"
	@echo "-------------------------------------------------------------------------------"
	@echo ""
	@echo "  ■ パラメータ説明"
	@echo "    SIM_ID    シミュレーションID（必須）"
	@echo "    METHOD    経路探索手法（デフォルト: Bisectional）"
	@echo "    Y_MAX     混雑率グラフのY軸最大値（省略時は自動計算）"
	@echo "    Y_INTERVAL 混雑率グラフのY軸間隔（省略時は自動計算）"
	@echo ""
	@echo "    ※ 重要: シミュレーション時に選択した手法をMETHODに指定してください"
	@echo "      - PS         ... Physarum Solver"
	@echo "      - EPS        ... Extended Physarum Solver"
	@echo "      - Bisectional ... Bisectional PG-EPS（デフォルト）"
	@echo "      - PGEPS      ... Step Controlled PG-EPS"
	@echo ""
	@echo "  ■ コマンド一覧"
	@echo "    make extract-links SIM_ID=N [METHOD=X]    リンク別CSVファイル抽出"
	@echo "    make plot-congestion SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N]  混雑率グラフ生成"
	@echo "    make plot-top-load SIM_ID=N [METHOD=X]    最大負荷率Top10リンクのグラフ生成"
	@echo "    make heatmap-all SIM_ID=N [METHOD=X]      全スナップショットのヒートマップ生成"
	@echo "    make heatmap-video SIM_ID=N [METHOD=X]    ヒートマップ動画生成"
	@echo "    make plot-link SIM_ID=N FROM=X TO=Y       リンク別load_rateグラフ生成"
	@echo "    make plot-topology                        トポロジ描画"
	@echo "    make analyze-exceeded SIM_ID=N [METHOD=X] 容量超過率分析"
	@echo ""
	@echo "  ■ 使用例"
	@echo ""
	@echo "    # SIM_ID=1でBisectionalを使用した場合（METHODはデフォルトなので省略可）"
	@echo "    make extract-links SIM_ID=1"
	@echo "    make plot-congestion SIM_ID=1"
	@echo "      → 入力: src/result/sim_1/large_scale/Bisectional/link_status/"
	@echo "      → 出力: output/sim_1/graphs/"
	@echo ""
	@echo "    # SIM_ID=2でPSを使用した場合（METHODの指定が必要）"
	@echo "    make extract-links SIM_ID=2 METHOD=PS"
	@echo "    make plot-congestion SIM_ID=2 METHOD=PS"
	@echo "      → 入力: src/result/sim_2/large_scale/PS/link_status/"
	@echo "      → 出力: output/sim_2/graphs/"
	@echo ""
	@echo "    # 特定リンクのload_rateグラフを生成"
	@echo "    make plot-link SIM_ID=1 METHOD=PS FROM=117 TO=123"
	@echo "      → 出力: output/sim_1/graphs/link_load_117_123.png"
	@echo ""
	@echo "    # 最大負荷率Top10のリンクをグラフ化"
	@echo "    make plot-top-load SIM_ID=1 METHOD=PS"
	@echo "      → 出力: output/sim_1/graphs/top10_max_load_links.png"
	@echo ""
	@echo "    # Top20にする場合"
	@echo "    make plot-top-load SIM_ID=1 METHOD=PS TOP_N=20"
	@echo ""
	@echo "    # 混雑率グラフのY軸最大値を100%、間隔を20%に指定"
	@echo "    make plot-congestion SIM_ID=1 Y_MAX=100 Y_INTERVAL=20"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【Dockerコンテナモード（プロセス分離）】"
	@echo "-------------------------------------------------------------------------------"
	@echo "  make docker-run SIM_ID=N       コンテナモードでシミュレーション実行"
	@echo "  make docker-build              全Dockerイメージをビルド"
	@echo "  make docker-down SIM_ID=N      SIM_ID=N のコンテナを停止"
	@echo "  make docker-down-all           全SIM_IDのコンテナを停止"
	@echo "  make docker-logs SIM_ID=N      SIM_ID=N のログを表示"
	@echo ""
	@echo "  並列実行:"
	@echo "    ターミナル1: make docker-run SIM_ID=1"
	@echo "    ターミナル2: make docker-run SIM_ID=2"
	@echo ""
	@echo "  各SIM_IDのリソース割り当て:"
	@echo "    SIM_ID  Redisポート  Commander      結果出力先"
	@echo "    ------  ----------  ------------   ----------------------"
	@echo "    1       6379        localhost:8081  src/result/sim_1/"
	@echo "    2       6380        localhost:8082  src/result/sim_2/"
	@echo "    N       6378+N      localhost:808N  src/result/sim_N/"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【ベンチマーク実験】"
	@echo "-------------------------------------------------------------------------------"
	@echo "  make run-bench1 [SIM_ID=N]"
	@echo "    事前生成した1時間分の全イベントを処理するwall-clock時間を計測"
	@echo "    起動後、標準入力で倍速・ワーカーモードを選択"
	@echo ""
	@echo "  make docker-run-bench1 [SIM_ID=N]"
	@echo "    Docker コンテナモードでbench1を実行 (Redisモード固定)"
	@echo "    起動後、標準入力で倍速を選択"
	@echo ""
	@echo "  結果CSV: src/result/sim_N/bench1_result.csv"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【管理コマンド】"
	@echo "-------------------------------------------------------------------------------"
	@echo "  make status       起動中のRedisコンテナを確認"
	@echo "  make stop-all     全シミュレーションを停止"
	@echo "  make compile      プロジェクトをコンパイル"
	@echo "  make clean        ビルド成果物をクリーンアップ"
	@echo "  make redis-clear  SIM_ID=1用Redisデータをクリア"
	@echo "  make up             SIM_ID=1用Redisを手動起動"
	@echo "  make down           SIM_ID=1用Redisを停止"
	@echo "  make down-sim SIM_ID=N  SIM_ID=N用Redisを停止"
	@echo "  make down-debug     デバッグ用Redis(uav-redis-debug)を停止"
	@echo "  make down-all       全シミュレータ＋全Redisを停止"
	@echo "  make docker-down-all  全Dockerコンテナを停止"
	@echo ""
	@echo "-------------------------------------------------------------------------------"
	@echo "【ディレクトリ構造】"
	@echo "-------------------------------------------------------------------------------"
	@echo "  src/result/sim_N/large_scale/[METHOD]/"
	@echo "    ├── client/           クライアント情報"
	@echo "    ├── time/             飛行時間記録"
	@echo "    ├── link_status/      リンク状態記録"
	@echo "    │   ├── link_status.csv"
	@echo "    │   ├── congestion_rate.csv"
	@echo "    │   └── links/        リンク別CSV（extract-links実行後）"
	@echo "    └── snapshot/         スナップショット"
	@echo ""
	@echo "  output/sim_N/"
	@echo "    ├── graphs/           グラフ出力"
	@echo "    ├── heatmap/          ヒートマップ出力"
	@echo "    └── videos/           動画出力"
	@echo ""

# =============================================================================
# 分析ツール設定
# =============================================================================

# Python仮想環境
VENV := .venv
PYTHON := $(VENV)/bin/python3

# デフォルトの経路探索手法
METHOD := Bisectional
Y_MAX :=
Y_INTERVAL :=

# デフォルトのパス設定（SIM_ID対応）
# 使用例: make plot-congestion SIM_ID=2 METHOD=PGEPS
TOPOLOGY := config/topology/koriyama_topology.txt
RESULT_DIR := $(RESULT_DIR_SIM)/large_scale/$(METHOD)
SNAPSHOT_DIR := $(RESULT_DIR)/snapshot
LINK_STATUS := $(RESULT_DIR)/link_status/link_status.csv
OUTPUT_DIR := output/sim_$(SIM_ID)

# RESULT_DIRからサーチャー名を動的に取得
SEARCHER_NAME := $(METHOD)

# Python仮想環境のセットアップ
venv-setup:
	@echo "Python仮想環境をセットアップします..."
	@if [ ! -d "$(VENV)" ]; then \
		python3 -m venv $(VENV); \
		$(VENV)/bin/pip install --upgrade pip --quiet; \
		$(VENV)/bin/pip install matplotlib networkx pandas fastapi "uvicorn[standard]" redis --quiet; \
		echo "✓ 仮想環境を作成しました: $(VENV)"; \
	else \
		$(VENV)/bin/pip install fastapi "uvicorn[standard]" redis --quiet 2>/dev/null || true; \
		echo "✓ 仮想環境は既に存在します: $(VENV)"; \
	fi

# 単一スナップショットのヒートマップ生成
# Usage: make heatmap SNAPSHOT=path/to/snapshot.csv [SEARCHER_NAME=name]
heatmap: venv-setup
	@if [ -z "$(SNAPSHOT)" ]; then \
		echo "Error: SNAPSHOTを指定してください"; \
		echo "Usage: make heatmap SNAPSHOT=path/to/snapshot.csv"; \
		exit 1; \
	fi
	@SEARCHER=$$(echo "$(SNAPSHOT)" | sed -n 's|.*large_scale/\([^/]*\)/snapshot.*|\1|p'); \
	if [ -z "$$SEARCHER" ]; then SEARCHER="$(SEARCHER_NAME)"; fi; \
	mkdir -p $(OUTPUT_DIR)/heatmap/$$SEARCHER; \
	echo "ヒートマップを生成します: $(SNAPSHOT)"; \
	$(PYTHON) scripts/plot_congestion_heatmap.py $(TOPOLOGY) $(SNAPSHOT) $(OUTPUT_DIR)/heatmap/$$SEARCHER/; \
	echo "✓ ヒートマップを生成しました"

# 全スナップショットのヒートマップ一括生成
# Usage: make heatmap-all SIM_ID=N [METHOD=X]
heatmap-all: venv-setup
	@echo "全スナップショットのヒートマップを生成します..."
	@echo "  入力: $(SNAPSHOT_DIR)/"
	@echo "  出力: $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)/"
	@if [ ! -d "$(SNAPSHOT_DIR)" ]; then \
		echo ""; \
		echo "Error: スナップショットディレクトリが見つかりません"; \
		echo "       $(SNAPSHOT_DIR)"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)
	$(PYTHON) scripts/plot_congestion_heatmap.py $(TOPOLOGY) $(SNAPSHOT_DIR) $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME) --all
	@echo "✓ 全ヒートマップを生成しました: $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)/"

# リンク別CSVファイル抽出
# Usage: make extract-links SIM_ID=N [METHOD=X]
extract-links:
	@echo "リンク別CSVファイルを抽出します..."
	@echo "  入力ファイル: $(LINK_STATUS)"
	@if [ ! -f "$(LINK_STATUS)" ]; then \
		echo ""; \
		echo "Error: link_status.csv が見つかりません"; \
		echo "       $(LINK_STATUS)"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo "     (PS, EPS, Bisectional, PGEPS のいずれかを METHOD= で指定)"; \
		echo ""; \
		exit 1; \
	fi
	python3 scripts/extract_links.py $(LINK_STATUS)
	@echo "✓ リンク別ファイルを抽出しました"
	@echo "  出力: $(RESULT_DIR)/link_status/links/"

# 平均飛行ステータス集計（出力先指定版）
# Usage: make aggregate-flight-to SIM_ID=N [METHOD=X] OUTPUT_SIM=M
#
# 例: make aggregate-flight-to SIM_ID=1 METHOD=PS OUTPUT_SIM=1
#     → 入力: src/result/sim_1/large_scale/PS/time/
#     → 出力: src/result/sim_1/time/ave_flightStatus.csv
#
# 例: make aggregate-flight-to SIM_ID=2 METHOD=Bisectional OUTPUT_SIM=2
#     → 入力: src/result/sim_2/large_scale/Bisectional/time/
#     → 出力: src/result/sim_2/time/ave_flightStatus.csv
OUTPUT_SIM := $(SIM_ID)
OUTPUT_SIM_DIR := src/result/sim_$(OUTPUT_SIM)
aggregate-flight-to:
	@echo "平均飛行ステータスを集計します..."
	@echo "  入力: $(RESULT_DIR)/time/"
	@echo "  出力: $(OUTPUT_SIM_DIR)/time/ave_flightStatus.csv"
	@if [ ! -d "$(RESULT_DIR)/time" ]; then \
		echo ""; \
		echo "Error: timeディレクトリが見つかりません"; \
		echo "       $(RESULT_DIR)/time/"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_SIM_DIR)/time
	python3 scripts/aggregate_flight_status.py $(RESULT_DIR) --output $(OUTPUT_SIM_DIR)
	@echo "✓ 平均飛行ステータスを出力しました: $(OUTPUT_SIM_DIR)/time/ave_flightStatus.csv"

# 容量超過率分析
# Usage: make analyze-exceeded SIM_ID=N [METHOD=X]
#
# 経路探索結果が容量を超過した割合を分析する
# 判定基準: flightStayingTime > 0 のUAVが1台でも存在するクライアント
#
# 例: make analyze-exceeded SIM_ID=1 METHOD=PS
#     → 入力: src/result/sim_1/large_scale/PS/time/
#     → 出力: src/result/sim_1/large_scale/PS/capacity_exceeded.csv
analyze-exceeded:
	@echo "容量超過率を分析します..."
	@echo "  入力: $(RESULT_DIR)/time/"
	@if [ ! -d "$(RESULT_DIR)/time" ]; then \
		echo ""; \
		echo "Error: timeディレクトリが見つかりません"; \
		echo "       $(RESULT_DIR)/time/"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	python3 scripts/analyze_capacity_exceeded.py $(RESULT_DIR)
	@echo "✓ 容量超過率を出力しました: $(RESULT_DIR)/capacity_exceeded.csv"

# 混雑率グラフ生成
# Usage: make plot-congestion SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N]
plot-congestion: venv-setup
	@echo "混雑率グラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/congestion_rate.csv"
	@if [ ! -f "$(RESULT_DIR)/link_status/congestion_rate.csv" ]; then \
		echo ""; \
		echo "Error: congestion_rate.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/congestion_rate.csv"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_congestion_rate.py $(RESULT_DIR) $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL)
	@echo "✓ 混雑率グラフを生成しました: $(OUTPUT_DIR)/graphs/"

# ヒートマップ動画生成
# Usage: make heatmap-video SIM_ID=N [METHOD=X] [FPS=2]
FPS := 2
heatmap-video: venv-setup
	@echo "ヒートマップ動画を生成します..."
	@echo "  入力: $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)/"
	@echo "  FPS: $(FPS)"
	@if [ ! -d "$(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)" ]; then \
		echo ""; \
		echo "Error: ヒートマップディレクトリが見つかりません"; \
		echo "       $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME)/"; \
		echo ""; \
		echo "先に heatmap-all を実行してヒートマップを生成してください:"; \
		echo "  make heatmap-all SIM_ID=$(SIM_ID) METHOD=$(METHOD)"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/videos
	$(PYTHON) scripts/create_heatmap_video.py $(OUTPUT_DIR)/heatmap/$(SEARCHER_NAME) $(OUTPUT_DIR)/videos/heatmap_$(SEARCHER_NAME).mp4 $(FPS)
	@echo "✓ ヒートマップ動画を生成しました: $(OUTPUT_DIR)/videos/heatmap_$(SEARCHER_NAME).mp4"

# リンク別load_rateグラフ生成
# Usage: make plot-link SIM_ID=N [METHOD=X] FROM=X TO=Y
FROM := 0
TO := 1
plot-link: venv-setup
	@echo "リンク別load_rateグラフを生成します..."
	@echo "  リンク: $(FROM) → $(TO)"
	@echo "  入力: $(RESULT_DIR)/link_status/links/"
	@if [ ! -d "$(RESULT_DIR)/link_status/links" ]; then \
		echo ""; \
		echo "Error: リンク別CSVディレクトリが見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/links/"; \
		echo ""; \
		echo "先に extract-links を実行してください:"; \
		echo "  make extract-links SIM_ID=$(SIM_ID) METHOD=$(METHOD)"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_link_load.py $(RESULT_DIR)/link_status/links $(OUTPUT_DIR)/graphs $(FROM) $(TO)
	@echo "✓ リンク別グラフを生成しました: $(OUTPUT_DIR)/graphs/link_load_$(FROM)_$(TO).png"

# 最大負荷率Top Nリンクのグラフ生成
# Usage: make plot-top-load SIM_ID=N [METHOD=X] [TOP_N=10]
TOP_N := 10
plot-top-load: venv-setup
	@echo "最大負荷率 Top $(TOP_N) リンクのグラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/links/_summary.csv"
	@if [ ! -f "$(RESULT_DIR)/link_status/links/_summary.csv" ]; then \
		echo ""; \
		echo "Error: _summary.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/links/_summary.csv"; \
		echo ""; \
		echo "先に extract-links を実行してください:"; \
		echo "  make extract-links SIM_ID=$(SIM_ID) METHOD=$(METHOD)"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_top_load_links.py $(RESULT_DIR)/link_status/links/_summary.csv $(OUTPUT_DIR)/graphs $(TOP_N)
	@echo "✓ グラフを生成しました: $(OUTPUT_DIR)/graphs/top$(TOP_N)_max_load_links.png"

# 全リンクの最大負荷率ランキンググラフ生成
# Usage: make plot-load-ranking SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N] [LOG_SCALE=true]
LOG_SCALE :=
plot-load-ranking: venv-setup
	@echo "全リンクの最大負荷率ランキンググラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/links/_summary.csv"
	@if [ -n "$(LOG_SCALE)" ]; then echo "  スケール: 対数"; else echo "  スケール: 線形"; fi
	@if [ ! -f "$(RESULT_DIR)/link_status/links/_summary.csv" ]; then \
		echo ""; \
		echo "Error: _summary.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/links/_summary.csv"; \
		echo ""; \
		echo "先に extract-links を実行してください:"; \
		echo "  make extract-links SIM_ID=$(SIM_ID) METHOD=$(METHOD)"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_load_ranking.py $(RESULT_DIR)/link_status/links/_summary.csv $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL) $(if $(LOG_SCALE),--log,)
	@if [ -n "$(LOG_SCALE)" ]; then \
		echo "✓ グラフを生成しました: $(OUTPUT_DIR)/graphs/load_ranking_log.png"; \
	else \
		echo "✓ グラフを生成しました: $(OUTPUT_DIR)/graphs/load_ranking.png"; \
	fi

# 全UAVのflightTime累積分布グラフ生成
# Usage: make plot-flight-cdf SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N]
plot-flight-cdf: venv-setup
	@echo "飛行時間累積分布グラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/time/"
	@if [ ! -d "$(RESULT_DIR)/time" ]; then \
		echo ""; \
		echo "Error: timeディレクトリが見つかりません"; \
		echo "       $(RESULT_DIR)/time/"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_flight_time_cdf.py $(RESULT_DIR)/time $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL)
	@echo "✓ グラフを生成しました: $(OUTPUT_DIR)/graphs/flight_time_cdf.png"

# トポロジ描画（ノード番号なし）
# Usage: make plot-topology [TOPOLOGY=path/to/topology.txt]
plot-topology: venv-setup
	@echo "トポロジを描画します..."
	@echo "  入力: $(TOPOLOGY)"
	@mkdir -p $(OUTPUT_DIR)
	$(PYTHON) scripts/plot_topology.py $(TOPOLOGY) $(OUTPUT_DIR)/topology_$(notdir $(basename $(TOPOLOGY))).png --simple
	@echo "✓ トポロジを描画しました: $(OUTPUT_DIR)/topology_$(notdir $(basename $(TOPOLOGY))).png"

# トポロジ描画（ノード番号あり）
# Usage: make plot-topology-labels [TOPOLOGY=path/to/topology.txt]
plot-topology-labels: venv-setup
	@echo "トポロジを描画します（ノード番号付き）..."
	@echo "  入力: $(TOPOLOGY)"
	@mkdir -p $(OUTPUT_DIR)
	$(PYTHON) scripts/plot_topology.py $(TOPOLOGY) $(OUTPUT_DIR)/topology_$(notdir $(basename $(TOPOLOGY)))_labels.png --simple --show-labels
	@echo "✓ トポロジを描画しました: $(OUTPUT_DIR)/topology_$(notdir $(basename $(TOPOLOGY)))_labels.png"

# 経路探索手法比較グラフ生成（積み上げ棒グラフ）
# Usage: make plot-method-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 2)
#   - 各グループの経路探索手法名 (例: Bisectional, PS)
#   - 各グループ内の要素数 (例: 3 → λ=1.0, 1.5, 2.0)
#   - 各要素のλ値とsim番号
#   - 出力ファイル名 (デフォルト: output/method_comparison.png)
#
# 例:
#   グループ1: Bisectional
#     - λ=1.0 (sim_1)
#     - λ=1.5 (sim_2)
#     - λ=2.0 (sim_3)
#   グループ2: PS
#     - λ=1.0 (sim_4)
#     - λ=1.5 (sim_5)
#     - λ=2.0 (sim_6)
#
# データソース: src/result/sim_X/large_scale/{手法名}/time/ave_flightStatus.csv
# 出力先: output/ (デフォルト)
plot-method-comparison: venv-setup
	@echo "経路探索手法比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_method_comparison.py
	@echo "✓ グラフ生成完了"


# 経路探索手法比較グラフ生成（積み上げ棒グラフ）
# Usage: make plot-method-comparison-jp

# データソース: src/result/sim_X/large_scale/{手法名}/time/ave_flightStatus.csv
# 出力先: output/ (デフォルト)

plot-method-comparison-jp: venv-setup
	@echo "経路探索手法比較グラフ(日本語版)を生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_method_comparison_jp.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# CDF比較グラフ生成（複数手法比較）
# =============================================================================

# flightTime CDF比較グラフ生成
# Usage: make plot-flight-cdf-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - X軸の最大値・間隔 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/flight_time_cdf_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-flight-cdf-comparison: venv-setup
	@echo "flightTime CDF比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_flight_time_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# realFlightTime CDF比較グラフ生成
# Usage: make plot-real-flight-cdf-comparison
#
# 対話的入力形式はplot-flight-cdf-comparisonと同様
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-real-flight-cdf-comparison: venv-setup
	@echo "realFlightTime CDF比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_real_flight_time_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# 飛行前待機時間 CDF比較グラフ生成
# Usage: make plot-preflight-wait-cdf-comparison
#
# 飛行前待機時間 = pathWaitTime + flightStayingTime
# 対話的入力形式はplot-flight-cdf-comparisonと同様
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-preflight-wait-cdf-comparison: venv-setup
	@echo "飛行前待機時間 CDF比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_preflight_wait_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# 飛行中待機時間 CDF比較グラフ生成
# Usage: make plot-inflight-wait-cdf-comparison
#
# 飛行中待機時間 = waitingTime（飛行中にリンク混雑等で待機した時間）
# 対話的入力形式はplot-flight-cdf-comparisonと同様
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-inflight-wait-cdf-comparison: venv-setup
	@echo "飛行中待機時間 CDF比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_inflight_wait_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# distance CDF比較グラフ生成
# Usage: make plot-distance-cdf-comparison
#
# 対話的入力形式はplot-flight-cdf-comparisonと同様
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-distance-cdf-comparison: venv-setup
	@echo "distance CDF比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_distance_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# 容量超過経路割り当て率 比較グラフ生成
# Usage: make plot-exceeded-rate-comparison
#
# 対話的に以下を入力:
#   - λの種類数 (例: 3)
#   - 各λの値 (例: 1.0, 1.5, 2.0)
#   - 経路探索手法の数 (例: 4)
#   - 各手法の表示名・ディレクトリ名
#   - 各λ×手法のsim番号
#   - Y軸の最大値・間隔 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/exceeded_rate_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/capacity_exceeded.csv
plot-exceeded-rate-comparison: venv-setup
	@echo "容量超過経路割り当て率 比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_exceeded_rate_comparison.py
	@echo "✓ グラフ生成完了"

# 容量超過経路割り当て率 比較グラフ生成（日本語版）
# Usage: make plot-exceeded-rate-comparison-jp
#
# 対話的入力形式はplot-exceeded-rate-comparisonと同様
# 縦軸ラベルが日本語表記になります
# データソース: src/result/sim_X/large_scale/{手法名}/capacity_exceeded.csv
plot-exceeded-rate-comparison-jp: venv-setup
	@echo "容量超過経路割り当て率 比較グラフ（日本語版）を生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_exceeded_rate_comparison_jp.py
	@echo "✓ グラフ生成完了"

# 最大負荷率ランキング比較グラフ生成（複数手法）
# Usage: make plot-load-ranking-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - Y軸スケール: 1=線形 / 2=対数
#   - X軸最大値・Y軸最大値・Y軸間隔 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/load_ranking_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-load-ranking-comparison: venv-setup
	@echo "最大負荷率ランキング比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_load_ranking_comparison.py
	@echo "✓ グラフ生成完了"

# 最大負荷率 CDF 比較グラフ生成（複数手法）
# Usage: make plot-load-cdf-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - 出力ファイル名 (デフォルト: output/load_cdf_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-load-cdf-comparison: venv-setup
	@echo "最大負荷率 CDF 比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_load_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# SelectionRate CDF 比較グラフ生成（複数手法 × 複数λ）
# Usage: make plot-selection-rate-cdf
#
# 対話的に以下を入力:
#   - λの種類数・各λ値 (例: 3 → 1.5, 2.0, 2.5)
#   - 手法数・各手法の表示名・ディレクトリ名
#   - 各手法 × 各λ の sim番号
#   - X軸最大値 [%] (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/selection_rate_cdf_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-selection-rate-cdf: venv-setup
	@echo "SelectionRate CDF 比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_selection_rate_cdf_comparison.py
	@echo "✓ グラフ生成完了"

# SelectionRate Gini係数比較グラフ生成
# Usage: make plot-selection-gini
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-selection-gini: venv-setup
	@echo "SelectionRate Gini係数比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_selection_gini.py
	@echo "✓ グラフ生成完了"

# SelectionRate 箱ひげ図比較グラフ生成
# Usage: make plot-selection-boxplot
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-selection-boxplot: venv-setup
	@echo "SelectionRate 箱ひげ図比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_selection_boxplot.py
	@echo "✓ グラフ生成完了"

# SelectionRate 上位k%リンク占有率比較グラフ生成
# Usage: make plot-selection-top-share
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/links/_summary.csv
# ※ 先に make extract-links SIM_ID=N METHOD=X を実行してください
plot-selection-top-share: venv-setup
	@echo "SelectionRate 上位k%リンク占有率比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_selection_top_share.py
	@echo "✓ グラフ生成完了"

# 同一リンク 負荷率遷移 比較グラフ生成（複数手法）
# Usage: make plot-link-load-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - FROM / TO ノード番号 (例: 117 / 123)
#   - 集計間隔 (秒) [デフォルト: 300]
#   - Y軸スケール: 1=線形 / 2=対数
#   - X軸最大値・Y軸最大値・Y軸間隔 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/link_load_comparison_{FROM}_{TO}.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/link_status.csv
plot-link-load-comparison: venv-setup
	@echo "同一リンク 負荷率遷移 比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_link_load_comparison.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# イテレーション遷移グラフ生成
# =============================================================================

# 圧力・フローのイテレーション遷移グラフ生成
# Usage: make plot-iteration FLOW_FILE=<path> PRESSURE_FILE=<path> [X_MAX=N] [X_INTERVAL=N] [Y_MAX_FLOW=N] [Y_INTERVAL_FLOW=N] [Y_MAX_PRESSURE=N] [Y_INTERVAL_PRESSURE=N]
#
# 例:
#   make plot-iteration \
#     FLOW_FILE=src/result/mode1-1_G1/small_scale/Bisectional/iteration/flow/client1/iteration_flow.txt \
#     PRESSURE_FILE=src/result/mode1-1_G1/small_scale/Bisectional/iteration/sourcePressure/client1/iteration_source_pressure.txt
#
#   make plot-iteration \
#     FLOW_FILE=src/result/mode1-1_G1/small_scale/Bisectional/iteration/flow/client1/iteration_flow.txt \
#     PRESSURE_FILE=src/result/mode1-1_G1/small_scale/Bisectional/iteration/sourcePressure/client1/iteration_source_pressure.txt \
#     X_MAX=500 X_INTERVAL=100 Y_MAX_FLOW=60 Y_INTERVAL_FLOW=10 Y_MAX_PRESSURE=200 Y_INTERVAL_PRESSURE=50
#
# 出力先: FLOW_FILEから3階層上のディレクトリ（iterationディレクトリ直下）
plot-iteration: venv-setup
	$(PYTHON) scripts/plot_iteration_transition.py
	@echo "✓ イテレーション遷移グラフを生成しました"

# =============================================================================
# 待機UAV数グラフ生成
# =============================================================================

# 空域全体の待機UAV数時系列グラフ生成
# Usage: make plot-waiting SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N] [LOG_SCALE=true] [BIN_S=N]
plot-waiting: venv-setup
	@echo "待機UAV数グラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/link_status.csv"
	@if [ -n "$(LOG_SCALE)" ]; then echo "  スケール: 対数"; else echo "  スケール: 線形"; fi
	@if [ ! -f "$(RESULT_DIR)/link_status/link_status.csv" ]; then \
		echo ""; \
		echo "Error: link_status.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/link_status.csv"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_total_waiting.py $(RESULT_DIR) $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL) $(if $(LOG_SCALE),--log,) $(if $(BIN_S),--bin $(BIN_S),)
	@echo "✓ 待機UAV数グラフを生成しました: $(OUTPUT_DIR)/graphs/"

# 待機UAV数 時系列比較グラフ生成（複数手法）
# Usage: make plot-waiting-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - Y軸スケール: 1=線形 / 2=対数
#   - X軸最大値・間隔 (空欄で自動)
#   - 線形: Y軸最大値・間隔 (空欄で自動)
#   - 対数: Y軸下限値・最大値 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/total_waiting_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/link_status.csv
plot-waiting-comparison: venv-setup
	@echo "待機UAV数 時系列比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_total_waiting_comparison.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# 飛行中UAV数グラフ生成
# =============================================================================

# 空域全体の飛行中UAV数時系列グラフ生成
# Usage: make plot-flying SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N] [LOG_SCALE=true] [BIN_S=N]
plot-flying: venv-setup
	@echo "飛行中UAV数グラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/link_status.csv"
	@if [ -n "$(LOG_SCALE)" ]; then echo "  スケール: 対数"; else echo "  スケール: 線形"; fi
	@if [ ! -f "$(RESULT_DIR)/link_status/link_status.csv" ]; then \
		echo ""; \
		echo "Error: link_status.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/link_status.csv"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_total_flying.py $(RESULT_DIR) $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL) $(if $(LOG_SCALE),--log,) $(if $(BIN_S),--bin $(BIN_S),)
	@echo "✓ 飛行中UAV数グラフを生成しました: $(OUTPUT_DIR)/graphs/"

# 飛行中UAV数 時系列比較グラフ生成（複数手法）
# Usage: make plot-flying-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - 集計間隔 (秒) [デフォルト: 300]
#   - Y軸スケール: 1=線形 / 2=対数
#   - X軸最大値・間隔 (空欄で自動)
#   - 線形: Y軸最大値・間隔 (空欄で自動)
#   - 対数: Y軸下限値・最大値 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/total_flying_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/link_status.csv
plot-flying-comparison: venv-setup
	@echo "飛行中UAV数 時系列比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_total_flying_comparison.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# 総UAV数グラフ生成
# =============================================================================

# 空域全体の総UAV数時系列グラフ生成（飛行中 + 飛行中待機 + 飛行前待機）
# Usage: make plot-uav SIM_ID=N [METHOD=X] [Y_MAX=N] [Y_INTERVAL=N] [LOG_SCALE=true] [BIN_S=N]
plot-uav: venv-setup
	@echo "総UAV数グラフを生成します..."
	@echo "  入力: $(RESULT_DIR)/link_status/link_status.csv"
	@if [ -n "$(LOG_SCALE)" ]; then echo "  スケール: 対数"; else echo "  スケール: 線形"; fi
	@if [ ! -f "$(RESULT_DIR)/link_status/link_status.csv" ]; then \
		echo ""; \
		echo "Error: link_status.csv が見つかりません"; \
		echo "       $(RESULT_DIR)/link_status/link_status.csv"; \
		echo ""; \
		echo "確認事項:"; \
		echo "  1. SIM_ID=$(SIM_ID) でシミュレーションを実行しましたか？"; \
		echo "  2. シミュレーション時に選択した手法は $(METHOD) ですか？"; \
		echo ""; \
		exit 1; \
	fi
	@mkdir -p $(OUTPUT_DIR)/graphs
	$(PYTHON) scripts/plot_total_uav.py $(RESULT_DIR) $(OUTPUT_DIR)/graphs $(Y_MAX) $(Y_INTERVAL) $(if $(LOG_SCALE),--log,) $(if $(BIN_S),--bin $(BIN_S),)
	@echo "✓ 総UAV数グラフを生成しました: $(OUTPUT_DIR)/graphs/"

# 総UAV数 時系列比較グラフ生成（複数手法）
# Usage: make plot-uav-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 3)
#   - 各グループの表示名 (例: PG-EPS)
#   - 各グループのディレクトリ名 (例: Bisectional)
#   - 各グループのsim番号 (例: 1)
#   - 集計間隔 (秒) [デフォルト: 300]
#   - Y軸スケール: 1=線形 / 2=対数
#   - X軸最大値・間隔 (空欄で自動)
#   - 線形: Y軸最大値・間隔 (空欄で自動)
#   - 対数: Y軸下限値・最大値 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/total_uav_comparison.png)
#
# データソース: src/result/sim_X/large_scale/{手法名}/link_status/link_status.csv
plot-uav-comparison: venv-setup
	@echo "総UAV数 時系列比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_total_uav_comparison.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# トポロジ生成
# =============================================================================

# 中規模トポロジ生成
# Usage: make generate-topology NODES=N [SEED=S] [RADIUS=R] [PROB=P] [SCALE=M] [CAPACITY=C] [OUTPUT=path]
#
# パラメータ:
#   NODES      ノード数（必須）
#   SEED       乱数シード（デフォルト: 42）
#   RADIUS     接続距離閾値 0.0-1.0（デフォルト: 自動、ノード数から算出）
#   PROB       閾値内辺追加確率 0.0-1.0（デフォルト: 0.5）
#   SCALE      スケールファクタ m/unit（デフォルト: 1000）
#   CAPACITY   リンク容量（デフォルト: 10）
#   OUTPUT     出力ファイルパス（デフォルト: config/topology/medium_{N}nodes.txt）
#
# 例:
#   make generate-topology NODES=30
#   make generate-topology NODES=50 SEED=123 RADIUS=0.25 PROB=0.6
#   make generate-topology NODES=100 CAPACITY=8
TOPOLOGY_SEED     := 42
TOPOLOGY_PROB     := 0.5
TOPOLOGY_SCALE    := 1000
TOPOLOGY_CAPACITY := 10
TOPOLOGY_RADIUS   :=
TOPOLOGY_OUTPUT   :=

generate-topology: venv-setup
	@if [ -z "$(NODES)" ]; then \
		echo ""; \
		echo "Error: NODES を指定してください"; \
		echo "Usage: make generate-topology NODES=N"; \
		echo ""; \
		echo "例:"; \
		echo "  make generate-topology NODES=30"; \
		echo "  make generate-topology NODES=50 SEED=123 RADIUS=0.25 PROB=0.6"; \
		echo "  make generate-topology NODES=100 CAPACITY=8"; \
		echo ""; \
		exit 1; \
	fi
	$(PYTHON) scripts/generate_topology.py \
		--nodes $(NODES) \
		--seed $(TOPOLOGY_SEED) \
		--prob $(TOPOLOGY_PROB) \
		--scale $(TOPOLOGY_SCALE) \
		--capacity $(TOPOLOGY_CAPACITY) \
		$(if $(TOPOLOGY_RADIUS),--radius $(TOPOLOGY_RADIUS),) \
		$(if $(TOPOLOGY_OUTPUT),--output $(TOPOLOGY_OUTPUT),)
	@echo "✓ トポロジを生成しました"

# =============================================================================
# ポーリングラグ比較グラフ生成
# =============================================================================

# ポーリングラグ比較グラフ生成（複数グループ対話入力）
# Usage: make plot-lag-comparison
#
# 対話的に以下を入力:
#   - グループ数 (例: 8)
#   - 各グループの表示名 (例: "Redis λ=10s")
#   - 各グループのディレクトリ名 (例: Dijkstra)
#   - 各グループのsim番号 (例: 1)
#   - X軸 最大値・間隔 (空欄で自動)
#   - 出力ファイル名 (デフォルト: output/lag_comparison.png)
#
# 生成ファイル:
#   - lag_comparison.png/pdf      : lag CDF比較グラフ
#   - lag_comparison_vs_links.png : lag vs 経路リンク数 散布図
#   - lag_comparison_stats.csv    : 統計サマリCSV (mean, median, p95, ...)
#
# 【ラグの定義】
#   lag = realFlightTime - distance / speed
#   Redis       : lag ≈ 0 (イベント駆動)
#   MemoryPolling: lag ∈ [0, K × polling_interval]  (K = 経路リンク数)
#
# データソース: src/result/sim_X/large_scale/{手法名}/time/client*/flight_times.csv
plot-lag-comparison: venv-setup
	@echo "ポーリングラグ比較グラフを生成します..."
	@mkdir -p output
	$(PYTHON) scripts/plot_lag_comparison.py
	@echo "✓ グラフ生成完了"

# =============================================================================
# ベンチマーク実験
# =============================================================================
# bench1: イベント処理スループット計測
#   事前生成した1時間分の全イベントを処理し終えるまでのwall-clock時間を計測する。
#   ドレイン（飛行中UAVの完了待ち）は行わない。
#   起動後、標準入力で倍速・ワーカーモードを対話的に選択する。
#
# 使用例:
#   make run-bench1 SIM_ID=1
#   make docker-run-bench1 SIM_ID=1

# bench1 ローカル実行（対話式: 倍速・ワーカーモードを標準入力で選択）
run-bench1: compile ensure-redis kill-sim
	@echo "=== ベンチマーク bench1 ==="
	@echo "  SIM_ID: $(SIM_ID)"
	@echo "  結果出力先: $(RESULT_DIR_SIM)"
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	BENCH_MODE=bench1 \
		REDIS_PORT=$(REDIS_PORT_NUM) RESULT_DIR=$(RESULT_DIR_SIM) LOG_DIR=$(LOG_DIR_SIM) SIM_ID=$(SIM_ID) \
		MAVEN_OPTS="$(JVM_OPTS)" mvn exec:java -pl operator

# bench1 Docker実行（対話式: 倍速を標準入力で選択、Redisモード固定）
docker-run-bench1:
	@echo "=== ベンチマーク bench1 (Docker) ==="
	@echo "  SIM_ID: $(SIM_ID)"
	@echo "  結果出力先: $(RESULT_DIR_SIM)"
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	$(DOCKER_COMPOSE) up -d --build redis
	@echo "Redisの起動を待機中..."
	@sleep 3
	$(DOCKER_COMPOSE) up -d --build network-manager
	@echo "network-managerの起動を待機中..."
	@sleep 2
	@echo "ベンチマーク開始..."
	$(DOCKER_COMPOSE) run --rm --build -e BENCH_MODE=bench1 operator

# =============================================================================
# Docker コンテナ化（プロセス分離モード）
# =============================================================================
# SIM_IDに基づくDockerプロジェクト設定
# SIM_ID=1 → project: uav-sim-1, Redis外部ポート: 6379, Commander: 8081
# SIM_ID=2 → project: uav-sim-2, Redis外部ポート: 6380, Commander: 8082
DOCKER_PROJECT := uav-sim-$(SIM_ID)
COMMANDER_PORT := $(shell expr 8080 + $(SIM_ID))

# docker compose共通オプション（SIM_ID別プロジェクト名 + 環境変数）
DOCKER_COMPOSE = REDIS_EXTERNAL_PORT=$(REDIS_PORT_NUM) \
	COMMANDER_PORT=$(COMMANDER_PORT) \
	HOST_RESULT_DIR=./$(RESULT_DIR_SIM) \
	HOST_LOG_DIR=./$(LOG_DIR_SIM) \
	docker compose -p $(DOCKER_PROJECT)

# 全Dockerイメージをビルド
docker-build:
	@echo "全Dockerイメージをビルドします..."
	$(DOCKER_COMPOSE) build
	@echo "✓ 全イメージビルド完了"

# コンテナモードで起動（Redis → ワーカー → operator）
# operatorはインタラクティブCUIモード
# 初回は自動でイメージをビルドする（--build）
# 使用例: make docker-run SIM_ID=2
docker-run:
	@echo "コンテナモードで起動します..."
	@echo "  SIM_ID: $(SIM_ID)"
	@echo "  Redisポート: $(REDIS_PORT_NUM)"
	@echo "  Commander: http://localhost:$(COMMANDER_PORT)"
	@echo "  結果出力先: $(RESULT_DIR_SIM)"
	@echo "  ログ出力先: $(LOG_DIR_SIM)"
	@rm -rf $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	@mkdir -p $(RESULT_DIR_SIM) $(LOG_DIR_SIM)
	$(DOCKER_COMPOSE) up -d --build redis
	@echo "Redisの起動を待機中..."
	@sleep 3
	$(DOCKER_COMPOSE) up -d --build network-manager
	@echo "network-managerの起動を待機中..."
	@sleep 2
	@echo "operatorを起動します (Ctrl+C で停止)..."
	$(DOCKER_COMPOSE) run --rm --build operator

# 全コンテナを停止・削除
# 使用例: make docker-down SIM_ID=2
docker-down:
	@echo "SIM_ID=$(SIM_ID) のコンテナを停止します..."
	$(DOCKER_COMPOSE) down
	@echo "✓ 全コンテナ停止完了"

# 全SIM_IDのDockerコンテナを停止
docker-down-all:
	@echo "全DockerシミュレーションのコンテナとRedisを停止します..."
	@for project in $$(docker compose ls --format json 2>/dev/null | python3 -c "import sys,json; [print(p['Name']) for p in json.load(sys.stdin) if p['Name'].startswith('uav-sim-')]" 2>/dev/null); do \
		echo "  $$project を停止..."; \
		docker compose -p $$project down; \
	done
	@echo "✓ 全Dockerコンテナ停止完了"

# 全コンテナのログを表示
# 使用例: make docker-logs SIM_ID=2
docker-logs:
	$(DOCKER_COMPOSE) logs -f

# =============================================================================
# bench1 自動実験（3スクリプト: Redis / Mem_poll / Mem_event）
# =============================================================================
BENCH1_DIR := src/bench

# 全 bench1 スクリプトを停止
bench1-stop:
	@echo "bench1 自動実験を停止します..."
	@# 1. PIDファイル経由でスクリプトを停止
	@for name in redis mem_poll mem_event; do \
		pidfile="$(BENCH1_DIR)/.bench1_$${name}.pid"; \
		if [ -f "$$pidfile" ]; then \
			PID=$$(cat "$$pidfile"); \
			echo "  [$$name] PID $$PID を停止..."; \
			kill $$PID 2>/dev/null || true; \
			rm -f "$$pidfile"; \
		fi; \
	done
	@sleep 1
	@# 2. uav-sim- プロジェクトの全 Docker コンテナを強制停止
	@for cid in $$(docker ps -q --filter "name=uav-sim-" 2>/dev/null); do \
		echo "  Docker container $$cid を停止..."; \
		docker kill $$cid 2>/dev/null || true; \
	done
	@docker rm $$(docker ps -aq --filter "name=uav-sim-" 2>/dev/null) 2>/dev/null || true
	@# 3. bench1 関連の JVM プロセスを停止（mvn exec:java 経由の Launcher プロセス）
	@ps -eo pid,args 2>/dev/null | awk '/mvn.*exec:java.*-pl operator/ && !/awk/{print $$1}' | xargs -r kill 2>/dev/null || true
	@echo "✓ bench1 停止完了"

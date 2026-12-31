# Docker コンテナ構成

最終更新: 2026-11-03

---

## 概要

本シミュレータはDocker Composeを使用して，Redis・Operator・NetworkManagerを独立したコンテナとして実行できる．Redisを介したプロセス間通信により，Operator（経路探索・管制）とNetworkManager（飛行シミュレーション）が完全に分離された状態で動作する．

---

## コンテナ構成図

```
┌──────────────────── Docker Compose (uav-sim-N) ────────────────────┐
│                                                                     │
│  ┌─ redis ──────────────┐                                           │
│  │ redis:7.2-alpine     │                                           │
│  │ Port: 6379 (内部)    │                                           │
│  │ Memory: 256MB        │                                           │
│  │ AOF永続化            │                                           │
│  └──────────┬───────────┘                                           │
│             │ uav-network (bridge)                                  │
│      ┌──────┴──────┐                                                │
│      │             │                                                │
│  ┌───▼───────────┐ ┌▼──────────────────────┐                        │
│  │ operator      │ │ network-manager        │                       │
│  │ BoundaryCtrl  │ │ AsyncUAVWorker × 4     │                       │
│  │ (CUI対話)     │ │ FlightScheduler        │                       │
│  │ stdin/tty     │ │ WaitingUAVManager      │                       │
│  │ JVM -Xmx4g   │ │ JVM -Xmx4g             │                       │
│  └───────────────┘ └────────────────────────┘                        │
│                                                                     │
│  ┌─ redis-commander ─┐  (開発用・オプション)                         │
│  │ Port: 8081        │                                              │
│  │ Redis Web UI      │                                              │
│  └───────────────────┘                                              │
│                                                                     │
└─────────────────────────────────────────────────────────────────────┘

ホストマシン:
  - src/result/sim_N/ ←→ /app/result (volume mount)
  - src/log/sim_N/    ←→ /app/log    (volume mount)
  - config/           ←→ /app/config (volume mount, operatorのみ)
```

---

## サービス定義（docker-compose.yml）

### 1. redis

| 項目 | 値 |
|---|---|
| イメージ | `redis:7.2-alpine` |
| 内部ポート | 6379 |
| 外部ポート | `${REDIS_EXTERNAL_PORT:-6379}` |
| メモリ上限 | 256MB（`allkeys-lru` eviction） |
| 永続化 | AOF（`appendonly yes`, `appendfsync everysec`） |
| ヘルスチェック | `redis-cli ping`（5秒間隔，3秒タイムアウト，5回リトライ） |
| 再起動 | `unless-stopped` |
| データボリューム | `redis-data`（名前付きボリューム） |

### 2. operator

| 項目 | 値 |
|---|---|
| Dockerfile | `operator/Dockerfile` |
| メインクラス | `operator.BoundaryController` |
| JVM | `-Xms2g -Xmx4g` |
| 対話モード | `stdin_open: true`, `tty: true` |
| 依存 | redis（`service_healthy` 条件） |
| ボリューム | result, log, config |
| 環境変数 | `CONTAINER_MODE=true` |

Operator はインタラクティブCUIとして動作するため，`docker compose run` で起動する（`up` ではなく）．

### 3. network-manager

| 項目 | 値 |
|---|---|
| Dockerfile | `network-manager/Dockerfile` |
| メインクラス | `network_manager.worker.AsyncUAVWorker` |
| JVM | `-Xms2g -Xmx4g` |
| ワーカー数 | `WORKER_COUNT=4`（4スレッド） |
| 依存 | redis（`service_healthy` 条件） |
| 再起動 | `unless-stopped` |
| ボリューム | result, log |

NetworkManager は Operator からの指示を待つデーモンプロセスとして動作する．Redis の `BRPOP` でジョブキューを監視し，到着即処理する．

### 4. redis-commander（オプション）

| 項目 | 値 |
|---|---|
| イメージ | `rediscommander/redis-commander:latest` |
| ポート | `${COMMANDER_PORT:-8081}` |
| 用途 | Redis データのWeb UI確認（開発・デバッグ用） |

---

## Dockerfile（マルチステージビルド）

### ビルドステージ（共通パターン）

```
Stage 1: maven:3.9-eclipse-temurin-21
  ├── POM ファイルコピー（依存キャッシュ用）
  ├── mvn dependency:go-offline（キャッシュレイヤ）
  ├── ソースコードコピー
  └── mvn clean install + dependency:copy-dependencies

Stage 2: eclipse-temurin:21-jre
  ├── JAR + 依存ライブラリコピー
  ├── 結果/ログディレクトリ作成
  └── ENTRYPOINT: java -Xms2g -Xmx4g -cp ...
```

### operator/Dockerfile の特徴

- `common`, `network-manager`, `operator` の全モジュールをビルド
- `config/` ディレクトリをイメージ内にコピー（トポロジファイル等）
- network-manager JAR も classpath に含める（MemoryMode 時に参照するため）

### network-manager/Dockerfile の特徴

- `common`, `network-manager` のみビルド（operator は不要）
- `WORKER_COUNT=4` をデフォルト環境変数として設定
- config ディレクトリは不要（トポロジ参照はOperator側のみ）

---

## 起動シーケンス

`make docker-run` の実行フロー:

```
1. docker compose up -d --build redis
   → Redis コンテナ起動（ヘルスチェック完了まで待機）

2. sleep 3
   → Redis 安定化待ち

3. docker compose up -d --build network-manager
   → NetworkManager コンテナ起動
   → AsyncUAVWorker × 4 スレッドが BRPOP でジョブ待機開始

4. sleep 2
   → NetworkManager 起動完了待ち

5. docker compose run --rm --build operator
   → Operator をフォアグラウンドで対話起動
   → CUI入力（経路探索手法・シミュレーション設定等）
   → シミュレーション実行
   → 完了後に自動でコンテナ削除（--rm）
```

---

## SIM_ID 別の並列Docker実行

各 SIM_ID は独立した Docker Compose プロジェクトとして起動される:

```bash
# ターミナル1
make docker-run SIM_ID=1    # プロジェクト: uav-sim-1, Redis:6379

# ターミナル2
make docker-run SIM_ID=2    # プロジェクト: uav-sim-2, Redis:6380
```

| SIM_ID | プロジェクト名 | Redis外部ポート | Commander | 結果 | ログ |
|---|---|---|---|---|---|
| 1 | uav-sim-1 | 6379 | :8081 | src/result/sim_1/ | src/log/sim_1/ |
| 2 | uav-sim-2 | 6380 | :8082 | src/result/sim_2/ | src/log/sim_2/ |
| N | uav-sim-N | 6378+N | :808N | src/result/sim_N/ | src/log/sim_N/ |

各プロジェクトは独立したネットワーク・ボリュームを持ち，互いに干渉しない．

---

## ボリュームマウント

| ホスト | コンテナ内 | 対象 | 用途 |
|---|---|---|---|
| `src/result/sim_N/` | `/app/result` | operator, network-manager | シミュレーション結果出力 |
| `src/log/sim_N/` | `/app/log` | operator, network-manager | ログ出力 |
| `config/` | `/app/config` | operator のみ | トポロジ・設定ファイル |
| `redis-data`（named volume） | `/data` | redis | Redis永続化データ |

結果ファイルとログはホスト側にマウントされるため，コンテナ停止後もデータが保持される．

---

## ネットワーク（Docker ブリッジの仕組み）

### 全体像

本プロジェクトでは，3つのコンテナ（Operator, NetworkManager, Redis）が同一の物理ホスト上で動作する．
コンテナ同士は別プロセスであり，通信には TCP/IP を使う．
しかし物理的なLANケーブルや外部ルータは存在しないため，Docker が**ホストのカーネル内に仮想的なネットワーク**を構築して通信を仲介する．
これが「Docker ブリッジネットワーク」である．

### 物理ネットワークとの対比

理解しやすいように，まず物理的なネットワークと対比する．

**物理ネットワークの場合:**

```
[PC-A] ── LANケーブル ──→ [スイッチ] ←── LANケーブル ── [PC-B]
  │                          │                           │
 NIC                     ポート群                        NIC
(eth0)                  (L2転送)                       (eth0)
```

- 各 PC は物理 NIC（ネットワークカード）を持つ
- スイッチは MAC アドレスを見てフレームを転送する L2 装置
- PC-A が PC-B と通信するとき，PC-A は「スイッチに接続している」意識はない
- PC-A は単に PC-B の IP アドレスに向けて TCP ソケットを開く
- スイッチがフレームを適切なポートに転送してくれるので通信が成立する

**Docker ブリッジの場合:**

```
[Operator コンテナ]                              [Redis コンテナ]
  │                                                │
 veth (仮想NIC)                                   veth (仮想NIC)
  │                                                │
  └──── br-xxxx (仮想ブリッジ = 仮想スイッチ) ─────┘
              ホストカーネル内
```

- 各コンテナは **veth**（仮想NIC）を持つ．物理 NIC の代わり
- **仮想ブリッジ** `br-xxxx` は，物理スイッチの代わり
- 全てカーネル内のソフトウェアとして実現されており，物理機器は不要

つまり Docker ブリッジネットワークとは，「物理ネットワークの PC + NIC + スイッチ」を，カーネル内のソフトウェアで再現したものである．

### veth（Virtual Ethernet）とは

veth は**仮想的なLANケーブル付きNIC**である．必ずペアで作られる:

```
コンテナ内:   eth0  ←──── veth ペア ────→  vethXXX  :ホスト側（ブリッジに接続）
```

- 片方のveth端がコンテナ内に `eth0` として見える
- もう片方がホスト側で仮想ブリッジ `br-xxxx` に接続される
- コンテナ内のアプリケーション（Java等）からは，`eth0` は普通のNICに見える
- `eth0` に送ったパケットは veth ペアを通じてブリッジに届き，ブリッジが宛先コンテナの veth に転送する

### 本プロジェクトでの具体的な通信経路

`docker-compose.yml` で `uav-network` (driver: bridge) を定義している．
Docker Compose が起動時に以下を自動構築する:

```
┌─ Operator コンテナ ───────┐  ┌─ NetworkManager コンテナ ─┐  ┌─ Redis コンテナ ────┐
│  Redisson (Javaライブラリ) │  │  Redisson                 │  │  redis-server       │
│    │                      │  │    │                       │  │    │  (port 6379)    │
│    │ TCP connect          │  │    │ TCP connect           │  │    │ TCP listen      │
│    ▼                      │  │    ▼                       │  │    ▼                 │
│  eth0 (172.18.0.4)        │  │  eth0 (172.18.0.3)         │  │  eth0 (172.18.0.2)  │
└────┬──────────────────────┘  └────┬───────────────────────┘  └────┬─────────────────┘
     │ veth ペア                     │ veth ペア                     │ veth ペア
     ▼                              ▼                              ▼
 ┌───────────────────────────────────────────────────────────────────────┐
 │                    br-xxxx (仮想ブリッジ = uav-network)               │
 │                         ホストカーネル内                              │
 └───────────────────────────────────────────────────────────────────────┘
```

例: Operator が Redis に `GET link:0:1:capacity` を送る場合:

```
1. Redisson が TCP ソケットで redis:6379 に接続
   → Docker 内蔵 DNS が "redis" を 172.18.0.2 に解決
2. TCP パケットが Operator の eth0 (veth) に送出される
3. veth ペアを通じてホスト側の仮想ブリッジ br-xxxx に到達
4. ブリッジが宛先 172.18.0.2 の MAC アドレスを見て
   Redis コンテナの veth ペアに転送
5. Redis コンテナ内の eth0 でパケットを受信
6. redis-server がコマンドを処理し，応答を同じ経路で返す
```

このように，アプリケーション（Redisson）は「TCP で IP:ポートに接続する」という通常のネットワーク通信を行うだけであり，veth やブリッジの存在を意識しない．Docker がカーネルレベルでパケット転送を行う．

### Redisson とは

Redisson は Java 用の Redis クライアントライブラリである（本プロジェクトでは v3.24.3 を使用）．

```
Java アプリケーション
    │
    ▼
Redisson クライアント
    │  ・RBlockingQueue<UAVJob>  → Redis の RPUSH/BLPOP に変換
    │  ・RScript.eval()          → Redis の EVAL に変換
    │  ・RAtomicDouble.get()     → Redis の GET に変換
    │  ・RTopic.publish()        → Redis の PUBLISH に変換
    │
    ▼
TCP ソケット (redis:6379)
    │
    ▼
Docker ブリッジ経由で Redis コンテナへ
```

Redisson は Java オブジェクト（`RBlockingQueue`, `RAtomicDouble` 等）として Redis のデータ構造を扱えるようにするラッパーであり，内部的にはそれぞれを対応する Redis コマンド（RPUSH, GET, EVAL 等）に変換して TCP で送信している．

### インメモリ方式との通信経路の違い

| | インメモリ（ED / PL） | Redis 方式 |
|---|---|---|
| プロセス構成 | 単一 JVM | 3 コンテナ（別プロセス） |
| 容量操作 | `synchronized` ブロック（ナノ秒） | EVAL → TCP → veth → ブリッジ → veth → redis-server（マイクロ秒〜） |
| ジョブ受け渡し | Java のメソッド呼び出し | RPUSH/BLPOP → TCP 往復 |
| 完了通知 | コールバック（関数呼び出し） | PUBLISH → TCP → SUBSCRIBE |

Redis 方式では**全ての通信が TCP/IP 経由**のため，各コマンドにカーネルのネットワークスタック処理（パケット生成・veth 転送・ブリッジ転送・パケット受信）のオーバーヘッドが加わる．

### commandstats で計測されるもの・されないもの

Redis の `INFO commandstats` が返す `usec` は，**redis-server プロセス内でコマンドを実行した時間**のみを計測する:

```
Operator [Redisson]                Redis コンテナ
    │                                 │
    │── TCP送信 ──→ (ブリッジ転送) ──→│  ← ここは usec に含まれない
    │                                 │── コマンド実行 ──│  ← ここが usec
    │                                 │                  │
    │←── TCP応答 ── (ブリッジ転送) ──│  ← ここも usec に含まれない
    │                                 │
    ├─ ネットワーク往復（転送）─────────┤  ← 未計測
    ├─ Redis 内キュー待ち ─────────────┤  ← 未計測
    └─ usec に含まれるのはサーバ内処理のみ
```

論文で「転送と待ち合わせの内訳は本稿では計測していない」と述べているのは，この TCP 往復時間と Redis 内のコマンドキュー待ち時間を指す．

---

## ローカル実行との違い

| 項目 | ローカル実行 (`make run`) | コンテナ実行 (`make docker-run`) |
|---|---|---|
| プロセス構成 | 単一JVM（Operator+NetworkManager同居） | 3コンテナ（Redis, Operator, NetworkManager） |
| ワーカーモード | Redis / MemoryPolling / MemoryEvent 選択可 | Redis 固定 |
| Redis | Docker単体コンテナ（自動起動） | Compose管理 |
| JVM設定 | Makefile の `JVM_OPTS` | Dockerfile の `ENTRYPOINT` |
| 通信 | Redis（localhost）/ JVM内メモリ | Redis（Dockerネットワーク） |
| config参照 | ローカルファイルシステム | ボリュームマウント |

---

## 関連コマンド

```bash
# ビルド
make docker-build

# 起動
make docker-run SIM_ID=N

# ベンチマーク起動
make docker-run-bench1 SIM_ID=N

# 停止
make docker-down SIM_ID=N

# 全停止
make docker-down-all

# ログ確認
make docker-logs SIM_ID=N
```

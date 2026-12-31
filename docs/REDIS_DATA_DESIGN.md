# Redis データ構造設計

最終更新: 2026-11-03

---

## 概要

本ドキュメントでは，UAVシミュレータの Redis モードにおけるデータ構造を定義する．
Operator（経路探索・管制）と NetworkManager（飛行シミュレーション）は Redis を介してのみ通信し，直接的な依存を持たない．

---

## 1. ジョブキュー

### データ構造: BlockingQueue (RBlockingQueue)

```
Key: jobs:uav
Type: LIST (BlockingQueue)

Element: JSON String (UAVJob)
{
  "uavId": 1,
  "clientId": 1,
  "path": [0, 1, 4, 5],
  "speed": 12.5,
  "startTime": 1234567890123,
  "flyingLinkFrom": 0,
  "flyingLinkTo": 1,
  "sessionId": "abc123"
}
```

**実装**: `shared.redis.UAVJobQueue`

### 使用例

```bash
# ジョブのエンキュー（Operator → Queue）
LPUSH jobs:uav '{"uavId":1,"clientId":1,"path":[0,1,5],...}'

# ジョブのデキュー（NetworkManager，ブロッキング）
BRPOP jobs:uav 1  # 1秒タイムアウト

# キュー長の取得
LLEN jobs:uav
```

---

## 2. リンク容量管理

### データ構造: Atomic Double / Atomic Long

```
Key: link:{srcNode}:{dstNode}:capacity
Type: STRING (RAtomicDouble)
Value: Double  # 現在の残容量

Key: link:{srcNode}:{dstNode}:init_capacity
Type: STRING
Value: Double  # 初期容量（リセット用）

Key: link:{srcNode}:{dstNode}:flying_count
Type: STRING (RAtomicLong)
Value: Long  # 当該リンク上の飛行中UAV数
```

**実装**: `shared.redis.LinkCapacityManager`

### Luaスクリプトによる原子操作

**容量消費（consume）:**

```lua
-- CONSUME_CAPACITY_SCRIPT
-- KEYS[1]: link:{src}:{dst}:capacity
local cap = tonumber(redis.call('GET', KEYS[1]))
if cap == nil then return 0 end
if cap >= 1.0 then
  redis.call('SET', KEYS[1], tostring(cap - 1.0))
  return 1
end
return 0
```

**容量回復（recover）:**

```lua
-- RECOVER_CAPACITY_SCRIPT
-- KEYS[1]: link:{src}:{dst}:capacity
local cap = tonumber(redis.call('GET', KEYS[1]))
if cap == nil then cap = 0.0 end
redis.call('SET', KEYS[1], tostring(cap + 1.0))
return cap + 1.0
```

これらのLuaスクリプトにより，複数ワーカーが同一リンクに同時アクセスした場合でも容量の不整合が発生しない．

---

## 3. UAV状態管理

### データ構造: Hash

```
Key: uav:{uavId}
Type: HASH

Fields:
- uavId: Integer          # UAV ID
- clientId: Integer       # クライアント ID
- status: String          # "flying" | "waiting" | "idle"
- speed: Double           # 速度 (m/s)
- x: Double               # 現在X座標
- y: Double               # 現在Y座標
- currentLinkFrom: Integer # 現在のリンク始点 (-1: 未飛行)
- currentLinkTo: Integer   # 現在のリンク終点 (-1: 未飛行)
- stayedBeaconId: Integer  # 待機中のビーコン (-1: なし)
- path: String            # 経路 "0-1-4-5" 形式
- flightTime: Long        # 累積飛行時間
- waitingTime: Long       # 累積待機時間
- lastUpdateTime: Long    # 最終更新時刻（ミリ秒）
```

**実装**: `network_manager.redis.UAVStateManager`

---

## 4. 待機UAVキュー（リンク別）

### データ構造: Deque (RDeque)

```
Key: waiting:link:{minNode}:{maxNode}
Type: LIST (RDeque)

Element: JSON String (UAVJob)
```

**双方向リンクの正規化**: 双方向リンク（例: 117→123 と 123→117）は同一のキューを共有する．キー名はノードIDの小さい方を先に置くことで正規化する（Phase 8-Fix）．

**カウンタ:**

```
Key: counter:waiting:link:total
Type: STRING (RAtomicLong)
Value: Long  # 全リンクの待機UAV合計数
```

**実装**: `network_manager.redis.WaitingUAVManager`

---

## 5. 待機UAVキュー（経路別）

### データ構造: Deque (RDeque)

```
Key: waiting:path:{clientId}
Type: LIST (RDeque)

Element: JSON String (UAVJob)
```

**カウンタ:**

```
Key: counter:waiting:path:total
Type: STRING (RAtomicLong)
Value: Long  # 全経路の待機UAV合計数
```

**実装**: `shared.redis.PathWaitingManager`

経路待機は，飛行開始前にリンク容量不足で出発できないUAVを管理する（Phase 4）．

---

## 6. UAVカウンタ

### データ構造: Atomic Long

```
Key: uav:active_count
Type: STRING (RAtomicLong)
Value: Long  # 現在飛行中のUAV数

Key: uav:completed_count
Type: STRING (RAtomicLong)
Value: Long  # 飛行完了したUAVの累計数
```

**実装**:
- `shared.redis.UAVFlightCounter`（飛行中カウンタ）
- `shared.redis.UAVCompletedCounter`（完了カウンタ）

Operator は `uav:completed_count` を参照して全UAV完了を検知する（Operator と NetworkManager が別プロセスのため，Redis 経由で読み取る必要がある）．

---

## 7. Pub/Sub チャンネル

### チャンネル一覧

| チャンネル | 方向 | イベント内容 |
|---|---|---|
| `uav:completed` | NetworkManager → Operator | UAV飛行完了通知（JSON: uavId, clientId, flightTime等） |
| `uav:link:passed` | NetworkManager → Operator | UAVリンク通過通知 |
| `link:status:events` | NetworkManager → Operator | リンク状態変化（ENTER/EXIT/WAIT_START/WAIT_END） |
| `session:control` | Operator → NetworkManager | セッション制御（START/SHUTDOWN/SET_COMPRESSION） |
| `flight:all_completed` | NetworkManager → Operator | 全UAV飛行完了通知 |
| `operator:cancel_flight` | Operator → NetworkManager | クライアント別飛行キャンセル |
| `flight:status:{sessionId}` | NetworkManager → Operator | 飛行ステータス更新 |

**実装**: `network_manager.redis.UAVEventChannels`（チャンネル名定数定義）

### session:control メッセージ形式

```
START:{sessionId}:{compressionFactor}   # セッション開始
SHUTDOWN                                # 全ワーカー停止
SET_COMPRESSION:{factor}                # 時間圧縮倍率変更
```

### uav:completed メッセージ形式

```json
{
  "uavId": 1,
  "clientId": 1,
  "totalFlightTime": 45,
  "totalWaitingTime": 5,
  "completedAt": 1234567890123
}
```

---

## 8. セッション設定

### データ構造: Hash

```
Key: session:config
Type: HASH (RMap)

Fields:
- compressionFactor: Double  # 時間圧縮倍率
- sessionId: String          # 現在のセッションID
```

セッションIDは各シミュレーション開始時に発行され，前回セッションの残留ジョブを無効化する．

---

## 9. 可視化状態管理

### データ構造: Hash

```
Key: viz:sim_{simId}:states
Type: HASH (RMap)

Fields:
- {uavId}: String  # "FLYING" | "HOVERING" | "PRE_WAIT" | "COMPLETED"

Key: viz:sim_{simId}:sim_ended
Type: STRING
Value: "true" | "false"
```

**実装**: `shared.redis.VizStateManager`

デバッグモードのWebSocket UIで各UAVの状態をリアルタイム表示するために使用する．

---

## 10. クライアント状態

### データ構造: Hash

```
Key: client:{clientId}
Type: HASH

Fields:
- clientId: Integer
- sourceId: Integer
- destinationId: Integer
- requiredUavCount: Integer
- completedUavCount: Integer
- startTime: Long
- status: String  # "active" | "completed"
```

---

## 11. グローバル設定

### データ構造: Hash

```
Key: config:global
Type: HASH

Fields:
- nodeCount: Integer
- updateIntervalSeconds: Integer
- workerCount: Integer
```

---

## メモリ使用量見積もり

### 前提条件（大規模シミュレーション）
- ノード数: 221
- リンク数: 602
- 同時飛行UAV数: 最大7,070

### 推奨Redis設定

```conf
maxmemory 256mb
maxmemory-policy allkeys-lru
appendonly yes
appendfsync everysec
```

実測値: ベンチマーク（7,070 UAV）でのピークメモリは約1,200 MB（JVMヒープ含む）．Redis単体のメモリ使用量は256MB以下に収まる．

---

## パフォーマンス最適化

### 1. Luaスクリプトによる原子操作

`LinkCapacityManager` は容量消費・回復をLuaスクリプトで実行し，1回のRTTで完結させる．分散ロック（Redisson RLock）を使わずに競合を排除できる．

### 2. 接続プーリング

```java
Config config = new Config();
config.useSingleServer()
    .setAddress("redis://localhost:6379")
    .setConnectionPoolSize(50)
    .setConnectionMinimumIdleSize(10);
```

### 3. ブロッキングキュー

`BRPOP` によるジョブ待機は，ポーリングと異なりCPUを消費しない．ジョブ到着と同時にワーカーが起動するため，検知遅延がゼロとなる．

---

## モニタリング

### Redis INFO コマンド

```bash
# メモリ使用量
redis-cli INFO memory

# 接続数
redis-cli INFO clients

# コマンド統計（ベンチマークで使用）
redis-cli INFO commandstats

# キースペース統計
redis-cli INFO keyspace
```

ベンチマーク（`make run-bench1`）では `INFO commandstats` の差分を自動取得し，`bench1_commandstats_cfN.csv` として出力する．

---

## 関連ドキュメント

- [Docker構成](./README_context/Docker構成.md) — コンテナ構成・ボリューム
- [システムアーキテクチャ](./README_context/システムアーキテクチャ.md) — 3モード比較・設計原則
- [ベンチマーク実行](./README_context/ベンチマーク実行.md) — Redis通信オーバーヘッド計測

# SimulationEngine 抽出計画

最終更新: 2026-11-03

---

## コンテキスト

BoundaryController.java（2551行）は以下の責務を混在させている:
- CUIインタラクション（8個以上のstdinプロンプト）
- トポロジセットアップ（MaxFlow/EffRes計算含む）
- ワーカーライフサイクル管理（Redis/Memory 3モード × in-process/container）
- 4種類のシミュレーション実行ループ（統計的/4フェーズ/ランダム/スケジュール）
- ベンチマーク実行（runBenchmark1: 312行）
- 結果出力・クリーンアップ
- 15個のstatic フィールドによるグローバル状態管理

この設計の問題:
1. **非対話実行が不可能** — JSON/CLIフラグでの一括実行ができない（オープンソース公開の障壁）
2. **テスト不能** — CUIと密結合しておりユニットテストが書けない
3. **コード重複** — トポロジセットアップが3箇所、ワーカー初期化/停止が3+箇所、圧縮倍率伝播が3箇所で重複
4. **REST API拡張が困難** — フロントエンド連携に向けたプログラマティックインターフェースがない

---

## 目標

```
BoundaryController (現在: 2551行, 全責務)
    ↓ 分割
SimulationRunConfig     ... 設定POJO（CUI/JSON/環境変数→統一設定オブジェクト）
SimulationEngine        ... UI非依存のシミュレーション制御コア
BenchmarkRunner         ... bench1専用ロジック
BoundaryController      ... CUIプロンプト収集 → SimulationEngine呼び出しのみ
```

**最終的なBoundaryController.main()のイメージ:**
```java
public static void main(String[] args) {
    RedisConnectionManager.getInstance().connect();

    if (DEBUG_MODE) {
        SimulationEngine engine = SimulationEngine.forDebugMode();
        new DebugModeController(engine).start();
        return;
    }
    if (BENCH_MODE) {
        BenchmarkRunner.run();
        return;
    }

    // CUIプロンプト → 設定オブジェクト構築
    SimulationRunConfig config = collectConfigFromCUI(reader);

    // エンジン実行
    SimulationEngine engine = new SimulationEngine(config);
    engine.initialize();
    SimulationResult result = engine.run();
    result.printSummary();
    engine.shutdown();
}
```

---

## 変更概要（7ファイル新規 + 1ファイル大幅変更）

### 新規ファイル

| ファイル | パス | 行数目安 | 内容 |
|---|---|---|---|
| `RouteSearchMethod.java` | `operator/engine/` | ~60行 | BoundaryControllerから移動（8手法enum） |
| `WorkerMode.java` | `operator/engine/` | ~40行 | BoundaryControllerから移動（3モードenum） |
| `LoggingMode.java` | `operator/engine/` | ~30行 | BoundaryControllerから移動 |
| `SimulationRunConfig.java` | `operator/engine/` | ~180行 | 全設定を保持するPOJO + Builder |
| `SimulationResult.java` | `operator/engine/` | ~80行 | 結果データクラス |
| `SimulationEngine.java` | `operator/engine/` | ~900行 | シミュレーション制御コア |
| `BenchmarkRunner.java` | `operator/engine/` | ~350行 | bench1ロジック |

### 変更ファイル

| ファイル | 変更内容 |
|---|---|
| `operator/BoundaryController.java` | 2551行 → ~400行（CUI + mode routing のみ） |
| `common/shared/config/SimulationContext.java` | `sessionId` フィールド追加 |
| `operator/DebugModeController.java` | コンストラクタ引数を `SimulationEngine` に変更 |
| `operator/uav/FlightDataRecorder.java` | `getResultDir()` 参照先変更 |
| `operator/scheduler/PhaseController.java` | `getResultDir()` 参照先変更 |
| `operator/scheduler/StatisticalSimulationController.java` | `getResultDir()` 参照先変更 |
| `operator/route/*.java` (4ファイル) | `getCurrentSessionId()` / `isLargeScaleMode()` 参照先変更 |

---

## Step 1: Enum を独立ファイルに抽出

**対象**: BoundaryController.java 内の3つの内部enum

### `operator/engine/RouteSearchMethod.java`（新規）

BoundaryController.java:146-199 から移動。公開enumとして独立。

```java
package operator.engine;

public enum RouteSearchMethod {
    DIJKSTRA(1, "Dijkstra", "Dijkstra"),
    PS(2, "PhysarumSolver", "PS"),
    EPS(3, "ExtendedPhysarumSolver", "EPS"),
    HYBRID(4, "Hybrid", "Hybrid"),
    BINARY(5, "BinarySearch", "Binary"),
    BISECTIONAL_PGEPS(6, "Bisectional PG-EPS", "Bisectional"),
    STEP_CONTROLLED_PGEPS(7, "StepControlled PG-EPS", "PGEPS"),
    SIGMOID_BISECTIONAL_PGEPS(8, "SigmoidBisectional PG-EPS", "SigmoidBisectional");
    // + id, name, resultDirName, fromId()
}
```

### `operator/engine/WorkerMode.java`（新規）

BoundaryController.java:200-224 から移動。

### `operator/engine/LoggingMode.java`（新規）

BoundaryController.java:225-236 から移動。

### BoundaryController.java の変更

- 3つの内部enum定義を削除
- `import operator.engine.RouteSearchMethod;` 等を追加
- 既存の `currentMethod`, `currentWorkerMode`, `currentLoggingMode` 参照はそのまま（型は変わらない）

---

## Step 2: SimulationRunConfig を作成

**`operator/engine/SimulationRunConfig.java`**（新規, ~180行）

全シミュレーション設定を一箇所に集約するPOJO。

```java
package operator.engine;

public class SimulationRunConfig {

    public enum ClientGenerationMode {
        SCHEDULE, RANDOM, PHASE_CONTROL, STATISTICAL
    }

    // トポロジ
    private String topologyFilePath;
    private String currentNetworkTopologyFilePath; // G_N (null = G_0と同一)
    private boolean largeScale;
    private boolean exportTopologyPng;

    // 経路探索
    private RouteSearchMethod routeSearchMethod = RouteSearchMethod.EPS;

    // ワーカー
    private WorkerMode workerMode = WorkerMode.REDIS;

    // ログ
    private LoggingMode loggingMode = LoggingMode.DISABLED;

    // シミュレーション設定ファイル
    private String simulationConfigPath; // null = 読み込まない

    // クライアント生成
    private ClientGenerationMode clientGenerationMode = ClientGenerationMode.SCHEDULE;

    // スケジュールモード用
    private String scheduleFilePath;

    // ランダムモード用
    private long seed = 12345L;
    private int clientCount = 10;

    // 統計的シミュレーション用
    private String statisticalParamsPath = "config/statistical_params.json";
    private double compressionFactor = 1.0;

    // 可視化
    private boolean enableVisualization;
    private boolean enableRecording;

    // getter/setter + Builder
    public static Builder builder() { return new Builder(); }

    public static class Builder { /* fluent setter chain */ }
}
```

**設計意図**: 将来的に `SimulationRunConfig.fromJson(path)` や `SimulationRunConfig.fromArgs(args)` を追加すれば、非対話実行が可能になる。

---

## Step 3: SimulationResult を作成

**`operator/engine/SimulationResult.java`**（新規, ~80行）

```java
package operator.engine;

public class SimulationResult {
    private int generatedClients;
    private int totalUAVs;
    private int completedUAVs;
    private double loopElapsedSec;
    private double drainElapsedSec;
    private double totalElapsedSec;
    private double peakMemoryMB;
    private double avgCpuPercent;
    private double finalLoadRate;
    private double finalCongestedRate;

    // getter + printSummary()
}
```

---

## Step 4: SimulationEngine を作成

**`operator/engine/SimulationEngine.java`**（新規, ~900行）

BoundaryControllerから以下を移動:

### インスタンスフィールド（static → instance に変更）

BoundaryController.java:54-94 の static フィールドを instance フィールドに変換:

```java
public class SimulationEngine {
    private final SimulationRunConfig config;

    // トポロジ
    private int nodeNum;
    private BeaconCluster beaconCluster;
    private ServerController server;

    // ワーカー
    private List<AsyncUAVWorker> asyncWorkers = new ArrayList<>();
    private ExecutorService workerExecutor;
    private UAVCompletionListener completionListener;
    private FlightScheduler flightScheduler;
    private LinkStatusEventSubscriber linkStatusSubscriber;
    private String currentSessionId;

    // 経路探索
    private ExecutorService routeRequestExecutor;
    private static final int ROUTE_REQUEST_THREAD_COUNT = 16;
    private static final int WORKER_COUNT = 4;

    // クライアント
    private ClientController clientController = new ClientController();
    private Queue<Client> passedClient = new LinkedList<>();

    // 可視化
    private Process vizServerProcess;
}
```

### メソッド移動マッピング

| BoundaryController のメソッド | SimulationEngine のメソッド | 行数 |
|---|---|---|
| トポロジセットアップ（main:1407-1495 等） | `setupTopology()` | ~60行 |
| `validateNetworkStructure()` (393-460) | `validateNetworkStructure()` | ~70行 |
| `initializeRedisWorker()` (493-511) | `initializeWorkers()` | ~20行 |
| `initializeRedisWorkerInProcess()` (516-571) | `initializeRedisWorkerInProcess()` | ~55行 |
| `initializeRedisWorkerContainer()` (576-626) | `initializeRedisWorkerContainer()` | ~50行 |
| `initializeLinkCapacities()` (639-659) | `initializeLinkCapacities()` | ~20行 |
| `shutdownRedisWorker()` (664-704) | `shutdownWorkers()` | ~50行 |
| `shutdownVizServer()` (710-716) | `shutdownVizServer()` | ~7行 |
| 圧縮倍率伝播（main:1779-1795 等） | `propagateCompressionFactor(double)` | ~20行 |
| `routeRequest()` (811-889) | `routeRequest()` | ~80行 |
| `routeRequestAsync()` (930-949) | `routeRequestAsync()` | ~20行 |
| `initializeRouteRequestExecutor()` (894-903) | `initializeRouteRequestExecutor()` | ~10行 |
| `shutdownRouteRequestExecutor()` (908-921) | `shutdownRouteRequestExecutor()` | ~15行 |
| `createClientFromSchedule()` (123-143) | `createClientFromSchedule()` | ~20行 |
| 統計的シミュレーションループ（main:1741-2057） | `runStatistical()` | ~250行 |
| 4フェーズ制御ループ（main:2059-2191） | `runPhaseControl()` | ~130行 |
| ランダム/スケジュールループ（main:2193-2316） | `runScheduleOrRandom()` | ~120行 |
| `waitForRedisDrain()` (2361-2385) | `waitForDrain()` | ~30行 |
| 可視化セットアップ（main:1661-1734） | `setupVisualization()` | ~70行 |
| `setNetworkTopology()` (97-103) | `setNetworkTopology()` | ~7行 |
| `setLink()` (105-107) | (setupTopologyに統合) | - |
| `applySimulationConfig()` (722-750) | `applySimulationConfig()` | ~30行 |
| `renderTopologyImage()` (759-809) | `renderTopologyImage()` | ~50行 |
| `syncSimulationContext()` (462-478) | `syncSimulationContext()` | ~17行 |

### 公開API

```java
public class SimulationEngine {
    public SimulationEngine(SimulationRunConfig config);

    /** トポロジ読み込み + MaxFlow/EffRes計算 + ワーカー初期化 */
    public void initialize();

    /** 設定に応じたシミュレーション実行 → 結果返却 */
    public SimulationResult run();

    /** ドレインなしの実行（bench1用） */
    public SimulationResult runWithoutDrain();

    /** ワーカー停止 + Redis切断 + ログクローズ */
    public void shutdown();

    // DebugModeController用（内部状態アクセス）
    public ServerController getServer();
    public BeaconCluster getBeaconCluster();
    public ClientController getClientController();
    public void routeRequest(Client client) throws IOException;
    public Client createClientFromSchedule(ClientScheduleLoader.ScheduleEntry entry);

    // 静的ファクトリ（デバッグモード用の固定設定）
    public static SimulationEngine forDebugMode();
}
```

### PerformanceSampler 内部クラス

BoundaryController.java:2493-2550 の `PerformanceSampler` をそのまま SimulationEngine の内部クラスとして移動。

---

## Step 5: BenchmarkRunner を作成

**`operator/engine/BenchmarkRunner.java`**（新規, ~350行）

BoundaryController.java:951-1272 の `runBenchmark1()` を移動。

```java
package operator.engine;

public class BenchmarkRunner {

    /** bench1: 時間圧縮スケーラビリティ計測 */
    public static void run() throws Exception;

    // 内部: SimulationEngine を使って実行
    // - SimulationRunConfig をプログラム的に構築（トポロジ固定, Dijkstra固定）
    // - ワーカーモードと倍速のみCUIで選択
    // - commandstats取得・差分CSV出力はBenchmarkRunner固有

    // BoundaryControllerから移動するメソッド:
    private static Map<String, long[]> fetchRedisCommandStats();  // 2399-2436
    private static void writeCommandStatsDiff(...);                // 2441-2488
}
```

BenchmarkRunnerは内部で `SimulationEngine` を使う:
```java
public static void run() throws Exception {
    // CUIでワーカーモード・倍速を選択
    WorkerMode mode = promptWorkerMode(reader);
    double cf = promptCompressionFactor(reader);

    // 固定設定でconfig構築
    SimulationRunConfig config = SimulationRunConfig.builder()
        .topologyFilePath("config/topology/koriyama_topology.txt")
        .largeScale(true)
        .routeSearchMethod(RouteSearchMethod.DIJKSTRA)
        .workerMode(mode)
        .loggingMode(LoggingMode.DISABLED)
        .clientGenerationMode(STATISTICAL)
        .compressionFactor(cf)
        .build();

    SimulationEngine engine = new SimulationEngine(config);
    engine.initialize();

    // commandstats (before)
    Map<String, long[]> before = fetchRedisCommandStats();

    // 計測ループ（bench1固有: ドレインなし）
    SimulationResult result = engine.runWithoutDrain();

    // commandstats (after) → CSV
    // bench1_result.csv 出力

    engine.shutdown();
}
```

---

## Step 6: BoundaryController をリファクタリング

**`operator/BoundaryController.java`**（2551行 → ~400行）

残る責務:
1. `main()`: Redis接続 + モード分岐（DEBUG/BENCH/CUI）
2. CUI プロンプト収集 → `SimulationRunConfig` 構築
3. `SimulationEngine` の呼び出し

```java
public class BoundaryController {
    // containerMode判定（環境変数）
    private static final boolean containerMode = ...;

    // SIM_ID, RESULT_BASE_DIR（環境変数由来、SimulationRunConfigに渡す）

    public static void main(String[] args) {
        // Redis接続
        connectRedis();

        // デバッグモード
        if (isDebugMode()) {
            SimulationEngine engine = SimulationEngine.forDebugMode();
            new DebugModeController(engine).start();
            return;
        }

        // ベンチマークモード
        if (isBenchMode()) {
            BenchmarkRunner.run();
            return;
        }

        // CUIフロー
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        SimulationRunConfig config = collectConfigFromCUI(reader);

        SimulationEngine engine = new SimulationEngine(config);
        engine.initialize();
        SimulationResult result = engine.run();
        result.printSummary();
        engine.shutdown();
    }

    /** CUIプロンプト8項目 → SimulationRunConfig */
    private static SimulationRunConfig collectConfigFromCUI(BufferedReader reader) {
        SimulationRunConfig.Builder builder = SimulationRunConfig.builder();

        // 1. ネットワーク規模
        builder.largeScale(promptScale(reader));
        // 2. トポロジパス
        builder.topologyFilePath(promptTopologyPath(reader, ...));
        // 3. PNG出力
        builder.exportTopologyPng(promptPngExport(reader));
        // 4. 経路探索手法
        builder.routeSearchMethod(promptRouteMethod(reader));
        // 5. ログ設定
        builder.loggingMode(promptLoggingMode(reader));
        // 6. ワーカーモード
        builder.workerMode(promptWorkerMode(reader));
        // 7. 設定ファイル
        builder.simulationConfigPath(promptSimConfig(reader));
        // 8. クライアント生成モード + モード別追加プロンプト
        builder.clientGenerationMode(promptClientGenMode(reader));
        // 9. 可視化オプション
        builder.enableVisualization(promptVisualization(reader));

        return builder.build();
    }

    // 各プロンプトメソッド（private static）
    private static boolean promptScale(BufferedReader reader) { ... }
    private static String promptTopologyPath(BufferedReader reader, boolean isLargeScale) { ... }
    // ... etc
}
```

---

## Step 7: getResultDir() / SIM_ID の扱い

現在 `getResultDir()`, `RESULT_BASE_DIR`, `SIM_ID` は BoundaryController の static フィールド。
これらは `SimulationRunConfig` に含め、SimulationEngine が参照する:

```java
// SimulationRunConfig
private String resultBaseDir;  // デフォルト: "src/result/sim_" + SIM_ID
private String logBaseDir;     // デフォルト: "src/log/sim_" + SIM_ID

// 静的 getResultDir() は SimulationEngine.getResultDir() になる
// 既存コード（StatisticalSimulationController等）が BoundaryController.getResultDir() を
// 呼んでいる箇所は SimulationContext 経由に統一する
```

**注意**: `StatisticalSimulationController`, `ResultOutputManager` 等が `BoundaryController.getResultDir()` を参照している。これらは既存の `SimulationContext`（`shared.config.SimulationContext`）を経由するように変更する。`SimulationEngine.initialize()` で `SimulationContext` を設定し、下流は `SimulationContext.getInstance().getResultDir()` で取得する。

---

## 実装順序

```
Step 1: Enum抽出（RouteSearchMethod, WorkerMode, LoggingMode）
  → mvn clean install で全モジュールがコンパイル通ることを確認

Step 2: SimulationRunConfig 作成
  → コンパイル確認のみ（まだ使用箇所なし）

Step 3: SimulationResult 作成
  → コンパイル確認のみ

Step 4: SimulationEngine 作成（最大の変更）
  → BoundaryControllerからメソッドを移動
  → BoundaryControllerのstatic変数をSimulationEngineのインスタンス変数に変換
  → BoundaryController.getResultDir() への外部参照をSimulationContext経由に変更

Step 5: BenchmarkRunner 作成
  → runBenchmark1() + fetchRedisCommandStats() + writeCommandStatsDiff() を移動

Step 6: BoundaryController リファクタリング
  → main() をモード分岐 + CUI収集 + Engine呼び出しに書き換え
  → 不要になった static フィールド・メソッドを削除

Step 7: 動作確認
```

---

## 検証方法

各ステップでの確認:

1. **コンパイル**: `mvn clean install` — BUILD SUCCESS
2. **ローカル実行（統計的シミュレーション）**:
   ```bash
   make run SIM_ID=99
   # 入力: 2 → (空欄) → 1 → 6 → 1 → 1 → 2 → 4 → 1 → no
   # → 統計的シミュレーションが正常に完了すること
   # → src/result/sim_99/ に結果ファイルが出力されること
   ```
3. **ローカル実行（ベンチマーク）**:
   ```bash
   make run-bench1 SIM_ID=99
   # 入力: 3 → 3  (MemoryEventDriven, 50倍速)
   # → bench1_result.csv に結果が出力されること
   ```
4. **Docker実行**:
   ```bash
   make docker-run SIM_ID=99
   # 通常のCUIフローが動作すること
   ```

---

## 変更しないもの

- **network-manager モジュール**: AsyncUAVWorker, FlightScheduler 等は変更なし
- **common モジュール**: shared.redis.*, shared.util.* は変更なし（getResultDir参照箇所のSimulationContext統一を除く）
- **ServerController**: 変更なし
- **Makefile, docker-compose.yml, Dockerfile**: 変更なし

---

## 外部参照の対処（BoundaryController の static メソッドを呼んでいるクラス）

### `BoundaryController.getResultDir()` → `SimulationContext.getInstance().getResultDir()`

既に `shared.config.SimulationContext` に `resultDir` フィールドが存在し、`BoundaryController.syncSimulationContext()` でセットされている。以下の4ファイルの参照を `SimulationContext` 経由に変更:

| ファイル | 行 | 変更内容 |
|---|---|---|
| `operator/uav/FlightDataRecorder.java` | 48 | `BoundaryController.getResultDir()` → `SimulationContext.getInstance().getResultDir()` |
| `operator/scheduler/PhaseController.java` | 697, 736 | 同上 |
| `operator/scheduler/StatisticalSimulationController.java` | 188, 520 | 同上 |

### `BoundaryController.getCurrentSessionId()` → `SimulationContext` に追加

`SimulationContext` に `sessionId` フィールドを追加:
```java
private volatile String sessionId;
public String getSessionId() { return sessionId; }
public void setSessionId(String id) { this.sessionId = id; }
```

以下の4ファイル + 1ファイルの参照を変更:

| ファイル | 行 | 変更内容 |
|---|---|---|
| `operator/route/DijkstraRouteSearcher.java` | 232 | `BoundaryController.getCurrentSessionId()` → `SimulationContext.getInstance().getSessionId()` |
| `operator/route/AbstractPhysarumSolverRouteSearcher.java` | 470 | 同上 |
| `operator/route/BisectionalPressureGuidedEPSRouteSearcher.java` | 320 | 同上 |
| `operator/route/StepControlledPressureGuidedEPSRouteSearcher.java` | 401 | 同上 |
| `legacy/eventdriven/route/EventDrivenPGEPSRouteSearcher.java` | (import + 使用箇所) | 同上 |

### `BoundaryController.isLargeScaleMode()` → `SimulationContext.getInstance().isLargeScaleMode()`

| ファイル | 行 | 変更内容 |
|---|---|---|
| `operator/route/AbstractPhysarumSolverRouteSearcher.java` | 200 | `BoundaryController.isLargeScaleMode()` → `SimulationContext.getInstance().isLargeScaleMode()` |

### `DebugModeController` の変更

現在: `DebugModeController(BoundaryController bc)` — `bc.routeRequest()`, `bc.createClientFromSchedule()` を呼ぶ。
変更後: `DebugModeController(SimulationEngine engine)` — `engine.routeRequest()`, `engine.createClientFromSchedule()` を呼ぶ。

### legacy パッケージ（PollingMemorySimulator, EventDrivenMemorySimulator）

コメントのみで `BoundaryController` を参照。実際のメソッド呼び出しはないため変更不要。

---

## リスク・注意点

1. **SimulationContext への sessionId 追加**: common モジュールの変更だが、フィールド追加のみなので影響は最小。
2. **シングルトン依存**: `FlightScheduler.getInstance()`, `LinkStatusRecorder.getInstance()` 等のシングルトンは変更しない。SimulationEngine からこれらを操作する形は維持。
3. **DebugModeController の互換性**: `BoundaryController` → `SimulationEngine` への参照変更。`routeRequest()` と `createClientFromSchedule()` のシグネチャはSimulationEngineでも同一にする。
4. **BoundaryController の後方互換**: `getResultDir()`, `getCurrentSessionId()`, `isLargeScaleMode()` は `@Deprecated` として残し、内部で `SimulationContext` に委譲する。これにより未発見の参照があっても動作する。

---

## 将来の拡張

SimulationEngine 抽出後、以下が容易に実装可能になる:

1. **非対話実行**: `SimulationRunConfig.fromJson("config/run_config.json")` → `make run-headless`
2. **REST API**: Spring Boot + `SimulationEngine` で `/api/simulation/start` エンドポイント
3. **テスト**: `SimulationEngine` の各メソッドをユニットテスト可能に
4. **フロントエンド連携**: WebSocket で `SimulationResult` をリアルタイム配信

---

## 関連ドキュメント

- [システムアーキテクチャ](../README_context/システムアーキテクチャ.md) — 3モード比較・設計原則
- [実行オプション詳細](../README_context/実行オプション詳細.md) — CUIプロンプトの仕様
- [Docker構成](../README_context/Docker構成.md) — コンテナモードの構成

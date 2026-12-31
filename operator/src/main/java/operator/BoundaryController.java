package operator;
import shared.config.SimulationContext;
import shared.redis.RedisConnectionManager;

import shared.client.Client;
import shared.client.ClientController;
import shared.item.Beacon;
import shared.item.BeaconCluster;
import shared.item.Flow;
import operator.controller.ServerController;
import shared.network.TopologyFileReader;
import operator.config.SimulationConfig;
import operator.config.StatisticalSimulationConfig;
import network_manager.redis.*;
import shared.item.UAVJob;
import shared.redis.LinkCapacityManager;
import shared.redis.UAVJobQueue;
import network_manager.scheduler.FlightScheduler;
import operator.scheduler.PhaseController;
import operator.scheduler.RandomClientGenerator;
import operator.scheduler.StatisticalSimulationController;
import shared.redis.VizStateManager;
import operator.route.BisectionalPressureGuidedEPSRouteSearcher;
import shared.util.EffectiveResistanceSolver;
import shared.util.LinkStatusRecorder;
import shared.util.LogManager;
import shared.util.MaxFlowSolver;
import shared.util.ResultOutputManager;
import network_manager.worker.AsyncUAVWorker;

import org.redisson.api.RMap;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import legacy.eventdriven.EventDrivenMemorySimulator;
import legacy.eventdriven.MemoryFlightScheduler;
import legacy.polling.PollingMemorySimulator;
import shared.util.BenchmarkRecorder;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;



public class BoundaryController {
    private static int num_loop = 1000;
    private static int nodeNum;
    // ビーコンクラスタークラスを生成
    static BeaconCluster beaconCluster;
    public Beacon[] beaconList;
    static ServerController server;
    static Client client;
    static int clientId = 1;
    static ClientController clientController = new ClientController();
    static Queue<Client> passedClient = new LinkedList<>();
    Flow flow;

    // Phase 3b-6: Redisベースワーカー用
    // Phase 3b-10: 4ワーカー固定
    private static final int WORKER_COUNT = 4;
    private static List<AsyncUAVWorker> asyncWorkers = new ArrayList<>();
    private static ExecutorService workerExecutor;
    private static UAVCompletionListener completionListener;
    private static FlightScheduler flightScheduler;
    private static LinkStatusEventSubscriber linkStatusSubscriber;

    // コンテナモード: CONTAINER_MODE=true 環境変数で有効化
    // true → ワーカーは別コンテナで動作（Redis Hash/Pub/Sub経由で通信）
    // false → 従来の同一JVMモード（FlightScheduler/AsyncUAVWorkerを直接起動）
    private static final boolean containerMode =
        "true".equalsIgnoreCase(System.getenv("CONTAINER_MODE"));

    // Phase 3b-8: セッションID（古いプロセスからのジョブを無視するため）
    private static String currentSessionId;

    // Phase 5-2: 非同期ルートリクエスト用ExecutorService
    private static ExecutorService routeRequestExecutor;
    private static final int ROUTE_REQUEST_THREAD_COUNT = 16;

    // 可視化サーバープロセス（起動した場合のみnon-null）
    private static Process vizServerProcess = null;

    // practice.net パスは routeRequest() 内で動的に生成（コンテナ/ローカル両対応）

    // ベンチマークモード: bench1 実行中は true（UAV投入間隔を0にする等）
    private static volatile boolean benchmarkMode = false;

    public static boolean isBenchmarkMode() {
        return benchmarkMode;
    }

    private static int trial = 5;

    // ネットワークトポロジーを設定する関数
    public void setNetworkTopology() throws IOException {
        // ビーコンクラスタークラスを取得
        beaconList = new Beacon[nodeNum];
        beaconList = beaconCluster.getBeaconList();
        // ビーコンの情報を設定
        setLink();
    }

    private void setLink() {
        server.setLink(nodeNum, beaconCluster);
    }

    public void setNodeNum(int nodeNum) {
        this.nodeNum = nodeNum;
    }

    public int getNodeNum() {
        return nodeNum;
    }

    /**
     * スケジュールエントリからクライアントを生成
     *
     * @param entry スケジュールエントリ
     * @return 生成されたクライアント
     */
    public Client createClientFromSchedule(ClientScheduleLoader.ScheduleEntry entry) {
        Beacon source = beaconCluster.getBeacon(entry.sourceId);
        Beacon destination = beaconCluster.getBeacon(entry.destinationId);

        if (source == null) {
            throw new IllegalArgumentException("Invalid source node ID: " + entry.sourceId);
        }
        if (destination == null) {
            throw new IllegalArgumentException("Invalid destination node ID: " + entry.destinationId);
        }

        flow = new Flow(source, destination, entry.uavCount);
        Client client = new Client(flow, entry.clientId);
        clientController.addClient(client);

        LogManager.getInstance().log("クライアント生成: client" + client.getId() +
                                    " (source=" + entry.sourceId + ", dest=" + entry.destinationId +
                                    ", uavs=" + entry.uavCount + ")");

        return client;
    }

    // 経路探索手法の列挙型
    public enum RouteSearchMethod {
        DIJKSTRA(1, "Dijkstra"),
        PS(2, "PS"),
        EPS(3, "EPS"),
        HYBRID(4, "Hybrid"),
        BINARY(5, "Binary"),
        BISECTIONAL_PGEPS(6, "Bisectional"),
        STEP_CONTROLLED_PGEPS(7, "StepControlled"),
        SIGMOID_BISECTIONAL_PGEPS(8, "SigmoidBisectional");

        private final int id;
        private final String name;

        RouteSearchMethod(int id, String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public static RouteSearchMethod fromId(int id) {
            for (RouteSearchMethod method : values()) {
                if (method.getId() == id) {
                    return method;
                }
            }
            return EPS; // デフォルトはEPS
        }
    }
    
    // ログモードの列挙型
    public enum LoggingMode {
        DISABLED(1, "無効"),
        ENABLED(2, "有効");

        private final int id;
        private final String name;

        LoggingMode(int id, String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public static LoggingMode fromId(int id) {
            for (LoggingMode mode : values()) {
                if (mode.getId() == id) {
                    return mode;
                }
            }
            return DISABLED;
        }
    }

    // ワーカーモードの列挙型
    public enum WorkerMode {
        REDIS(1, "Redis（現行）"),
        MEMORY_POLLING(2, "MemoryPolling（ポーリング）"),
        MEMORY_EVENT(3, "MemoryEvent（イベント駆動）");

        private final int id;
        private final String name;

        WorkerMode(int id, String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() { return id; }
        public String getName() { return name; }

        public static WorkerMode fromId(int id) {
            for (WorkerMode mode : values()) {
                if (mode.getId() == id) return mode;
            }
            return REDIS;
        }
    }

    // 現在選択されている経路探索手法
    private static RouteSearchMethod currentMethod = RouteSearchMethod.EPS;

    // 現在選択されているログモード
    private static LoggingMode currentLoggingMode = LoggingMode.DISABLED;

    // 現在選択されているワーカーモード
    private static WorkerMode currentWorkerMode = WorkerMode.REDIS;

    // Phase 7-1: 大規模シミュレーションモード
    private static boolean isLargeScaleMode = false;

    // MemoryMode: カスタムスケールディレクトリ（非null の場合 large_scale/small_scale を上書き）
    private static String customScaleDir = null;

    // Phase 8: 統計的シミュレーションモード（UAVFlySchedulerの自動停止を無効化）
    private static boolean isStatisticalSimulationMode = false;

    // Phase 9: 並列シミュレーション用 - 環境変数からベースディレクトリを取得
    private static final String RESULT_BASE_DIR = initResultBaseDir();
    private static final String LOG_BASE_DIR = initLogBaseDir();
    private static final String SIM_ID = System.getenv("SIM_ID") != null ? System.getenv("SIM_ID") : "1";

    private static String initResultBaseDir() {
        String envResultDir = System.getenv("RESULT_DIR");
        if (envResultDir != null && !envResultDir.isEmpty()) {
            return envResultDir;
        }
        return "src/result";  // デフォルト
    }

    private static String initLogBaseDir() {
        String envLogDir = System.getenv("LOG_DIR");
        if (envLogDir != null && !envLogDir.isEmpty()) {
            return envLogDir;
        }
        return "src/log";  // デフォルト
    }

    /**
     * Phase 9: ログベースディレクトリを取得する
     * @return ログベースディレクトリのパス
     */
    public static String getLogBaseDir() {
        return LOG_BASE_DIR;
    }

    /**
     * Phase 9: シミュレーションIDを取得する
     * @return シミュレーションID
     */
    public static String getSimId() {
        return SIM_ID;
    }
    
    /**
     * 経路探索手法を設定する
     * @param method 経路探索手法
     */
    public static void setRouteSearchMethod(RouteSearchMethod method) {
        currentMethod = method;
        syncSimulationContext();
    }
    
    /**
     * 現在の経路探索手法を取得する
     * @return 経路探索手法
     */
    public static RouteSearchMethod getCurrentMethod() {
        return currentMethod;
    }
    
    /**
     * ログモードを設定する
     * @param mode ログモード
     */
    public static void setLoggingMode(LoggingMode mode) {
        currentLoggingMode = mode;
        LogManager.getInstance().setLoggingEnabled(mode == LoggingMode.ENABLED);
    }
    
    /**
     * 現在のログモードを取得する
     * @return ログモード
     */
    public static LoggingMode getCurrentLoggingMode() {
        return currentLoggingMode;
    }

    /**
     * ワーカーモードを設定する
     * @param mode ワーカーモード
     */
    public static void setWorkerMode(WorkerMode mode) {
        currentWorkerMode = mode;
    }

    /**
     * 現在のワーカーモードを取得する
     * @return ワーカーモード
     */
    public static WorkerMode getCurrentWorkerMode() {
        return currentWorkerMode;
    }

    /**
     * Phase 7-1: 大規模シミュレーションモードを設定する
     * @param isLargeScale 大規模モードかどうか
     */
    public static void setLargeScaleMode(boolean isLargeScale) {
        isLargeScaleMode = isLargeScale;
        syncSimulationContext();
        LogManager.getInstance().log("Phase 7-1: シミュレーション規模を " + (isLargeScale ? "大規模" : "小規模") + " に設定しました");
    }

    /**
     * Phase 7-1: 大規模シミュレーションモードかどうかを取得する
     * @return 大規模モードならtrue
     */
    public static boolean isLargeScaleMode() {
        return isLargeScaleMode;
    }

    /**
     * MemoryMode: カスタムスケールディレクトリを設定する。
     * null を設定すると isLargeScaleMode に基づくデフォルト動作に戻る。
     * 例: "memory_polling" / "memory_eventdriven"
     */
    public static void setCustomScaleDir(String dir) {
        customScaleDir = dir;
        syncSimulationContext();
    }

    /** MemoryMode: カスタムスケールディレクトリを取得する */
    public static String getCustomScaleDir() {
        return customScaleDir;
    }

    /**
     * Phase 8: 統計的シミュレーションモードを設定する
     * @param isStatistical 統計的シミュレーションモードかどうか
     */
    public static void setStatisticalSimulationMode(boolean isStatistical) {
        isStatisticalSimulationMode = isStatistical;
        LogManager.getInstance().log("Phase 8: 統計的シミュレーションモードを " + (isStatistical ? "有効" : "無効") + " に設定");
    }

    /**
     * Phase 8: 統計的シミュレーションモードかどうかを取得する
     * @return 統計的シミュレーションモードならtrue
     */
    public static boolean isStatisticalSimulationMode() {
        return isStatisticalSimulationMode;
    }

    /**
     * G_0（初期ネットワーク）と G_N（現在ネットワーク）の構造を検証する
     * 差分が CAPACITY のみであれば有効と判定する
     *
     * @param initial G_0 のトポロジデータ
     * @param current G_N のトポロジデータ
     * @return null=有効, String=エラーメッセージ
     */
    private static String validateNetworkStructure(
            TopologyFileReader.TopologyData initial,
            TopologyFileReader.TopologyData current) {

        // ノード数チェック
        if (initial.nodeCount != current.nodeCount) {
            return "ノード数が異なります（G_0=" + initial.nodeCount + ", G_N=" + current.nodeCount + "）";
        }

        // ノード情報チェック（id / x / y / districtType）
        if (initial.nodes.size() != current.nodes.size()) {
            return "ノードリストのサイズが異なります";
        }
        for (int i = 0; i < initial.nodes.size(); i++) {
            TopologyFileReader.NodeInfo a = initial.nodes.get(i);
            TopologyFileReader.NodeInfo b = current.nodes.get(i);
            if (a.id != b.id) {
                return "ノードIDが異なります（インデックス" + i + ": G_0=" + a.id + ", G_N=" + b.id + "）";
            }
            if (Math.abs(a.x - b.x) > 1e-6) {
                return "ノード座標Xが異なります（ノード" + a.id + ": G_0=" + a.x + ", G_N=" + b.x + "）";
            }
            if (Math.abs(a.y - b.y) > 1e-6) {
                return "ノード座標Yが異なります（ノード" + a.id + ": G_0=" + a.y + ", G_N=" + b.y + "）";
            }
            if (a.districtType != b.districtType) {
                return "地区タイプが異なります（ノード" + a.id + ": G_0=" + a.districtType + ", G_N=" + b.districtType + "）";
            }
        }

        // リンク数チェック
        if (initial.links.size() != current.links.size()) {
            return "リンク数が異なります（G_0=" + initial.links.size() + ", G_N=" + current.links.size() + "）";
        }

        // リンク構造チェック（source / dest / distance / lTubeLength）
        // "source-dest" をキーに Map 化して順序非依存で比較
        java.util.Map<String, TopologyFileReader.LinkInfo> initialLinkMap = new java.util.HashMap<>();
        for (TopologyFileReader.LinkInfo link : initial.links) {
            initialLinkMap.put(link.source + "-" + link.dest, link);
        }
        for (TopologyFileReader.LinkInfo bLink : current.links) {
            String key = bLink.source + "-" + bLink.dest;
            TopologyFileReader.LinkInfo aLink = initialLinkMap.get(key);
            if (aLink == null) {
                return "G_N にリンク(" + bLink.source + "→" + bLink.dest + ") が存在しますが G_0 に存在しません";
            }
            if (Math.abs(aLink.distance - bLink.distance) > 1e-6) {
                return "リンク(" + bLink.source + "→" + bLink.dest + ") の distance が異なります"
                     + "（G_0=" + aLink.distance + ", G_N=" + bLink.distance + "）";
            }
            if (Math.abs(aLink.lTubeLength - bLink.lTubeLength) > 1e-6) {
                return "リンク(" + bLink.source + "→" + bLink.dest + ") の lTubeLength が異なります"
                     + "（G_0=" + aLink.lTubeLength + ", G_N=" + bLink.lTubeLength + "）";
            }
            // capacity は異なっても OK
        }

        return null; // バリデーション通過
    }

    /**
     * SimulationContext を現在の設定値で同期する。
     * setLargeScaleMode / setCustomScaleDir / setRouteSearchMethod 変更時に呼び出す。
     */
    private static void syncSimulationContext() {
        SimulationContext ctx = SimulationContext.getInstance();
        ctx.setResultDir(getResultDir());
        ctx.setLargeScaleMode(isLargeScaleMode);
        if (server != null) {
            ctx.setLinkAccessor(server);
        }
    }

    /**
     * Phase 8: 結果出力ディレクトリを取得する
     * Phase 9: 環境変数RESULT_DIRが設定されている場合はそのディレクトリを使用
     * @return 結果出力ディレクトリのパス
     */
    public static String getResultDir() {
        // MemoryMode: customScaleDir が設定されている場合は優先使用
        String scaleDir = (customScaleDir != null) ? customScaleDir
                          : (isLargeScaleMode ? "large_scale" : "small_scale");
        // Phase 9: 環境変数RESULT_DIRが設定されている場合は、method名のサブディレクトリを使用
        String envResultDir = System.getenv("RESULT_DIR");
        if (envResultDir != null && !envResultDir.isEmpty()) {
            return envResultDir + "/" + scaleDir + "/" + currentMethod.getName();
        }
        // デフォルト動作
        return "src/result/" + scaleDir + "/" + currentMethod.getName();
    }

    /**
     * Phase 3b-6: Redisワーカーを初期化する
     *
     * containerMode=false (make run): 従来通り同一JVM内でFlightScheduler/AsyncUAVWorkerを起動
     * containerMode=true  (make docker-run): Redis Hash/Pub/Sub経由で別コンテナのワーカーと通信
     */
    static void initializeRedisWorker() {
        try {
            if (containerMode) {
                initializeRedisWorkerContainer();
            } else {
                initializeRedisWorkerInProcess();
            }
        } catch (Exception e) {
            System.err.println("✗ Redisワーカー初期化失敗。終了します: " + e.getMessage());
            LogManager.getInstance().error("Redisワーカー初期化失敗", e);
            System.exit(1);
        }
    }

    /**
     * 従来の同一JVMモード: FlightScheduler/AsyncUAVWorkerを直接起動
     */
    private static void initializeRedisWorkerInProcess() {
        // 既存ワーカーを停止（RESET 時の蓄積防止）
        if (!asyncWorkers.isEmpty()) {
            LogManager.getInstance().log("Phase 3b-10: 既存ワーカー(" + asyncWorkers.size() + "台)を停止します");
            for (AsyncUAVWorker worker : asyncWorkers) {
                worker.stop();
            }
        }
        if (workerExecutor != null && !workerExecutor.isShutdown()) {
            workerExecutor.shutdownNow();
        }

        // Phase 3b-8: セッションIDを生成（古いプロセスからのジョブを無視するため）
        currentSessionId = UUID.randomUUID().toString().substring(0, 8);
        LogManager.getInstance().log("Phase 3b-8: 新しいセッションID生成: " + currentSessionId);

        // FlightSchedulerを初期化
        flightScheduler = FlightScheduler.getInstance();
        flightScheduler.resetCounters();
        flightScheduler.setSessionId(currentSessionId);

        // 完了リスナーを開始
        completionListener = new UAVCompletionListener();
        completionListener.startListening();

        // LinkStatusEventSubscriberを起動（FlightSchedulerからのPub/Subイベントを受信）
        if (linkStatusSubscriber != null) {
            linkStatusSubscriber.stopListening();
        }
        linkStatusSubscriber = new LinkStatusEventSubscriber();
        linkStatusSubscriber.startListening();

        // Phase 3b-10: AsyncUAVWorker x4をバックグラウンドで起動
        workerExecutor = Executors.newFixedThreadPool(WORKER_COUNT);
        asyncWorkers.clear();
        for (int i = 0; i < WORKER_COUNT; i++) {
            AsyncUAVWorker worker = new AsyncUAVWorker("async-worker-" + (i + 1));
            asyncWorkers.add(worker);
            workerExecutor.submit(() -> worker.start());
        }
        LogManager.getInstance().log("Phase 3b-10: " + WORKER_COUNT + "ワーカーを起動しました");

        // ジョブキューをクリア
        UAVJobQueue jobQueue = new UAVJobQueue();
        jobQueue.clearQueue();

        // 待機キューをクリア
        WaitingUAVManager waitingManager = new WaitingUAVManager();
        waitingManager.clearAll();

        // リンク容量をRedisに初期化
        initializeLinkCapacities();

        System.out.println("✓ Redisワーカーを起動しました (workers=" + WORKER_COUNT + ", セッションID: " + currentSessionId + ")");
        LogManager.getInstance().log("Phase 3b-6: Redisワーカー初期化完了 (in-process)");
    }

    /**
     * コンテナモード: Redis Hash/Pub/Sub経由で別コンテナのワーカーと通信
     */
    private static void initializeRedisWorkerContainer() {
        // 既存のLinkStatusSubscriberを停止
        if (linkStatusSubscriber != null) {
            linkStatusSubscriber.stopListening();
        }

        // Phase 3b-8: セッションIDを生成
        currentSessionId = UUID.randomUUID().toString().substring(0, 8);
        LogManager.getInstance().log("Phase 3b-8: 新しいセッションID生成: " + currentSessionId);

        // Redis Hashにセッション設定を書き込み（ワーカーがこれを読んで初期化する）
        RedissonClient redisClient = RedisConnectionManager.getInstance().getClient();
        RMap<String, String> sessionConfig = redisClient.getMap("session:config");
        sessionConfig.put("sessionId", currentSessionId);
        sessionConfig.put("compressionFactor", "1.0");
        sessionConfig.put("resultDir", SimulationContext.getInstance().getResultDir());
        sessionConfig.put("largeScaleMode", String.valueOf(SimulationContext.getInstance().isLargeScaleMode()));
        sessionConfig.put("status", "RUNNING");
        LogManager.getInstance().log("Phase 3b-6: セッション設定をRedis Hashに書き込みました");

        // LinkStatusEventSubscriberを起動（workerからのリンク状態イベントを受信）
        linkStatusSubscriber = new LinkStatusEventSubscriber();
        linkStatusSubscriber.startListening();

        // ジョブキューをクリア
        UAVJobQueue jobQueue = new UAVJobQueue();
        jobQueue.clearQueue();

        // 待機キューをクリア（Redis直接操作）+ カウンタリセット
        redisClient.getKeys().deleteByPattern("waiting:link:*");
        redisClient.getKeys().deleteByPattern("waiting:path:*");
        try {
            redisClient.getAtomicLong("counter:waiting:link:total").set(0);
            redisClient.getAtomicLong("counter:waiting:path:total").set(0);
        } catch (Exception e) {
            // カウンタキーが未作成の場合は無視
        }

        // リンク容量をRedisに初期化
        initializeLinkCapacities();

        // 完了カウンタをリセット
        shared.redis.UAVCompletedCounter.reset();

        // Pub/Subでワーカーにセッション開始を通知
        RTopic controlTopic = redisClient.getTopic("session:control", StringCodec.INSTANCE);
        controlTopic.publish("START:" + currentSessionId);

        System.out.println("✓ Redisセッションを初期化しました (セッションID: " + currentSessionId + ", コンテナモード)");
        LogManager.getInstance().log("Phase 3b-6: Redisワーカー初期化完了 (container)");
    }

    /**
     * Phase 3b-8: 現在のセッションIDを取得する
     * @return セッションID（Redisモードでない場合はnull）
     */
    public static String getCurrentSessionId() {
        return currentSessionId;
    }

    /**
     * Phase 3b-6: リンク容量をRedisに初期化する
     */
    private static void initializeLinkCapacities() {
        try {
            LinkCapacityManager capacityManager = new LinkCapacityManager();
            int initialized = 0;

            // すべてのリンク容量を初期化
            for (int i = 0; i < nodeNum; i++) {
                for (int j = 0; j < nodeNum; j++) {
                    if (server.getLink(i, j) != null) {
                        double capacity = server.getLink(i, j).getCapacity();
                        capacityManager.saveCapacity(i, j, capacity);
                        initialized++;
                    }
                }
            }

            LogManager.getInstance().log("Phase 3b-6: " + initialized + "件のリンク容量をRedisに初期化しました");
        } catch (Exception e) {
            LogManager.getInstance().error("Phase 3b-6: リンク容量初期化エラー", e);
        }
    }

    /**
     * Phase 3b-6: Redisワーカーを停止する
     */
    private static void shutdownRedisWorker() {
        try {
            if (containerMode) {
                // コンテナモード: Pub/Subでワーカーにシャットダウンを通知
                RedissonClient redisClient = RedisConnectionManager.getInstance().getClient();
                RTopic controlTopic = redisClient.getTopic("session:control", StringCodec.INSTANCE);
                controlTopic.publish("SHUTDOWN:" + currentSessionId);

                RMap<String, String> sessionConfig = redisClient.getMap("session:config");
                sessionConfig.put("status", "STOPPED");
            } else {
                // 同一JVMモード: ワーカーを直接停止
                for (AsyncUAVWorker worker : asyncWorkers) {
                    if (worker != null) {
                        worker.stop();
                    }
                }
                asyncWorkers.clear();

                if (workerExecutor != null) {
                    workerExecutor.shutdownNow();
                    workerExecutor.awaitTermination(5, TimeUnit.SECONDS);
                }

                if (completionListener != null) {
                    completionListener.stopListening();
                }

                FlightScheduler.resetInstance();
            }

            // LinkStatusEventSubscriberを停止（共通）
            if (linkStatusSubscriber != null) {
                linkStatusSubscriber.stopListening();
            }

            LogManager.getInstance().log("Phase 3b-10: " + WORKER_COUNT + "ワーカーをシャットダウンしました");
        } catch (Exception e) {
            LogManager.getInstance().error("Phase 3b-10: Redisワーカーシャットダウンエラー", e);
        }
    }

    /**
     * 可視化サーバープロセスを停止する。
     * 起動していない場合は何もしない。
     */
    private static void shutdownVizServer() {
        if (vizServerProcess != null && vizServerProcess.isAlive()) {
            vizServerProcess.destroy();
            LogManager.getInstance().log("VizServer: 可視化サーバーを停止しました");
            vizServerProcess = null;
        }
    }


    /**
     * Phase 7-7: シミュレーション設定を適用する
     */
    private static void applySimulationConfig() {
        if (!SimulationConfig.isLoaded()) {
            return;
        }

        SimulationConfig config = SimulationConfig.getInstance();

        // スナップショット間隔を設定
        int snapshotIntervalSec = config.getSnapshotIntervalSec();
        LinkStatusRecorder.getInstance().setSnapshotIntervalSeconds(snapshotIntervalSec);
        LogManager.getInstance().log("Phase 7-7: スナップショット間隔を " + snapshotIntervalSec + " 秒に設定");

        // トポロジパスが指定されていれば表示（実際の適用はCUI前に行う必要があるため警告）
        if (config.getTopologyPath() != null) {
            LogManager.getInstance().log("Phase 7-7: 設定ファイルでトポロジが指定されています: " + config.getTopologyPath());
        }

        // 経路探索手法が指定されていれば適用
        if (config.getRouteSearchMethod() != null) {
            String methodName = config.getRouteSearchMethod();
            for (RouteSearchMethod method : RouteSearchMethod.values()) {
                if (method.getName().equalsIgnoreCase(methodName)) {
                    setRouteSearchMethod(method);
                    LogManager.getInstance().log("Phase 7-7: 経路探索手法を " + method.getName() + " に設定");
                    break;
                }
            }
        }
    }

    /**
     * トポロジをPNG画像として出力する
     * Pythonスクリプトを呼び出して描画を行う
     *
     * @param topologyFilePath トポロジファイルのパス
     * @param isLargeScale 大規模モードかどうか（true=シンプル表示、false=詳細表示）
     */
    private static void renderTopologyImage(String topologyFilePath, boolean isLargeScale) {
        try {
            // 出力ファイル名を生成
            String baseName = new File(topologyFilePath).getName();
            if (baseName.contains(".")) {
                baseName = baseName.substring(0, baseName.lastIndexOf('.'));
            }
            String outputPath = "output/topology_" + baseName + ".png";

            System.out.println("トポロジ画像を生成しています...");
            System.out.println("  モード: " + (isLargeScale ? "シンプル（大規模向け）" : "詳細（小規模向け）"));

            // Pythonスクリプトを実行（venv優先、なければシステムPython）
            String pythonCmd = new File(".venv/bin/python").exists() ? ".venv/bin/python" : "python3";
            String modeArg = isLargeScale ? "--simple" : "--detailed";
            ProcessBuilder pb = new ProcessBuilder(
                pythonCmd,
                "scripts/plot_topology.py",
                topologyFilePath,
                outputPath,
                modeArg
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();

            // 出力を読み取り
            try (BufferedReader processReader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = processReader.readLine()) != null) {
                    System.out.println("  " + line);
                }
            }

            int exitCode = process.waitFor();
            if (exitCode == 0) {
                System.out.println("トポロジ画像を保存しました: " + outputPath);
            } else {
                System.err.println("トポロジ画像の生成に失敗しました (exit code: " + exitCode + ")");
                System.err.println("必要なPythonライブラリがインストールされているか確認してください:");
                System.err.println("  pip install matplotlib networkx");
            }

        } catch (IOException | InterruptedException e) {
            System.err.println("トポロジ画像の生成中にエラーが発生しました: " + e.getMessage());
            System.err.println("Python3がインストールされているか確認してください。");
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void routeRequest(Client client) throws IOException {
        // Phase 8-Debug: routeRequest開始ログ
        String routeOp = "nodeConfigureToPajek";
        try {
            // Pajekファイルにネットワークトポロジーを出力
            String pajekPath = SimulationContext.getInstance().getResultDir() + "/practice.net";
            server.nodeConfigureToPajek(pajekPath, client, beaconCluster);

            routeOp = "run_" + currentMethod.getName();
            // MemoryMode: メモリシミュレーターに委譲
            if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                PollingMemorySimulator.getInstance().routeRequest(
                    client, clientController, server, currentMethod.getName(), num_loop);
            } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                EventDrivenMemorySimulator.getInstance().routeRequest(
                    client, server, currentMethod.getName(), num_loop);
            } else {
                // Redis モード: 従来の switch
                switch (currentMethod) {
                    case DIJKSTRA:
                        server.run_Dijkstra(client, clientController);
                        break;
                    case PS:
                        server.run_PS(client, clientController, num_loop);
                        break;
                    case HYBRID:
                        server.run_Hybrid(client, clientController, num_loop);
                        break;
                    case BINARY:
                        server.run_Binary(client, clientController, num_loop);
                        break;
                    case BISECTIONAL_PGEPS:
                        server.run_BisectionalPGEPS(client, clientController, num_loop);
                        break;
                    case STEP_CONTROLLED_PGEPS:
                        server.run_StepControlledPGEPS(client, clientController, num_loop);
                        break;
                    case SIGMOID_BISECTIONAL_PGEPS:
                        server.run_SigmoidBisectionalPGEPS(client, clientController, num_loop);
                        break;
                    case EPS:
                    default:
                        server.run_EPS(client, clientController, num_loop);
                        break;
                }
            }
        } catch (IOException e) {
            // Phase 8-Debug: routeRequest内のIOException詳細ログ
            LogManager.getInstance().error("routeRequest IOException at " + routeOp + " for client " + client.getId(), e);
            // StatisticalSimulationControllerにも記録
            try {
                StatisticalSimulationController statController = StatisticalSimulationController.getInstance();
                if (statController != null) {
                    statController.logDiagnostic("ROUTE_REQUEST_ERROR",
                        String.format("operation=%s,client=%d,source=%d,dest=%d,error=%s",
                            routeOp, client.getId(),
                            client.getFlow().getSource().getId(),
                            client.getFlow().getDestination().getId(),
                            e.getMessage()));
                }
            } catch (Exception ignored) {}
            throw e; // 再スロー
        } catch (RuntimeException e) {
            // Phase 8-Debug: routeRequest内のRuntimeException詳細ログ
            LogManager.getInstance().error("routeRequest RuntimeException at " + routeOp + " for client " + client.getId(), e);
            try {
                StatisticalSimulationController statController = StatisticalSimulationController.getInstance();
                if (statController != null) {
                    statController.logDiagnostic("ROUTE_REQUEST_ERROR",
                        String.format("operation=%s,client=%d,source=%d,dest=%d,error=%s,type=RuntimeException",
                            routeOp, client.getId(),
                            client.getFlow().getSource().getId(),
                            client.getFlow().getDestination().getId(),
                            e.getMessage()));
                }
            } catch (Exception ignored) {}
            throw e; // 再スロー
        }
    }

    /**
     * Phase 5-2: 非同期ルートリクエスト用ExecutorServiceを初期化
     */
    private static void initializeRouteRequestExecutor() {
        if (routeRequestExecutor == null || routeRequestExecutor.isShutdown()) {
            routeRequestExecutor = Executors.newFixedThreadPool(ROUTE_REQUEST_THREAD_COUNT, r -> {
                Thread t = new Thread(r, "RouteRequestExecutor");
                t.setDaemon(true);
                return t;
            });
            LogManager.getInstance().log("Phase 5-2: 非同期ルートリクエストExecutorを初期化しました (threads=" + ROUTE_REQUEST_THREAD_COUNT + ")");
        }
    }

    /**
     * Phase 5-2: 非同期ルートリクエスト用ExecutorServiceをシャットダウン
     */
    private static void shutdownRouteRequestExecutor() {
        if (routeRequestExecutor != null && !routeRequestExecutor.isShutdown()) {
            routeRequestExecutor.shutdown();
            try {
                if (!routeRequestExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                    routeRequestExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                routeRequestExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            LogManager.getInstance().log("Phase 5-2: 非同期ルートリクエストExecutorをシャットダウンしました");
        }
    }

    /**
     * Phase 5-2: 経路探索を非同期で実行
     * リトライ待ち中でも新しいクライアント生成をブロックしない
     *
     * @param client クライアント
     * @param postRouteAction 経路探索完了後に実行するアクション（nullの場合は何もしない）
     */
    public void routeRequestAsync(Client client, Runnable postRouteAction) {
        if (routeRequestExecutor == null || routeRequestExecutor.isShutdown()) {
            initializeRouteRequestExecutor();
        }

        routeRequestExecutor.submit(() -> {
            try {
                routeRequest(client);
                if (postRouteAction != null) {
                    postRouteAction.run();
                }
            } catch (IOException e) {
                LogManager.getInstance().error("Phase 5-2: 非同期ルートリクエストでIOエラー (client" + client.getId() + ")", e);
            } catch (RuntimeException e) {
                LogManager.getInstance().error("Phase 5-2: 非同期ルートリクエストでRuntimeException (client" + client.getId() + ")", e);
            }
        });

        LogManager.getInstance().log("Phase 5-2: client" + client.getId() + " のルートリクエストを非同期で発行しました");
    }

    // =====================================================================
    // ベンチマーク bench1: イベント処理スループット計測
    //
    // 目的: 事前生成した全イベントを処理し終えるまでのwall-clock時間を計測する。
    //       ドレイン（飛行中UAVの完了待ち）は行わない。
    //
    // 環境変数:
    //   BENCH_CF     = 圧縮倍率 (5, 10, 50, 100, 1000)
    //   BENCH_WORKER = ワーカーモード (1=Redis, 2=MemoryPolling, 3=MemoryEvent)
    // =====================================================================
    private static void runBenchmark1() throws Exception {
        BufferedReader benchReader = new BufferedReader(new InputStreamReader(System.in));

        System.out.println("=== ベンチマーク bench1: イベント処理スループット計測 ===");
        System.out.println("  事前生成した1時間分の全イベントを処理するwall-clock時間を計測します。");
        System.out.println("  ドレイン（飛行中UAVの完了待ち）は行いません。\n");

        // ワーカーモード選択
        int workerModeId = 1;
        if (containerMode) {
            System.out.println("ワーカーモード: Redis（コンテナモード）");
        } else {
            System.out.println("ワーカーモードを選択してください:");
            System.out.println("  1: Redis");
            System.out.println("  2: MemoryPolling");
            System.out.println("  3: MemoryEventDriven");
            try {
                String input = benchReader.readLine();
                if (input != null && !input.trim().isEmpty()) {
                    workerModeId = Integer.parseInt(input.trim());
                    if (workerModeId < 1 || workerModeId > 3) workerModeId = 1;
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。Redisモードを使用します。");
            }
        }
        WorkerMode benchWorkerMode = WorkerMode.fromId(workerModeId);

        // 倍速選択
        System.out.println("\n倍速を選択してください:");
        System.out.println("  1: 1倍速    (理論: 3600000 ms)  ※基準");
        System.out.println("  2: 5倍速    (理論: 720000 ms)");
        System.out.println("  3: 10倍速   (理論: 360000 ms)");
        System.out.println("  4: 50倍速   (理論: 72000 ms)");
        System.out.println("  5: 100倍速  (理論: 36000 ms)");
        System.out.println("  6: 500倍速  (理論: 7200 ms)");
        System.out.println("  7: 1000倍速 (理論: 3600 ms)");
        System.out.println("  8: 任意倍率 (1〜10000)");
        int cfChoice = 4; // デフォルト: 50倍速
        try {
            String input = benchReader.readLine();
            if (input != null && !input.trim().isEmpty()) {
                cfChoice = Integer.parseInt(input.trim());
                if (cfChoice < 1 || cfChoice > 8) cfChoice = 4;
            }
        } catch (NumberFormatException e) {
            System.out.println("無効な入力です。50倍速を使用します。");
        }
        double benchCF;
        if (cfChoice == 8) {
            System.out.println("圧縮倍率を入力してください (1〜10000):");
            benchCF = 50;
            try {
                String customInput = benchReader.readLine();
                if (customInput != null && !customInput.trim().isEmpty()) {
                    int parsed = Integer.parseInt(customInput.trim());
                    if (parsed >= 1 && parsed <= 10000) {
                        benchCF = parsed;
                    } else {
                        System.out.println("範囲外です。デフォルト 50 を使用します。");
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。デフォルト 50 を使用します。");
            }
        } else {
            final double[] cfValues = {1, 5, 10, 50, 100, 500, 1000};
            benchCF = cfValues[cfChoice - 1];
        }

        System.out.println("\n--- 設定確認 ---");
        System.out.println("  ワーカーモード: " + benchWorkerMode.getName());
        System.out.println("  圧縮倍率: " + (int) benchCF + "x");
        System.out.println("  理論wall-clock: " + String.format("%.0f", 3600.0 / benchCF * 1000) + " ms");
        System.out.println("  コンテナモード: " + containerMode);

        BoundaryController boundaryController = new BoundaryController();

        // ベンチマークモード有効化（UAV投入間隔0等）
        benchmarkMode = true;

        // ログ無効
        setLoggingMode(LoggingMode.DISABLED);

        // 大規模モード + koriyamaトポロジ固定
        setLargeScaleMode(true);
        String topologyFilePath = "config/topology/koriyama_topology.txt";
        System.out.println("  トポロジ: " + topologyFilePath);

        TopologyFileReader.TopologyData topologyData =
            TopologyFileReader.readTopologyFile(topologyFilePath);
        MaxFlowSolver.computeAll(topologyData, topologyFilePath, true);
        EffectiveResistanceSolver.compute(topologyData);
        EffectiveResistanceSolver.outputPLimitFile(
                MaxFlowSolver.getMaxFlowMatrix(),
                BisectionalPressureGuidedEPSRouteSearcher.ALPHA,
                BisectionalPressureGuidedEPSRouteSearcher.BETA,
                topologyFilePath, true);

        boundaryController.setNodeNum(topologyData.nodeCount);
        beaconCluster = new BeaconCluster(topologyData);
        server = new ServerController(beaconCluster, topologyData);
        server.initializeRouteSearchers();
        syncSimulationContext();
        boundaryController.setNetworkTopology();

        // 経路探索手法を選択
        System.out.println("経路探索手法を選択してください:");
        System.out.println("  1: Dijkstra");
        System.out.println("  2: PS");
        System.out.println("  6: Bisectional PG-EPS");
        int methodChoice = 1; // デフォルト: Dijkstra
        try {
            String methodInput = benchReader.readLine();
            if (methodInput != null && !methodInput.trim().isEmpty()) {
                methodChoice = Integer.parseInt(methodInput.trim());
            }
        } catch (NumberFormatException e) {
            System.out.println("無効な入力です。Dijkstraを使用します。");
        }
        RouteSearchMethod benchMethod = RouteSearchMethod.fromId(methodChoice);
        setRouteSearchMethod(benchMethod);
        System.out.println("  経路探索: " + benchMethod.getName());

        // ワーカー初期化
        setWorkerMode(benchWorkerMode);
        if (currentWorkerMode == WorkerMode.REDIS) {
            if (!RedisConnectionManager.getInstance().isConnected()) {
                System.err.println("✗ Redis未接続のため終了します。");
                System.exit(1);
            }
            initializeRedisWorker();
        } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
            PollingMemorySimulator.getInstance().initialize(server, clientController, beaconCluster);
        } else {
            EventDrivenMemorySimulator.getInstance().initialize(server, clientController, beaconCluster);
        }

        // 統計的シミュレーション設定（seed=12345, 1時間, λ=5秒, 10機/回）
        setStatisticalSimulationMode(true);
        if (!StatisticalSimulationConfig.loadDefault()) {
            System.out.println("⚠ 設定ファイルの読み込みに失敗しました。デフォルト設定を使用します。");
        }
        StatisticalSimulationConfig statConfig = StatisticalSimulationConfig.getInstance();

        // compressionFactor をセット
        double compressionFactor = benchCF;
        if (currentWorkerMode == WorkerMode.REDIS) {
            if (containerMode) {
                RedissonClient redisClient = RedisConnectionManager.getInstance().getClient();
                RMap<String, String> sessionConfig = redisClient.getMap("session:config");
                sessionConfig.put("compressionFactor", String.valueOf(compressionFactor));
                RTopic controlTopic = redisClient.getTopic("session:control", StringCodec.INSTANCE);
                controlTopic.publish("SET_COMPRESSION:" + compressionFactor);
            } else {
                FlightScheduler.getInstance().setCompressionFactor(compressionFactor);
            }
        } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
            MemoryFlightScheduler.getInstance().setCompressionFactor(compressionFactor);
        } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
            PollingMemorySimulator.getInstance().setCompressionFactor(compressionFactor);
        }

        // StatisticalSimulationController を初期化
        StatisticalSimulationController statController = StatisticalSimulationController.getInstance();
        statController.initialize(statConfig, nodeNum, beaconCluster);
        statController.setCompressionFactor(compressionFactor);

        // LinkStatusRecorder開始
        LinkStatusRecorder.getInstance().setSnapshotIntervalSeconds(statConfig.getSnapshotIntervalSec());
        LinkStatusRecorder.getInstance().startSimulation();

        // Redis ドレインカウンターリセット
        if (currentWorkerMode == WorkerMode.REDIS) {
            shared.redis.UAVFlightCounter.reset();
        }

        // パフォーマンスサンプラー開始
        LogManager.getInstance().initMemoryLog();
        PerformanceSampler perfSampler = new PerformanceSampler();
        perfSampler.setDaemon(true);
        perfSampler.start();

        // コントローラー開始
        statController.start();

        // スケジュール事前生成
        List<ClientScheduleLoader.ScheduleEntry> schedule =
            statController.preGenerateSchedule(statConfig.getDurationSeconds());

        // 非同期ルートリクエストExecutor初期化
        initializeRouteRequestExecutor();

        System.out.println("  スケジュール: " + schedule.size() + "クライアント, "
            + statController.getTotalUavCount() + " UAV");
        System.out.println("\n[bench1] 計測開始...");

        // Redis commandstats (before)
        java.util.Map<String, long[]> cmdStatsBefore = null;
        if (benchWorkerMode == WorkerMode.REDIS) {
            cmdStatsBefore = fetchRedisCommandStats();
        }

        // === メインループ ===
        long loopWallClockStart = System.currentTimeMillis();
        long theoreticalMs = (long)(3600.0 / compressionFactor * 1000);

        if (benchWorkerMode == WorkerMode.MEMORY_POLLING) {
            // --- MemoryPolling: 3600 tick 完了で終了 ---
            // スケジュール発行は別スレッドで並行実行
            final int totalTicks = 3600;
            Thread scheduleThread = new Thread(() -> {
                double cumSimSec = 0.0;
                int count = 0;
                for (ClientScheduleLoader.ScheduleEntry entry : schedule) {
                    count++;
                    cumSimSec += entry.intervalAfterSec;
                    long targetWallMs = loopWallClockStart
                        + (long)(cumSimSec * 1000.0 / compressionFactor);
                    long sleepMs = targetWallMs - System.currentTimeMillis();
                    if (sleepMs > 1) {
                        try { Thread.sleep(sleepMs); } catch (InterruptedException e) { return; }
                    }
                    Client c = boundaryController.createClientFromSchedule(entry);
                    synchronized (passedClient) { passedClient.add(c); }
                    if (count == 1) { clientController.startTimer(); }
                    final Client cc = c;
                    boundaryController.routeRequestAsync(cc, () -> {
                        LogManager.getInstance().log("bench1: client" + cc.getId() + " 経路探索完了");
                    });
                }
            }, "bench1-schedule-feeder");
            scheduleThread.setDaemon(true);
            scheduleThread.start();

            // メインスレッド: tickCount >= 3600 を待機
            long lastLogTick = 0;
            while (PollingMemorySimulator.getInstance().getTickCount() < totalTicks) {
                Thread.sleep(10);
                long currentTick = PollingMemorySimulator.getInstance().getTickCount();
                if (currentTick - lastLogTick >= 360) {
                    long elapsedMs = System.currentTimeMillis() - loopWallClockStart;
                    System.out.printf("[bench1] tick %d/%d (%d ms elapsed)%n",
                        currentTick, totalTicks, elapsedMs);
                    lastLogTick = currentTick;
                }
            }
            scheduleThread.interrupt();
        } else {
            // --- Redis / MemoryEventDriven: スケジュール全件発行で終了 ---
            double cumSimSec = 0.0;
            int loopCount = 0;
            for (ClientScheduleLoader.ScheduleEntry entry : schedule) {
                loopCount++;
                cumSimSec += entry.intervalAfterSec;

                // 壁時計ターゲットまでスリープ
                long targetWallMs = loopWallClockStart
                    + (long)(cumSimSec * 1000.0 / compressionFactor);
                long sleepMs = targetWallMs - System.currentTimeMillis();
                if (sleepMs > 1) {
                    Thread.sleep(sleepMs);
                }

                client = boundaryController.createClientFromSchedule(entry);

                synchronized (passedClient) {
                    passedClient.add(client);
                }

                if (loopCount == 1) {
                    clientController.startTimer();
                }

                // 非同期ルートリクエスト
                final Client currentClient = client;
                boundaryController.routeRequestAsync(client, () -> {
                    LogManager.getInstance().log("bench1: client" + currentClient.getId() + " 経路探索完了");
                });

                // 100回ごとに進捗表示
                if (loopCount % 100 == 0) {
                    long elapsedMs = System.currentTimeMillis() - loopWallClockStart;
                    System.out.printf("[bench1] %d/%d (%d ms elapsed, simSec=%.0f)%n",
                        loopCount, schedule.size(), elapsedMs, cumSimSec);
                }
            }
        }

        long loopElapsedMs = System.currentTimeMillis() - loopWallClockStart;

        // 非同期ルートリクエストExecutorの完了を待機
        shutdownRouteRequestExecutor();

        long routeElapsedMs = System.currentTimeMillis() - loopWallClockStart;
        System.out.println("[bench1] ループ完了: " + loopElapsedMs + " ms, 経路探索完了: " + routeElapsedMs + " ms");

        // ドレイン: 全UAV飛行完了を待機
        System.out.println("[bench1] ドレイン待機開始...");
        if (benchWorkerMode == WorkerMode.REDIS) {
            waitForRedisDrain();
        } else if (benchWorkerMode == WorkerMode.MEMORY_EVENT) {
            EventDrivenMemorySimulator.getInstance().waitForDrain();
        } else if (benchWorkerMode == WorkerMode.MEMORY_POLLING) {
            PollingMemorySimulator.getInstance().waitForDrain();
        }

        long totalElapsedMs = System.currentTimeMillis() - loopWallClockStart;

        // パフォーマンスサンプラー停止
        perfSampler.running = false;

        // === 結果出力 ===
        System.out.println("\n=== bench1 結果 ===");
        System.out.println("  圧縮倍率: " + (int) compressionFactor + "x");
        System.out.println("  ワーカーモード: " + benchWorkerMode.getName());
        System.out.println("  理論wall-clock: " + theoreticalMs + " ms");
        System.out.println("  ループ経過: " + loopElapsedMs + " ms");
        System.out.println("  経路探索完了: " + routeElapsedMs + " ms");
        System.out.println("  全UAV完了(drain込): " + totalElapsedMs + " ms");
        System.out.println("  クライアント数: " + schedule.size());
        System.out.println("  総UAV数: " + statController.getTotalUavCount());
        System.out.println("  ピークメモリ: " + String.format("%.1f", perfSampler.getPeakMemoryMB()) + " MB");

        // ベンチマークCSV出力
        String benchCsvPath = RESULT_BASE_DIR + "/bench1_result.csv";
        boolean isNewFile = !new File(benchCsvPath).exists();
        try (FileWriter fw = new FileWriter(benchCsvPath, true)) {
            if (isNewFile) {
                fw.write("mode,compressionFactor,theoreticalMs,loopElapsedMs,routeElapsedMs,totalElapsedMs,"
                    + "clients,totalUAVs,peakMemoryMB,avgCpuPercent\n");
            }
            fw.write(String.format("%s,%d,%d,%d,%d,%d,%d,%d,%.1f,%.1f\n",
                benchWorkerMode.getName().replaceAll("[（）]", ""),
                (int) compressionFactor,
                theoreticalMs,
                loopElapsedMs,
                routeElapsedMs,
                totalElapsedMs,
                schedule.size(),
                statController.getTotalUavCount(),
                perfSampler.getPeakMemoryMB(),
                perfSampler.getAvgCpuPercent()));
        }
        System.out.println("  結果CSV: " + benchCsvPath);

        // Redis commandstats (after) — ドレイン完了後に差分出力
        if (benchWorkerMode == WorkerMode.REDIS && cmdStatsBefore != null) {
            java.util.Map<String, long[]> cmdStatsAfter = fetchRedisCommandStats();
            String statsCsvPath = RESULT_BASE_DIR + "/bench1_commandstats_cf" + (int) compressionFactor + ".csv";
            writeCommandStatsDiff(cmdStatsBefore, cmdStatsAfter, statsCsvPath, statController.getTotalUavCount());
        }

        // クリーンアップ
        benchmarkMode = false;
        LinkStatusRecorder.getInstance().stopSimulation();
        if (currentWorkerMode == WorkerMode.REDIS) {
            shutdownRedisWorker();
        } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
            EventDrivenMemorySimulator.getInstance().shutdown();
        } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
            PollingMemorySimulator.getInstance().shutdown();
        }

        System.out.println("\n[bench1] 完了");
    }

    public static void main(String[] args) {
        BoundaryController boundaryController = new BoundaryController();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));

        // Phase 1: Redis接続を確立
        try {
            RedisConnectionManager redisManager = RedisConnectionManager.getInstance();
            redisManager.connect();
            System.out.println("✓ Redisに接続しました: " + redisManager.getConnectionInfo());

            // 前回シミュレーションの残存データをクリア
            // 各SIM_IDは独立したRedisポートを使用するため他シミュレーションには影響しない
            try {
                redisManager.getClient().getKeys().flushdb();
                System.out.println("✓ Redisデータをクリアしました（前回の残存データを削除）");
            } catch (Exception flushEx) {
                System.err.println("⚠ Redisクリアに失敗しました（続行）: " + flushEx.getMessage());
            }
        } catch (IOException e) {
            System.err.println("⚠ Redis接続に失敗しました: " + e.getMessage());
            LogManager.getInstance().error("Redis接続失敗", e);
        }

        // =====================================================================
        // デバッグモード分岐（DEBUG_MODE=true 環境変数で有効化）
        // =====================================================================
        if ("true".equalsIgnoreCase(System.getenv("DEBUG_MODE"))) {
            try {
                String topologyFilePath = "config/topology/koriyama_topology.txt";
                System.out.println("デバッグモード: トポロジ = " + topologyFilePath);

                TopologyFileReader.TopologyData topologyData =
                    TopologyFileReader.readTopologyFile(topologyFilePath);
                setLargeScaleMode(true);

                // 全ノード間の最大フロー計算（G_0 = 初期状態で一度だけ実行）
                MaxFlowSolver.computeAll(topologyData, topologyFilePath, isLargeScaleMode);

                // 等価抵抗の計算（L+擬似逆行列, 圧力閾値導出に使用）
                EffectiveResistanceSolver.compute(topologyData);

                // p_limit ファイル出力（R_eff / R_eff*Q_max / p_limit_high / p_limit_low）
                EffectiveResistanceSolver.outputPLimitFile(
                        MaxFlowSolver.getMaxFlowMatrix(),
                        BisectionalPressureGuidedEPSRouteSearcher.ALPHA,
                        BisectionalPressureGuidedEPSRouteSearcher.BETA,
                        topologyFilePath,
                        isLargeScaleMode);

                boundaryController.setNodeNum(topologyData.nodeCount);
                beaconCluster = new BeaconCluster(topologyData);
                server = new ServerController(beaconCluster, topologyData);
                server.initializeRouteSearchers();
                syncSimulationContext();
                boundaryController.setNetworkTopology();

                // Redisワーカー初期化（セッション設定・リンク容量・LinkStatusSubscriber）
                if (!RedisConnectionManager.getInstance().isConnected()) {
                    System.err.println("✗ Redis未接続のため終了します。");
                    System.exit(1);
                }
                initializeRedisWorker();

                // practice.net 出力ディレクトリを作成
                new java.io.File(SimulationContext.getInstance().getResultDir()).mkdirs();

                // デバッグモードコントローラーを起動（内部でブロック）
                new DebugModeController(boundaryController).start();
            } catch (Exception e) {
                System.err.println("デバッグモード起動失敗: " + e.getMessage());
                e.printStackTrace();
                System.exit(1);
            }
            return;
        }

        // =====================================================================
        // ベンチマークモード bench1: イベント処理スループット計測
        // BENCH_MODE=bench1 BENCH_CF=50 BENCH_WORKER=1|2|3 で有効化
        // =====================================================================
        String benchMode = System.getenv("BENCH_MODE");
        if ("bench1".equals(benchMode)) {
            try {
                runBenchmark1();
                System.exit(0);
            } catch (Exception e) {
                System.err.println("ベンチマーク実行失敗: " + e.getMessage());
                e.printStackTrace();
                System.exit(1);
            }
            return;
        }

        // ランダムクライアント生成実験
        try {
            System.out.println("=== UAVシミュレーター ===");

            // ネットワーク規模の選択
            System.out.println("ネットワーク規模を選択してください:");
            System.out.println("1: 小規模（詳細表示: ノードラベル・容量表示あり）");
            System.out.println("2: 大規模（シンプル表示: 地区タイプで色分け）");

            int scaleChoice = 1;
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    scaleChoice = Integer.parseInt(input);
                    if (scaleChoice < 1 || scaleChoice > 2) {
                        System.out.println("無効な選択です。小規模モードを使用します。");
                        scaleChoice = 1;
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。小規模モードを使用します。");
            }

            boolean isLargeScale = (scaleChoice == 2);
            setLargeScaleMode(isLargeScale);  // Phase 7-1: 規模情報を設定

            String defaultPath = isLargeScale
                ? "config/topology/koriyama_topology.txt"
                : TopologyFileReader.DEFAULT_TOPOLOGY_PATH;

            System.out.println("ネットワーク規模: " + (isLargeScale ? "大規模" : "小規模"));

            // 初期ネットワーク状態（G_0）のパスを入力
            System.out.println("初期ネットワーク状態のパスを入力してください（空欄でデフォルト: " + defaultPath + "）:");
            System.out.print("> ");

            String topologyFilePath = reader.readLine().trim();
            if (topologyFilePath.isEmpty()) {
                topologyFilePath = defaultPath;
            }

            // G_0 の読み込み
            System.out.println("初期ネットワーク状態を読み込んでいます: " + topologyFilePath);
            TopologyFileReader.TopologyData topologyData =
                TopologyFileReader.readTopologyFile(topologyFilePath);

            // 全ノード間の最大フロー計算（G_0 = 初期状態で一度だけ実行）
            MaxFlowSolver.computeAll(topologyData, topologyFilePath, isLargeScale);

            // 等価抵抗の計算（L+擬似逆行列, 圧力閾値導出に使用）
            EffectiveResistanceSolver.compute(topologyData);

            // p_limit ファイル出力（R_eff / R_eff*Q_max / p_limit_high / p_limit_low）
            // ALPHA/BETA は BisectionalPressureGuidedEPSRouteSearcher の定数を単一参照
            EffectiveResistanceSolver.outputPLimitFile(
                    MaxFlowSolver.getMaxFlowMatrix(),
                    BisectionalPressureGuidedEPSRouteSearcher.ALPHA,
                    BisectionalPressureGuidedEPSRouteSearcher.BETA,
                    topologyFilePath,
                    isLargeScale);

            // 現在のネットワーク状態（G_N）確認
            System.out.println("現在のネットワークは初期ネットワーク（G_0）と異なりますか？ [yes/no]:");
            System.out.print("> ");
            String gNInput = reader.readLine().trim().toLowerCase();

            if (gNInput.equals("yes")) {
                // G_N のパス入力・バリデーションループ
                while (true) {
                    System.out.println("現在のネットワーク状態のパスを入力してください:");
                    System.out.print("> ");
                    String currentNetworkPath = reader.readLine().trim();

                    System.out.println("現在のネットワーク状態を読み込んでいます: " + currentNetworkPath);
                    TopologyFileReader.TopologyData currentTopologyData;
                    try {
                        currentTopologyData = TopologyFileReader.readTopologyFile(currentNetworkPath);
                    } catch (IOException e) {
                        System.out.println("ファイルの読み込みに失敗しました: " + e.getMessage() + " - 再入力してください");
                        continue;
                    }

                    // バリデーション: CAPACITY 以外の構造が G_0 と同一か確認
                    String validationError = validateNetworkStructure(topologyData, currentTopologyData);
                    if (validationError != null) {
                        System.out.println("エラー: 初期ネットワークと異なります（" + validationError + "）- 再入力してください");
                        continue;
                    }

                    // 有効: topologyData を G_N で上書き（Q_max / p_limit は G_0 のまま）
                    topologyData = currentTopologyData;
                    System.out.println("現在のネットワーク状態（G_N）を適用しました: " + currentNetworkPath);
                    System.out.println("最大フロー・p_limit は初期状態（G_0）の値を維持します");
                    break;
                }
            }
            // no の場合: G_0 からシミュレーション開始（topologyData はそのまま）

            // トポロジ情報を表示（G_N 適用後の状態）
            TopologyFileReader.printTopologyInfo(topologyData);

            // トポロジ描画オプション
            System.out.println("トポロジをPNG画像として出力しますか？");
            System.out.println("1: 出力しない");
            System.out.println("2: 出力する (output/ディレクトリに保存)");

            int renderChoice = 1;
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    renderChoice = Integer.parseInt(input);
                }
            } catch (NumberFormatException e) {
                // デフォルトのまま
            }

            if (renderChoice == 2) {
                renderTopologyImage(topologyFilePath, isLargeScale);
            }

            // ビーコンとサーバーを初期化
            boundaryController.setNodeNum(topologyData.nodeCount);
            beaconCluster = new BeaconCluster(topologyData);
            server = new ServerController(beaconCluster, topologyData);

            // 経路探索アルゴリズムを初期化
            server.initializeRouteSearchers();
            syncSimulationContext();

            boundaryController.setNetworkTopology(); // ネットワークの初期化

            // 経路探索手法を選択
            System.out.println("経路探索手法を選択してください:");
            System.out.println("1: Dijkstra法");
            System.out.println("2: PhysarumSolver法 (PS)");
            System.out.println("3: ExtendedPhysarumSolver法 (EPS)");
            System.out.println("4: ハイブリッド法 (HYBRID: EPS+PS)");
            System.out.println("5: バイナリサーチ法 (BINARY: Binary Search EPS+PS)");
            System.out.println("6: 二分法型圧力誘導法 (BISECTIONAL_PG-EPS)");
            System.out.println("7: ステップ制御型圧力誘導法 (STEP_CONTROLLED_PG-EPS)");

            int methodChoice = 3; // デフォルトはEPS
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    methodChoice = Integer.parseInt(input);
                    if (methodChoice < 1 || methodChoice > 7) {
                        System.out.println("無効な選択です。ExtendedPhysarumSolver法 (EPS) を使用します。");
                        methodChoice = 3;
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。ExtendedPhysarumSolver法 (EPS) を使用します。");
            }
            
            // 選択された経路探索手法を設定
            RouteSearchMethod selectedMethod = RouteSearchMethod.fromId(methodChoice);
            setRouteSearchMethod(selectedMethod);
            System.out.println(selectedMethod.getName() + " を使用します。");
            
            // ログモードを選択
            System.out.println("ログをファイルに記録しますか？");
            System.out.println("1: 記録しない");
            System.out.println("2: 記録する (log/simulator.logに記録)");
            
            int loggingChoice = 1; // デフォルトは記録しない
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    loggingChoice = Integer.parseInt(input);
                    if (loggingChoice < 1 || loggingChoice > 2) {
                        System.out.println("無効な選択です。ログは記録しません。");
                        loggingChoice = 1;
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。ログは記録しません。");
            }
            
            // 選択されたログモードを設定
            LoggingMode selectedLoggingMode = LoggingMode.fromId(loggingChoice);
            setLoggingMode(selectedLoggingMode);
            System.out.println("ログ記録: " + selectedLoggingMode.getName());
            
            if (selectedLoggingMode == LoggingMode.ENABLED) {
                System.out.println("ログは log/simulator.log に記録されます。");
                System.out.println("別のターミナルで 'tail -f log/simulator.log' を実行すると、リアルタイムでログを確認できます。");
            }

            // ワーカーモードを選択
            int workerModeChoice = 1;
            if (containerMode) {
                // コンテナモード: Redisモード固定（ワーカーは別コンテナ）
                System.out.println("ワーカーモード: Redis（コンテナモード）");
            } else {
                System.out.println("ワーカーモードを選択してください:");
                System.out.println("1: Redis（現行基準）");
                System.out.println("2: MemoryPolling（2秒ポーリング方式）");
                System.out.println("3: MemoryEvent（イベント駆動インメモリ方式）");

                try {
                    String input = reader.readLine();
                    if (!input.trim().isEmpty()) {
                        workerModeChoice = Integer.parseInt(input);
                        if (workerModeChoice < 1 || workerModeChoice > 3) {
                            System.out.println("無効な選択です。Redis モードを使用します。");
                            workerModeChoice = 1;
                        }
                    }
                } catch (NumberFormatException e) {
                    System.out.println("無効な入力です。Redis モードを使用します。");
                }
            }

            WorkerMode selectedWorkerMode = WorkerMode.fromId(workerModeChoice);
            setWorkerMode(selectedWorkerMode);
            System.out.println("ワーカーモード: " + selectedWorkerMode.getName());

            // ワーカーモードに応じて初期化
            if (currentWorkerMode == WorkerMode.REDIS) {
                if (!RedisConnectionManager.getInstance().isConnected()) {
                    System.err.println("✗ Redis未接続のため終了します。");
                    System.exit(1);
                }
                initializeRedisWorker();
            } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                PollingMemorySimulator.getInstance().initialize(server, clientController, beaconCluster);
            } else { // MEMORY_EVENT
                EventDrivenMemorySimulator.getInstance().initialize(server, clientController, beaconCluster);
            }

            // Phase 7-7: シミュレーション設定ファイルの読み込み
            System.out.println("\nシミュレーション設定ファイルを読み込みますか？");
            System.out.println("1: 読み込まない（デフォルト設定を使用）");
            System.out.println("2: 読み込む（config/simulation_params.json）");
            System.out.println("3: ファイルパスを指定して読み込む");

            int configChoice = 1;
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    configChoice = Integer.parseInt(input);
                    if (configChoice < 1 || configChoice > 3) {
                        System.out.println("無効な選択です。デフォルト設定を使用します。");
                        configChoice = 1;
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。デフォルト設定を使用します。");
            }

            if (configChoice == 2) {
                // デフォルトパスから読み込み
                if (SimulationConfig.loadDefault()) {
                    System.out.println("✓ 設定ファイルを読み込みました: config/simulation_params.json");
                    // スナップショット間隔を適用
                    applySimulationConfig();
                } else {
                    System.out.println("⚠ 設定ファイルの読み込みに失敗しました。デフォルト設定を使用します。");
                }
            } else if (configChoice == 3) {
                // パスを指定して読み込み
                System.out.print("設定ファイルのパスを入力してください: ");
                String configPath = reader.readLine().trim();
                if (!configPath.isEmpty()) {
                    if (SimulationConfig.load(configPath)) {
                        System.out.println("✓ 設定ファイルを読み込みました: " + configPath);
                        applySimulationConfig();
                    } else {
                        System.out.println("⚠ 設定ファイルの読み込みに失敗しました。デフォルト設定を使用します。");
                    }
                }
            }

            // Phase 7-8/7-9: クライアント生成モードを選択
            System.out.println("\nクライアント生成モードを選択してください:");
            System.out.println("1: スケジュールファイルから読み込み");
            System.out.println("2: ランダム生成（固定数）");
            System.out.println("3: 4フェーズ制御（Phase 7-9: 動的生成）");
            System.out.println("4: 統計的シミュレーション（Phase 8: 指数分布）");

            int clientGenMode = 1;
            try {
                String input = reader.readLine();
                if (!input.trim().isEmpty()) {
                    clientGenMode = Integer.parseInt(input);
                    if (clientGenMode < 1 || clientGenMode > 4) {
                        System.out.println("無効な選択です。スケジュールファイルを使用します。");
                        clientGenMode = 1;
                    }
                }
            } catch (NumberFormatException e) {
                System.out.println("無効な入力です。スケジュールファイルを使用します。");
            }

            // 可視化オプション（Redis モードのみ）
            boolean enableViz = false;
            if (currentWorkerMode == WorkerMode.REDIS) {
                System.out.print("\nシミュレーションの可視化を行いますか? (yes/no) [no]: ");
                String vizInput = reader.readLine().trim().toLowerCase();
                enableViz = vizInput.equals("yes") || vizInput.equals("y");
            }

            boolean enableRecording = false;
            if (enableViz) {
                System.out.print("録画しますか? (yes/no) [no]: ");
                String recInput = reader.readLine().trim().toLowerCase();
                enableRecording = recInput.equals("yes") || recInput.equals("y");
            }

            if (enableViz) {
                int vizPort = 8000 + Integer.parseInt(SIM_ID);
                String topologyPath = topologyFilePath;  // 既に取得済み

                // VizStateManagerを有効化
                VizStateManager.getInstance().enable(SIM_ID, RedisConnectionManager.getInstance().getClient());

                // 可視化サーバーを起動
                String vizDir = RESULT_BASE_DIR + "/viz";
                new File(vizDir).mkdirs();

                String pythonCmd = new File(".venv/bin/python").exists() ? ".venv/bin/python" : "python3";
                int redisPort = Integer.parseInt(System.getenv("REDIS_PORT") != null ? System.getenv("REDIS_PORT") : "6379");

                List<String> cmd = new ArrayList<>();
                cmd.add(pythonCmd);
                cmd.add("scripts/viz_server.py");
                cmd.add("--sim-id"); cmd.add(SIM_ID);
                cmd.add("--topology"); cmd.add(topologyPath);
                cmd.add("--port"); cmd.add(String.valueOf(vizPort));
                cmd.add("--redis-port"); cmd.add(String.valueOf(redisPort));

                String sessionDir = null;
                if (enableRecording) {
                    String timestamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
                    sessionDir = vizDir + "/" + timestamp;
                    new File(sessionDir).mkdirs();
                    cmd.add("--session-dir"); cmd.add(sessionDir);
                } else {
                    cmd.add("--no-recording");
                }

                try {
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(false);
                    pb.redirectOutput(new File(vizDir + "/server.log"));
                    pb.redirectError(new File(vizDir + "/server_error.log"));
                    vizServerProcess = pb.start();
                    try (java.io.FileWriter pidWriter = new java.io.FileWriter(vizDir + "/server.pid")) {
                        pidWriter.write(String.valueOf(vizServerProcess.pid()));
                    }
                    Thread.sleep(1500); // サーバー起動待機
                    System.out.println("✓ 可視化サーバーを起動しました");
                    System.out.println("  URL: http://localhost:" + vizPort);
                    if (enableRecording) {
                        System.out.println("  セッション: " + sessionDir);
                    } else {
                        System.out.println("  ※ 録画なし（リアルタイム表示のみ）");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ie;
                } catch (Exception e) {
                    System.err.println("可視化サーバーの起動に失敗しました: " + e.getMessage());
                    System.err.println("  シミュレーションは可視化なしで続行します。");
                    VizStateManager.getInstance().disable();
                    enableViz = false;
                }
            }

            List<ClientScheduleLoader.ScheduleEntry> schedule = new ArrayList<>();
            RandomClientGenerator randomGenerator = null;
            boolean usePhaseControl = (clientGenMode == 3);
            boolean useStatisticalSimulation = (clientGenMode == 4);

            if (clientGenMode == 4) {
                // Phase 8: 統計的シミュレーションモード
                System.out.println("\n=== 統計的シミュレーションモード (Phase 8) ===");

                // Phase 8: 統計的シミュレーションモードを有効化（UAVFlySchedulerの自動停止を無効化）
                setStatisticalSimulationMode(true);

                // 設定ファイルを読み込み
                if (!StatisticalSimulationConfig.loadDefault()) {
                    System.out.println("⚠ 設定ファイルの読み込みに失敗しました。デフォルト設定を使用します。");
                }

                StatisticalSimulationConfig statConfig = StatisticalSimulationConfig.getInstance();
                System.out.println("シミュレーション時間: " + statConfig.getSimulationDurationHours() + "時間");
                System.out.println("平均発生間隔: " + statConfig.getArrival().getMeanIntervalSec() + "秒（指数分布）");
                System.out.println("1回あたりUAV数: " + statConfig.getArrival().getUavCountPerBatch() + "機");

                // 倍速選択
                System.out.println("\n倍速を選択してください:");
                System.out.println("  1: 1倍速（通常）");
                System.out.println("  2: 10倍速");
                System.out.println("  3: 50倍速");
                System.out.println("  4: 100倍速");
                int cfChoice = 1;
                try {
                    String cfInput = reader.readLine();
                    if (cfInput != null && !cfInput.trim().isEmpty()) {
                        cfChoice = Integer.parseInt(cfInput.trim());
                        if (cfChoice < 1 || cfChoice > 4) cfChoice = 1;
                    }
                } catch (NumberFormatException e) {
                    System.out.println("無効な入力です。1倍速を使用します。");
                }
                final int[] cfValues = {1, 10, 50, 100};
                double compressionFactor = cfValues[cfChoice - 1];
                System.out.println("倍速: " + (int)compressionFactor + "倍速");

                // compressionFactor を各コンポーネントへ伝播
                if (currentWorkerMode == WorkerMode.REDIS) {
                    if (containerMode) {
                        // コンテナモード: Redis Hash更新 + Pub/Subでワーカーに通知
                        RedissonClient redisClient = RedisConnectionManager.getInstance().getClient();
                        RMap<String, String> sessionConfig = redisClient.getMap("session:config");
                        sessionConfig.put("compressionFactor", String.valueOf(compressionFactor));
                        RTopic controlTopic = redisClient.getTopic("session:control", StringCodec.INSTANCE);
                        controlTopic.publish("SET_COMPRESSION:" + compressionFactor);
                    } else {
                        // 同一JVMモード: 直接呼び出し
                        FlightScheduler.getInstance().setCompressionFactor(compressionFactor);
                    }
                } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                    MemoryFlightScheduler.getInstance().setCompressionFactor(compressionFactor);
                } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                    PollingMemorySimulator.getInstance().setCompressionFactor(compressionFactor);
                }

                // StatisticalSimulationControllerを初期化
                StatisticalSimulationController statController = StatisticalSimulationController.getInstance();
                statController.initialize(statConfig, nodeNum, beaconCluster);
                statController.setCompressionFactor(compressionFactor);

                // LinkStatusRecorderを開始
                LinkStatusRecorder.getInstance().setSnapshotIntervalSeconds(statConfig.getSnapshotIntervalSec());
                LinkStatusRecorder.getInstance().startSimulation();

                // wall-clock 計測開始
                long wallClockStart = System.currentTimeMillis();

                // Redis ドレイン用カウンターをリセット
                if (currentWorkerMode == WorkerMode.REDIS) {
                    shared.redis.UAVFlightCounter.reset();
                }

                // パフォーマンスサンプラー開始
                LogManager.getInstance().initMemoryLog();
                PerformanceSampler perfSampler = new PerformanceSampler();
                perfSampler.setDaemon(true);
                perfSampler.start();

                // コントローラーを開始
                statController.start();

                // スケジュール事前生成（壁時計ターゲット方式のため全イベントを先行生成）
                schedule = statController.preGenerateSchedule(statConfig.getDurationSeconds());

                // Phase 5-2: 非同期ルートリクエスト用Executorを初期化
                initializeRouteRequestExecutor();

                System.out.println("✓ 統計的シミュレーションを開始しました (seed=" + statConfig.getSeed() + ")");
                System.out.println("シミュレーション時間: " + statConfig.getSimulationDurationHours() + "時間 (" + statConfig.getDurationSeconds() + "秒)");
                System.out.println("[Phase 8] 事前生成スケジュール: " + schedule.size() + " クライアント");

                // シミュレーションループ（壁時計ターゲット方式）
                boolean timerStarted = false;
                int lastProgressSimMinute = -1;
                int loopIterationCount = 0;
                String lastOperation = "初期化";
                Throwable loopException = null;
                double cumSimSec = 0.0;
                long loopWallClockStart = System.currentTimeMillis();

                try {
                    for (ClientScheduleLoader.ScheduleEntry entry : schedule) {
                        loopIterationCount++;
                        cumSimSec += entry.intervalAfterSec;

                        // 壁時計ターゲットまでスリープ（処理時間の誤差を吸収し3手法で同一タイミングを保証）
                        long targetWallMs = loopWallClockStart
                            + (long)(cumSimSec * 1000.0 / compressionFactor);
                        long sleepMs = targetWallMs - System.currentTimeMillis();
                        if (sleepMs > 1) {
                            lastOperation = "Thread.sleep";
                            Thread.sleep(sleepMs);
                        }

                        lastOperation = "createClientFromSchedule";
                        client = boundaryController.createClientFromSchedule(entry);

                        // Phase 5-2: passedClientとタイマーは即座に処理（ルートリクエスト完了を待たない）
                        lastOperation = "passedClient.add";
                        synchronized (passedClient) {
                            passedClient.add(client);
                        }

                        if (!timerStarted) {
                            lastOperation = "clientController.startTimer";
                            clientController.startTimer();
                            timerStarted = true;
                        }

                        // Phase 5-2: 非同期でルートリクエストを実行（リトライ待ちでもクライアント生成をブロックしない）
                        lastOperation = "routeRequestAsync";
                        final Client currentClient = client;
                        boundaryController.routeRequestAsync(client, () -> {
                            LogManager.getInstance().log("Phase 5-2: client" + currentClient.getId() + " の経路探索が完了しました");
                        });

                        // Phase 8: クライアント情報をファイルに記録
                        lastOperation = "writeClientInfo";
                        // Phase 9: getResultDir()を使用して環境変数対応
                        String clientDirPath = getResultDir() + "/client";
                        String clientFilePath = clientDirPath + "/client.txt";

                        File clientDir = new File(clientDirPath);
                        if (!clientDir.exists()) {
                            clientDir.mkdirs();
                        }

                        try (FileWriter writer = new FileWriter(clientFilePath, true)) {
                            File file = new File(clientFilePath);
                            if (file.length() == 0) {
                                writer.write("source,dest,requiredUAVs\n");
                            }
                            writer.write(String.format("%d,%d,%d\n",
                                client.getFlow().getSource().getId(),
                                client.getFlow().getDestination().getId(),
                                (int) client.getFlow().getTheNumberOfUAV()));
                        } catch (IOException e) {
                            System.err.println("クライアント情報ファイル書き込みエラー: " + e.getMessage());
                        }

                        // 100回ごとにループ状態をログ
                        if (loopIterationCount % 100 == 0) {
                            statController.logDiagnostic("LOOP_PROGRESS",
                                String.format("iteration=%d,cumSimSec=%.0f,memory_mb=%.1f",
                                    loopIterationCount, cumSimSec,
                                    (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024.0 / 1024.0));
                        }

                        // 5シミュレーション分ごとに進捗ログ
                        int currentSimMinute = (int)(cumSimSec / 60.0);
                        if (currentSimMinute > 0 && currentSimMinute % 5 == 0
                                && currentSimMinute != lastProgressSimMinute) {
                            statController.logProgress();
                            lastProgressSimMinute = currentSimMinute;
                        }
                    }
                } catch (RuntimeException e) {
                    loopException = e;
                    statController.logDiagnostic("LOOP_EXCEPTION",
                        String.format("type=RuntimeException,operation=%s,iteration=%d,message=%s",
                            lastOperation, loopIterationCount, e.getMessage()));
                    System.err.println("[Phase 8] RuntimeException発生: " + lastOperation + " (iteration=" + loopIterationCount + ")");
                    e.printStackTrace();
                } catch (InterruptedException e) {
                    loopException = e;
                    statController.logDiagnostic("LOOP_EXCEPTION",
                        String.format("type=InterruptedException,operation=%s,iteration=%d,message=%s",
                            lastOperation, loopIterationCount, e.getMessage()));
                    Thread.currentThread().interrupt();
                    System.err.println("[Phase 8] InterruptedException発生: " + lastOperation + " (iteration=" + loopIterationCount + ")");
                }
                double loopElapsedSec = (System.currentTimeMillis() - loopWallClockStart) / 1000.0;

                // Phase 8: ループ終了の診断情報
                if (loopException != null) {
                    System.err.println("[Phase 8] ループが例外により終了しました。クリーンアップを実行します...");
                }
                statController.logDiagnostic("LOOP_CLEANUP_START",
                    String.format("total_iterations=%d,had_exception=%s,last_operation=%s",
                        loopIterationCount, loopException != null, lastOperation));

                // Phase 8: シミュレーション終了処理
                System.out.println("\n[Phase 8] シミュレーション終了処理を開始...");

                // statController.stop()はgenerateNextClient()内で既に呼ばれているが、
                // ループが別の理由で終了した場合に備えて再度呼ぶ（二重呼び出しは安全）
                if (statController.isRunning()) {
                    statController.stop();
                }

                // ドレインフェーズ: client生成停止後、飛行中UAVの完了を待つ
                // 全モード共通: 残UAV=0になるまで無制限に待機（スタック検知なし）
                System.out.println("\n[Phase 8] ドレイン待機開始...");
                long drainStart = System.currentTimeMillis();
                if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                    PollingMemorySimulator.getInstance().waitForDrain();
                } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                    EventDrivenMemorySimulator.getInstance().waitForDrain();
                } else if (currentWorkerMode == WorkerMode.REDIS) {
                    waitForRedisDrain();
                }
                double drainElapsedSec = (System.currentTimeMillis() - drainStart) / 1000.0;
                System.out.println("[Phase 8] ドレイン完了 (elapsed=" + String.format("%.1f", drainElapsedSec) + "s)");

                // パフォーマンスサンプラー停止
                perfSampler.running = false;

                // Phase 8: 統計的シミュレーションモードを無効化
                setStatisticalSimulationMode(false);

                // LinkStatusRecorderを停止
                LinkStatusRecorder.getInstance().stopSimulation();

                // Phase 5-2: 非同期ルートリクエストExecutorをシャットダウン
                shutdownRouteRequestExecutor();

                // 平均飛行ステータスを出力
                ResultOutputManager.outputAverageFlightStatus();

                // シミュレーションサマリーを出力
                long totalElapsedMs = statController.getElapsedSeconds() * 1000;
                LogManager.getInstance().logSimulationSummary(statController.getGeneratedClientCount(), totalElapsedMs);

                statController.logStatistics();

                // ベンチマーク記録
                double wallClockSec = (System.currentTimeMillis() - wallClockStart) / 1000.0;
                String benchModeLabel = currentWorkerMode == WorkerMode.REDIS ? "Redis"
                    : currentWorkerMode == WorkerMode.MEMORY_POLLING ? "MemoryPolling"
                    : "MemoryEventDriven";
                int completedUAVs_actual;
                if (currentWorkerMode == WorkerMode.REDIS) {
                    if (containerMode) {
                        // コンテナモード: 共有アトミックカウンタから完了数を取得
                        completedUAVs_actual = (int) shared.redis.UAVCompletedCounter.get();
                    } else {
                        // 同一JVMモード: 直接取得
                        completedUAVs_actual = FlightScheduler.getInstance().getCompletedFlights();
                    }
                } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                    completedUAVs_actual = EventDrivenMemorySimulator.getInstance().getCompletedFlights();
                } else {
                    // MEMORY_POLLING: 残キューを引いた数が完了数
                    completedUAVs_actual = statController.getTotalUavCount()
                        - PollingMemorySimulator.getInstance().getFlyingCount()
                        - PollingMemorySimulator.getInstance().getWaitingCount();
                }
                BenchmarkRecorder.record(
                    RESULT_BASE_DIR,
                    benchModeLabel,
                    compressionFactor,
                    statConfig.getSimulationDurationHours(),
                    loopElapsedSec,
                    drainElapsedSec,
                    completedUAVs_actual,
                    statController.getTotalUavCount(),
                    perfSampler.getPeakMemoryMB(),
                    perfSampler.getAvgCpuPercent());

                System.out.println("\n✓ 統計的シミュレーション完了");
                System.out.println("  シミュレーション時間: " + String.format("%.1f", totalElapsedMs / 1000.0 / 60.0) + " 分");
                System.out.println("  ループ経過時間: " + String.format("%.1f", loopElapsedSec) + " 秒");
                System.out.println("  ドレイン時間: " + String.format("%.1f", drainElapsedSec) + " 秒");
                System.out.println("  実経過時間 (total): " + String.format("%.1f", wallClockSec) + " 秒");
                System.out.println("  総クライアント数: " + statController.getGeneratedClientCount());
                System.out.println("  総UAV数: " + statController.getTotalUavCount()
                    + " (完了: " + completedUAVs_actual + ")");
                System.out.println("  最終平均リンク負荷率: " + String.format("%.2f%%",
                        LinkStatusRecorder.getInstance().getAverageLoadRate()));
                System.out.println("  ピークメモリ: " + String.format("%.1f", perfSampler.getPeakMemoryMB()) + " MB");
                System.out.println("  平均CPU: " + String.format("%.1f", perfSampler.getAvgCpuPercent()) + "%");

                // 可視化: シミュレーション終了通知（Redis モードのみ）
                if (currentWorkerMode == WorkerMode.REDIS) {
                    VizStateManager.getInstance().signalSimulationEnded();
                }

                // ワーカー・スケジューラを停止してJVMが正常終了できるようにする
                if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                    PollingMemorySimulator.getInstance().shutdown();
                } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                    EventDrivenMemorySimulator.getInstance().shutdown();
                } else {
                    // Redis モード
                    shutdownRedisWorker();
                    try {
                        RedisConnectionManager.getInstance().disconnect();
                    } catch (Exception e) {
                        System.err.println("Redis切断中にエラーが発生しました: " + e.getMessage());
                    }
                }
                LogManager.getInstance().log("ログを閉じます。");
                LogManager.getInstance().close();

                // 統計的シミュレーションモードでは以降のスケジュール処理をスキップ
                schedule = new ArrayList<>();

            } else if (clientGenMode == 3) {
                // Phase 7-9: 4フェーズ制御モード
                if (!SimulationConfig.isLoaded()) {
                    System.out.println("⚠ 設定ファイルが読み込まれていません。デフォルト設定ファイルを読み込みます。");
                    SimulationConfig.loadDefault();
                    applySimulationConfig();
                }

                System.out.println("\n=== 4フェーズ制御モード ===");
                SimulationConfig config = SimulationConfig.getInstance();
                System.out.println("シミュレーション時間: " + config.getDurationMinutes() + "分");
                System.out.println("Phase1(生成期): 混雑率≥" + config.getPhases().getPhase1().getCongestionThresholdPercent() + "%で遷移");
                System.out.println("Phase2(安定期): " + config.getPhases().getPhase2().getDurationMinutes() + "分間、目標混雑率" + config.getPhases().getPhase2().getTargetCongestionPercent() + "%");
                System.out.println("Phase3(混雑期): " + config.getPhases().getPhase3().getDurationMinutes() + "分間");
                System.out.println("Phase4(回復期): シミュレーション終了まで、目標混雑率" + config.getPhases().getPhase4().getTargetCongestionPercent() + "%");

                long seed = config.getSeed();
                randomGenerator = new RandomClientGenerator(seed, nodeNum, beaconCluster);

                // PhaseControllerを初期化
                PhaseController phaseController = PhaseController.getInstance();
                phaseController.initialize(config, randomGenerator, entry -> {
                    // コールバック（必要に応じて使用）
                });

                // PhaseControllerにリンク配列を設定（容量操作用）
                phaseController.setLinkArray(ServerController.getLinkArray(), nodeNum);

                // LinkStatusRecorderを開始
                LinkStatusRecorder.getInstance().startSimulation();

                // PhaseControllerを開始
                phaseController.start();

                System.out.println("✓ 4フェーズ制御を開始しました (seed=" + seed + ")");

                // フェーズ制御モードでのクライアント生成ループ
                long simulationStartTime = System.currentTimeMillis();
                long simulationEndTime = simulationStartTime + config.getDurationMillis();
                int generatedCount = 0;
                boolean timerStarted = false;

                // Phase 7-11: Phase4では全UAV完了まで継続するため、時間制限は削除
                // PhaseController.isRunning()がfalseになるまでループ継続
                while (phaseController.isRunning()) {
                    // Phase4の場合は全UAV完了を待機（クライアント生成なし）
                    if (phaseController.getCurrentPhase() == PhaseController.Phase.PHASE4_RECOVERY) {
                        Thread.sleep(100);  // 100msごとにチェック
                        continue;
                    }

                    // Phase1-3: 設定時間を超えたらクライアント生成を停止
                    if (System.currentTimeMillis() >= simulationEndTime) {
                        Thread.sleep(100);
                        continue;
                    }
                    // クライアントを生成
                    ClientScheduleLoader.ScheduleEntry entry = phaseController.generateNextClient();
                    if (entry != null) {
                        generatedCount++;
                        System.out.println("クライアント #" + generatedCount + " を生成 (Phase: " +
                                          phaseController.getCurrentPhase().getName() + ", 間隔: " +
                                          String.format("%.1f", phaseController.getCurrentIntervalSec()) + "s)");

                        // フェーズ統計にクライアント生成を記録
                        phaseController.recordClientGeneration(entry.uavCount);

                        client = boundaryController.createClientFromSchedule(entry);
                        boundaryController.routeRequest(client);

                        synchronized (passedClient) {
                            passedClient.add(client);
                        }

                        if (!timerStarted) {
                            clientController.startTimer();
                            timerStarted = true;
                        }

                        // Phase 7-1: クライアント情報をファイルに記録
                        // Phase 9: getResultDir()を使用して環境変数対応
                        String clientDirPath = getResultDir() + "/client";
                        String clientFilePath = clientDirPath + "/client.txt";

                        File clientDir = new File(clientDirPath);
                        if (!clientDir.exists()) {
                            clientDir.mkdirs();
                        }

                        try (FileWriter writer = new FileWriter(clientFilePath, true)) {
                            File file = new File(clientFilePath);
                            if (file.length() == 0) {
                                writer.write("source,dest,requiredUAVs\n");
                            }
                            writer.write(String.format("%d,%d,%d\n",
                                client.getFlow().getSource().getId(),
                                client.getFlow().getDestination().getId(),
                                (int) client.getFlow().getTheNumberOfUAV()));
                        } catch (IOException e) {
                            System.err.println("クライアント情報ファイル書き込みエラー: " + e.getMessage());
                        }

                        // 次の生成まで待機
                        long waitMs = (long) (entry.intervalAfterSec * 1000);
                        if (waitMs > 0) {
                            Thread.sleep(waitMs);
                        }
                    }
                }

                // Phase 7-11: PhaseControllerが停止したらループを抜ける
                // （Phase4で全UAV完了時にPhaseController内でstop()が呼ばれる）

                // LinkStatusRecorderを停止
                LinkStatusRecorder.getInstance().stopSimulation();

                // 平均飛行ステータスを出力
                ResultOutputManager.outputAverageFlightStatus();

                // Phase 7-10: シミュレーションサマリーを出力
                long totalElapsedMs = System.currentTimeMillis() - simulationStartTime;
                LogManager.getInstance().logSimulationSummary(generatedCount, totalElapsedMs);

                LogManager.getInstance().log("Phase 7-9: 4フェーズ制御完了 (生成クライアント数=" + generatedCount + ")");
                System.out.println("\n✓ シミュレーション完了 (生成クライアント数: " + generatedCount + ")");

                // 可視化: シミュレーション終了通知（Redis モードのみ）
                if (currentWorkerMode == WorkerMode.REDIS) {
                    VizStateManager.getInstance().signalSimulationEnded();
                }

                // フェーズ制御モードでは以降のスケジュール処理をスキップ
                schedule = new ArrayList<>();

            } else if (clientGenMode == 2) {
                // Phase 7-8: ランダム生成モード（固定数）
                System.out.println("\n=== ランダム生成モード ===");

                // シード値の取得（設定ファイルまたは入力）
                long seed = SimulationConfig.isLoaded()
                        ? SimulationConfig.getInstance().getSeed()
                        : 12345L;

                System.out.println("シード値を入力してください（空欄でデフォルト: " + seed + "）:");
                try {
                    String input = reader.readLine().trim();
                    if (!input.isEmpty()) {
                        seed = Long.parseLong(input);
                    }
                } catch (NumberFormatException e) {
                    System.out.println("無効な入力です。デフォルトシード値を使用します。");
                }

                // 生成数の入力
                System.out.println("生成するクライアント数を入力してください（空欄でデフォルト: 10）:");
                int clientCount = 10;
                try {
                    String input = reader.readLine().trim();
                    if (!input.isEmpty()) {
                        clientCount = Integer.parseInt(input);
                        if (clientCount <= 0) {
                            clientCount = 10;
                        }
                    }
                } catch (NumberFormatException e) {
                    System.out.println("無効な入力です。10クライアントを生成します。");
                }

                // RandomClientGenerator初期化
                randomGenerator = new RandomClientGenerator(seed, nodeNum, beaconCluster);

                // 設定ファイルがあれば適用
                if (SimulationConfig.isLoaded()) {
                    randomGenerator.applyConfig(SimulationConfig.getInstance());
                }

                // スケジュールを生成
                schedule = randomGenerator.generateEntries(clientCount);
                randomGenerator.logSettings();

                System.out.println("✓ " + clientCount + " クライアントをランダム生成しました (seed=" + seed + ")");

            } else {
                // スケジュールファイルモード
                System.out.println("スケジュールファイルのパスを入力してください（空欄でデフォルト: " + ClientScheduleLoader.DEFAULT_SCHEDULE_PATH + "）:");
                String schedulePath = reader.readLine().trim();
                if (schedulePath.isEmpty()) {
                    schedulePath = ClientScheduleLoader.DEFAULT_SCHEDULE_PATH;
                }

                // スケジュールファイルを読み込み
                try {
                    schedule = ClientScheduleLoader.load(schedulePath);
                } catch (IOException e) {
                    System.err.println("スケジュールファイルの読み込みに失敗しました: " + e.getMessage());
                    System.err.println("デフォルトのクライアント設定で続行します。");
                    // フォールバック: デフォルトのクライアント1つ
                    schedule = new ArrayList<>();
                    schedule.add(new ClientScheduleLoader.ScheduleEntry(1, 0, 5, 25, 0));
                }
            }

            // フェーズ制御モードまたは統計的シミュレーションモードの場合はスケジュール処理をスキップ
            if (usePhaseControl || useStatisticalSimulation) {
                // 既に処理完了
            } else if (schedule.isEmpty()) {
                System.err.println("スケジュールが空です。終了します。");
                return;
            } else {
                // スケジュールに従ってクライアントを生成して処理
            for (int i = 0; i < schedule.size(); i++) {
                ClientScheduleLoader.ScheduleEntry entry = schedule.get(i);

                System.out.println("クライアント " + (i + 1) + "/" + schedule.size() + " を生成しています...");
                client = boundaryController.createClientFromSchedule(entry);
                boundaryController.routeRequest(client);

                synchronized (passedClient) {
                    passedClient.add(client);
                }

                // 最初のクライアントに対してタイマーを起動
                if (i == 0) {
                    clientController.startTimer();
                }

                // Phase 7-1: スケール別のディレクトリに出力
                // Phase 9: getResultDir()を使用して環境変数対応
                String dirPath = getResultDir() + "/client";
                String filePath = dirPath + "/client.txt";

                // ディレクトリが存在しない場合は作成
                File dir1 = new File(dirPath);
                if (!dir1.exists()) {
                    dir1.mkdirs();
                }

                try (FileWriter writer = new FileWriter(filePath, true)) {
                    // ファイルが空の場合、ヘッダーを追加
                    File file = new File(filePath);
                    if (file.length() == 0) {
                        writer.write("source,dest,requiredUAVs\n");
                    }
                    // 行を書き込み
                    writer.write(String.format("%d,%d,%d\n", client.getFlow().getSource().getId(), client.getFlow().getDestination().getId(), (int) client.getFlow().getTheNumberOfUAV()));
                } catch (IOException e) {
                    System.err.println("ファイル書き込みエラー: " + e.getMessage());
                }

                // 次のクライアント生成までの待機（スケジュールに従う）
                if (entry.intervalAfterSec > 0) {
                    LogManager.getInstance().log("次のクライアント生成まで " + entry.intervalAfterSec + " 秒待機します...");
                    Thread.sleep((long) (entry.intervalAfterSec * 1000));
                }
            }

            LogManager.getInstance().log("すべてのクライアント生成と処理が完了しました。");
            } // else ブロック終了

            if (!usePhaseControl && !useStatisticalSimulation) {
            // プログラム終了時にログマネージャーを閉じるようにシャットダウンフックを追加
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                LogManager.getInstance().log("プログラムを終了します。");

                if (currentWorkerMode == WorkerMode.REDIS) {
                    // 可視化: シミュレーション終了通知
                    VizStateManager.getInstance().signalSimulationEnded();
                    // Redisワーカーを停止
                    shutdownRedisWorker();
                    // Redis接続を切断
                    try {
                        RedisConnectionManager.getInstance().disconnect();
                    } catch (Exception e) {
                        System.err.println("Redis切断中にエラーが発生しました: " + e.getMessage());
                    }
                } else if (currentWorkerMode == WorkerMode.MEMORY_POLLING) {
                    PollingMemorySimulator.getInstance().shutdown();
                } else if (currentWorkerMode == WorkerMode.MEMORY_EVENT) {
                    EventDrivenMemorySimulator.getInstance().shutdown();
                }

                LogManager.getInstance().log("ログを閉じます。");
                LogManager.getInstance().close();
            }));
            } // if (!usePhaseControl) 終了

        } catch (IOException e) {
            LogManager.getInstance().error("IOエラーが発生しました", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LogManager.getInstance().error("メインスレッドが中断されました", e);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 統計的シミュレーション補助: Redis ドレイン
    // ─────────────────────────────────────────────────────────────────

    /**
     * Redis モードのドレイン待機。
     * UAVFlightCounter が 0 になるまで無制限に待機する。スタック検知は行わない。
     */
    private static void waitForRedisDrain() {
        long lastLogTime = System.currentTimeMillis();

        System.out.println("[Redis drain] ドレイン待機開始");
        while (true) {
            long remaining = shared.redis.UAVFlightCounter.get();
            if (remaining <= 0) {
                System.out.println("[Redis drain] ドレイン完了 (active_count=0)");
                return;
            }

            if (System.currentTimeMillis() - lastLogTime >= 10_000) {
                System.out.println("[Redis drain] 進捗: 残 UAV=" + remaining);
                lastLogTime = System.currentTimeMillis();
            }

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                System.err.println("[Redis drain] 割り込み発生");
                return;
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 統計的シミュレーション補助: パフォーマンスサンプラー
    // ─────────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────────
    // Redis INFO commandstats 取得（bench1 用）
    // ─────────────────────────────────────────────────────────────────

    /**
     * Redis に直接 TCP 接続し INFO commandstats を取得する。
     * 戻り値: Map&lt;コマンド名, long[]{calls, usec}&gt;
     */
    private static java.util.Map<String, long[]> fetchRedisCommandStats() {
        java.util.Map<String, long[]> stats = new java.util.LinkedHashMap<>();
        String redisHost = System.getenv("REDIS_HOST");
        if (redisHost == null || redisHost.isEmpty()) redisHost = "localhost";
        int redisPort = 6379;
        String portEnv = System.getenv("REDIS_PORT");
        if (portEnv != null && !portEnv.isEmpty()) {
            try { redisPort = Integer.parseInt(portEnv); } catch (NumberFormatException ignored) {}
        }
        try (java.net.Socket sock = new java.net.Socket(redisHost, redisPort)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write("INFO commandstats\r\n".getBytes());
            sock.getOutputStream().flush();
            java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(sock.getInputStream()));
            br.readLine(); // $<bytes> bulk header
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) break;
                if (line.startsWith("#")) continue;
                // cmdstat_<cmd>:calls=N,usec=N,usec_per_call=N.NN,...
                if (line.startsWith("cmdstat_")) {
                    String[] parts = line.split(":");
                    String cmd = parts[0].substring("cmdstat_".length());
                    long calls = 0, usec = 0;
                    for (String kv : parts[1].split(",")) {
                        String[] pair = kv.split("=");
                        if ("calls".equals(pair[0])) calls = Long.parseLong(pair[1]);
                        else if ("usec".equals(pair[0])) usec = Long.parseLong(pair[1]);
                    }
                    stats.put(cmd, new long[]{calls, usec});
                }
            }
        } catch (Exception e) {
            System.err.println("[bench1] Redis commandstats 取得失敗: " + e.getMessage());
        }
        return stats;
    }

    /**
     * commandstats の before/after 差分を計算して CSV ファイルに出力する。
     */
    private static void writeCommandStatsDiff(
            java.util.Map<String, long[]> before,
            java.util.Map<String, long[]> after,
            String outputPath, int totalUAVs) {
        java.util.Map<String, long[]> diff = new java.util.LinkedHashMap<>();
        long totalCalls = 0, totalUsec = 0;
        for (java.util.Map.Entry<String, long[]> e : after.entrySet()) {
            String cmd = e.getKey();
            long[] a = e.getValue();
            long[] b = before.getOrDefault(cmd, new long[]{0, 0});
            long dCalls = a[0] - b[0];
            long dUsec  = a[1] - b[1];
            if (dCalls > 0) {
                diff.put(cmd, new long[]{dCalls, dUsec});
                totalCalls += dCalls;
                totalUsec  += dUsec;
            }
        }
        // calls 降順ソート
        java.util.List<java.util.Map.Entry<String, long[]>> sorted = new java.util.ArrayList<>(diff.entrySet());
        sorted.sort((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]));

        try (FileWriter fw = new FileWriter(outputPath)) {
            fw.write("command,calls,usec,usec_per_call\n");
            for (java.util.Map.Entry<String, long[]> e : sorted) {
                long c = e.getValue()[0], u = e.getValue()[1];
                fw.write(String.format("%s,%d,%d,%.1f\n", e.getKey(), c, u, c > 0 ? (double) u / c : 0));
            }
            fw.write(String.format("TOTAL,%d,%d,%.1f\n", totalCalls, totalUsec,
                totalCalls > 0 ? (double) totalUsec / totalCalls : 0));
        } catch (IOException ex) {
            System.err.println("[bench1] commandstats CSV 書き込み失敗: " + ex.getMessage());
        }

        // コンソール出力
        System.out.println("\n  --- Redis commandstats (計測区間) ---");
        System.out.println("  総コマンド数: " + totalCalls + " (" + String.format("%.1f", (double) totalCalls / totalUAVs) + " cmd/UAV)");
        System.out.println("  総処理時間: " + totalUsec + " usec (" + String.format("%.1f", totalUsec / 1000.0) + " ms)");
        System.out.println("  上位コマンド:");
        int rank = 0;
        for (java.util.Map.Entry<String, long[]> e : sorted) {
            if (++rank > 10) break;
            long c = e.getValue()[0], u = e.getValue()[1];
            System.out.printf("    %-20s %8d calls  %8d usec  (%.1f usec/call)%n",
                e.getKey(), c, u, c > 0 ? (double) u / c : 0);
        }
        System.out.println("  詳細CSV: " + outputPath);
    }

    /**
     * シミュレーション中の JVM メモリ・CPU を定期サンプリングするスレッド。
     */
    static class PerformanceSampler extends Thread {
        volatile boolean running = true;
        private long peakMemoryBytes = 0;
        private double cpuLoadSum = 0;
        private int cpuSamples = 0;

        @Override
        public void run() {
            com.sun.management.OperatingSystemMXBean osBean =
                (com.sun.management.OperatingSystemMXBean)
                ManagementFactory.getOperatingSystemMXBean();
            java.util.List<java.lang.management.GarbageCollectorMXBean> gcBeans =
                ManagementFactory.getGarbageCollectorMXBeans();
            int tickCount = 0;
            while (running) {
                long used = Runtime.getRuntime().totalMemory()
                    - Runtime.getRuntime().freeMemory();
                if (used > peakMemoryBytes) peakMemoryBytes = used;
                double cpu = osBean.getProcessCpuLoad();
                if (cpu >= 0) {
                    cpuLoadSum += cpu;
                    cpuSamples++;
                }
                // 10秒ごとにメモリ遷移ログへ書き込む
                tickCount++;
                if (tickCount % 10 == 0) {
                    long committed = Runtime.getRuntime().totalMemory();
                    long max       = Runtime.getRuntime().maxMemory();
                    long gcCount   = gcBeans.stream()
                        .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount)
                        .filter(c -> c >= 0).sum();
                    long gcTimeMs  = gcBeans.stream()
                        .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime)
                        .filter(t -> t >= 0).sum();
                    LogManager.getInstance().logMemoryUsage(
                        used      / 1024.0 / 1024.0,
                        committed / 1024.0 / 1024.0,
                        max       / 1024.0 / 1024.0,
                        gcCount, gcTimeMs,
                        cpu >= 0 ? cpu * 100.0 : 0.0);
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        double getPeakMemoryMB() {
            return peakMemoryBytes / 1024.0 / 1024.0;
        }

        double getAvgCpuPercent() {
            return cpuSamples > 0 ? cpuLoadSum / cpuSamples * 100.0 : 0.0;
        }
    }
}

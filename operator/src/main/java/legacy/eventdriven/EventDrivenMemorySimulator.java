package legacy.eventdriven;

import legacy.eventdriven.route.EventDrivenDijkstraRouteSearcher;
import legacy.eventdriven.route.EventDrivenPGEPSRouteSearcher;
import legacy.eventdriven.route.EventDrivenPSRouteSearcher;
import operator.controller.ServerController;
import operator.route.RouteSearcher;
import shared.client.Client;
import shared.client.ClientController;
import shared.item.BeaconCluster;
import shared.item.Link;
import shared.util.LogManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Option B (イベント駆動インメモリ方式) シミュレーター
 *
 * BoundaryController から委譲されるメモリモード（EventDriven）の全体制御クラス。
 * AsyncUAVWorker + FlightScheduler + Redis を以下で置き換える:
 *   - MemoryUAVWorker    × WORKER_COUNT
 *   - MemoryFlightScheduler
 *   - MemoryCapacityManager / MemoryWaitingManager / MemoryPathWaitingManager
 *   - MemoryJobQueue / MemoryCompletionTracker
 *
 * Singleton パターン（実行期間中に1インスタンス）。
 */
public class EventDrivenMemorySimulator {

    /** Redis 版と同数のワーカー */
    private static final int WORKER_COUNT = 4;

    private static EventDrivenMemorySimulator instance;

    // インメモリ管理クラス
    private MemoryCapacityManager    capacityManager;
    private MemoryWaitingManager     waitingManager;
    private MemoryPathWaitingManager pathWaitingManager;

    // ルートサーチャー
    private EventDrivenDijkstraRouteSearcher dijkstraSearcher;
    private EventDrivenPSRouteSearcher       psSearcher;
    private EventDrivenPGEPSRouteSearcher    pgepsSearcher;

    // ワーカースレッド
    private final List<MemoryUAVWorker> workers        = new ArrayList<>();
    private ExecutorService             workerExecutor;

    // 実行カウンタ（reset() を初回スキップするため）
    private final AtomicInteger runCounter = new AtomicInteger(0);

    private EventDrivenMemorySimulator() {}

    public static synchronized EventDrivenMemorySimulator getInstance() {
        if (instance == null) {
            instance = new EventDrivenMemorySimulator();
        }
        return instance;
    }

    // ─────────────────────────────────────────────────────────────────
    // 初期化
    // ─────────────────────────────────────────────────────────────────

    /**
     * シミュレーター初期化。BoundaryController の起動時に1回呼ぶ。
     *
     * @param server           ServerController（トポロジ設定済み）
     * @param clientController クライアントコントローラー（未使用、将来拡張用）
     * @param beaconCluster    ビーコンクラスター
     */
    public synchronized void initialize(
            ServerController server,
            ClientController clientController,
            BeaconCluster beaconCluster) {

        int     node  = ServerController.getNodeCount();
        Link[][] link = ServerController.getLinkArray();
        int[][] adjMatrix = server.getAdjMatrix();

        // インメモリ管理クラスを生成
        capacityManager    = new MemoryCapacityManager();
        waitingManager     = new MemoryWaitingManager();
        pathWaitingManager = new MemoryPathWaitingManager();

        // 容量を初期化（link[][] から読み込む）
        capacityManager.initializeCapacities(link, node);

        // Singleton のリセット
        MemoryJobQueue.reset();
        MemoryCompletionTracker.reset();

        // MemoryFlightScheduler を初期化
        MemoryFlightScheduler.init(capacityManager, waitingManager, pathWaitingManager);

        // ルートサーチャーを生成
        dijkstraSearcher = new EventDrivenDijkstraRouteSearcher(
            server, adjMatrix, link, beaconCluster, node);

        psSearcher = new EventDrivenPSRouteSearcher(
            server, adjMatrix, link, beaconCluster, node);

        pgepsSearcher = new EventDrivenPGEPSRouteSearcher(
            server, adjMatrix, link, beaconCluster, node, pathWaitingManager);

        // ワーカーを起動
        startWorkers();

        System.out.println("[EventDrivenMode] EventDrivenMemorySimulator 初期化完了 (workers=" + WORKER_COUNT + ")");
        LogManager.getInstance().log(
            "[EventDrivenMode] EventDrivenMemorySimulator 初期化完了 (workers=" + WORKER_COUNT + ")");
    }

    /** ワーカースレッドを起動する */
    private void startWorkers() {
        workers.clear();
        workerExecutor = Executors.newFixedThreadPool(WORKER_COUNT, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("MemoryUAVWorker-" + t.getId());
            return t;
        });

        for (int i = 1; i <= WORKER_COUNT; i++) {
            MemoryUAVWorker worker = new MemoryUAVWorker(
                "mem-worker-" + i, capacityManager, waitingManager);
            workers.add(worker);
            workerExecutor.submit(worker::start);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // ルートリクエスト
    // ─────────────────────────────────────────────────────────────────

    /**
     * クライアントのルートリクエストを処理する。
     * BoundaryController.routeRequest() から委譲される。
     *
     * @param client           クライアント
     * @param server           ServerController（Physarum パラメータのリセット用）
     * @param methodName       手法名 ("DIJKSTRA" / "PS" / "BISECTIONAL_PGEPS")
     * @param numLoop          ループ数（PS / PG-EPS で使用）
     */
    public void routeRequest(
            Client client,
            ServerController server,
            String methodName,
            int numLoop) throws IOException {

        // Physarum パラメータ・隣接行列リセット（初回以外）
        // NOTE: capacityManager.initializeCapacities() はここで呼ばない。
        // routeRequest() はフライト進行中に非同期で呼ばれるため、init 呼び出しは
        // 飛行中 UAV の容量スロットを消去し孤立待機を発生させる。
        // 容量管理は initialize() の初回 init のみで行い、以後は不変。
        if (runCounter.getAndIncrement() > 0) {
            server.reset();
        }

        RouteSearcher searcher;
        switch (methodName) {
            case "Dijkstra":
                searcher = dijkstraSearcher;
                break;
            case "PS":
                searcher = psSearcher;
                break;
            case "Bisectional":
            case "StepControlled":
            default:
                searcher = pgepsSearcher;
                break;
        }

        LogManager.getInstance().log(
            "[EventDrivenMode] routeRequest: client" + client.getId()
            + ", method=" + methodName + ", numLoop=" + numLoop);

        searcher.search(client, numLoop);
    }

    // ─────────────────────────────────────────────────────────────────
    // 圧縮倍率・ドレイン
    // ─────────────────────────────────────────────────────────────────

    /**
     * 時間圧縮倍率を MemoryFlightScheduler へ伝播する。
     * @param compressionFactor 圧縮倍率（1, 10, 50, 100 など）
     */
    public void setCompressionFactor(double compressionFactor) {
        MemoryFlightScheduler.getInstance().setCompressionFactor(compressionFactor);
    }

    /**
     * 飛行中・待機中 UAV がすべて完了するまで待機する（drain フェーズ）。
     *
     * remaining = jobQueue + processing + activeFlights + waiting + pathWaiting
     * remaining == 0 になるまで待機する。
     * 60秒間完了数の増加がない場合はスタックとみなしてログ出力後に返る。
     * 10秒ごとに進捗ログを出力する。
     */
    public void waitForDrain() {
        System.out.println("[EventDrivenMode] drain 待機開始 (workers=" + WORKER_COUNT + ")");
        long lastLogTime      = System.currentTimeMillis();
        long lastProgressTime = System.currentTimeMillis();
        long lastCompleted    = 0;
        final long STALL_DETECT_MS = 60_000;

        while (true) {
            int jobQueue   = MemoryJobQueue.getInstance().getQueueSize();
            int processing = MemoryJobQueue.getInstance().getProcessingCount();
            int active     = MemoryFlightScheduler.getInstance().getActiveFlights();
            int waiting    = waitingManager    != null ? waitingManager.getTotalWaitingCount()    : 0;
            int pathWait   = pathWaitingManager != null ? pathWaitingManager.getTotalWaitingCount() : 0;
            long remaining = jobQueue + processing + active + waiting + pathWait;
            long completed = MemoryFlightScheduler.getInstance().getCompletedFlights();

            if (remaining == 0) {
                System.out.println("[EventDrivenMode] drain 完了 (残 UAV なし, completed=" + completed + ")");
                return;
            }

            // 進捗チェック（スタック検知）
            if (completed > lastCompleted) {
                lastCompleted    = completed;
                lastProgressTime = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - lastProgressTime > STALL_DETECT_MS) {
                int poolSize   = MemoryFlightScheduler.getInstance().getCurrentPoolSize();
                int poolActive = MemoryFlightScheduler.getInstance().getActiveThreadCount();
                int poolQueued = MemoryFlightScheduler.getInstance().getQueuedTaskCount();
                System.err.println("[EventDrivenMode] ★スタック検知: " + (STALL_DETECT_MS / 1000)
                    + "秒間進捗なし。残=" + remaining
                    + " (jobQueue=" + jobQueue + ", processing=" + processing
                    + ", active=" + active + ", waiting=" + waiting
                    + ", pathWaiting=" + pathWait + ", completed=" + completed
                    + ", pool=" + poolActive + "/" + poolSize + ", queued=" + poolQueued + ")");
                // 孤立待機ジョブの診断: waiting>0 かつ capacity>0 のリンクを列挙
                // → この状態は tryConsumeCapacity と enqueue の間の TOCTOU 競合で発生する
                diagnoseOrphanedWaiting();
                return;
            }

            if (System.currentTimeMillis() - lastLogTime >= 10_000) {
                int poolSize   = MemoryFlightScheduler.getInstance().getCurrentPoolSize();
                int poolActive = MemoryFlightScheduler.getInstance().getActiveThreadCount();
                int poolQueued = MemoryFlightScheduler.getInstance().getQueuedTaskCount();
                System.out.println("[EventDrivenMode] drain 進捗: 残=" + remaining
                    + " (jobQueue=" + jobQueue + ", processing=" + processing
                    + ", active=" + active + ", waiting=" + waiting
                    + ", pathWaiting=" + pathWait + ", completed=" + completed
                    + ", pool=" + poolActive + "/" + poolSize + ", queued=" + poolQueued + ")");
                lastLogTime = System.currentTimeMillis();
            }

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                System.err.println("[EventDrivenMode] waitForDrain: 割り込み発生");
                return;
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 診断
    // ─────────────────────────────────────────────────────────────────

    /**
     * 孤立待機ジョブ診断: waiting>0 かつ capacity>0 のリンクを検出して stderr に出力する。
     *
     * このような状態は tryConsumeCapacity と waitingManager.enqueue の間に
     * capacityManager.recoverCapacity が割り込む TOCTOU 競合で発生する。
     * 検出された場合、EventDriven の drain が永遠に終わらない根本原因を示す。
     */
    private void diagnoseOrphanedWaiting() {
        if (waitingManager == null || capacityManager == null) return;

        // ── linkWaiting 孤立診断 ──
        java.util.Map<String, Integer> entries = waitingManager.getWaitingEntries();
        if (entries.isEmpty()) {
            System.err.println("[EventDrivenMode] 孤立待機診断: linkWaiting エントリなし");
        } else {
            int orphaned = 0;
            StringBuilder sb = new StringBuilder("[EventDrivenMode] 孤立待機診断 (linkWaiting):\n");
            for (java.util.Map.Entry<String, Integer> e : entries.entrySet()) {
                // キー形式: "waiting:link:lo:hi"
                String[] parts = e.getKey().split(":");
                if (parts.length < 4) continue;
                try {
                    int lo  = Integer.parseInt(parts[2]);
                    int hi  = Integer.parseInt(parts[3]);
                    int cap = capacityManager.getCapacity(lo, hi);
                    sb.append(String.format("  link%d↔%d: waiting=%d, cap=%d%s%n",
                        lo, hi, e.getValue(), cap,
                        cap > 0 ? " ← ★孤立(TOCTOU競合)" : ""));
                    if (cap > 0) orphaned += e.getValue();
                } catch (NumberFormatException ex) { /* skip */ }
            }
            sb.append("  孤立ジョブ合計: ").append(orphaned);
            if (orphaned > 0) {
                sb.append(" ← tryConsumeCapacity と enqueue の間に recoverCapacity が割り込んだ");
            }
            System.err.println(sb.toString());
            LogManager.getInstance().log(sb.toString());
        }

        // ── pathWaiting 診断 ──
        if (pathWaitingManager != null) {
            int pathWaitTotal = pathWaitingManager.getTotalWaitingCount();
            java.util.Map<Integer, Integer> pathEntries = pathWaitingManager.getWaitingEntries();
            StringBuilder sb2 = new StringBuilder("[EventDrivenMode] 孤立待機診断 (pathWaiting):\n");
            sb2.append("  pathWaiting 残留 UAV 合計: ").append(pathWaitTotal).append("\n");
            if (!pathEntries.isEmpty()) {
                sb2.append("  クライアント別残留:\n");
                for (java.util.Map.Entry<Integer, Integer> e : pathEntries.entrySet()) {
                    sb2.append(String.format("    client%d: %d 機残留%n", e.getKey(), e.getValue()));
                }
                sb2.append("  ← 先頭 UAV が第1ホップを通過しなかった場合チェーンが切れる");
            }
            System.err.println(sb2.toString());
            LogManager.getInstance().log(sb2.toString());
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 状態取得
    // ─────────────────────────────────────────────────────────────────

    /** 飛行中 UAV 数 */
    public int getActiveFlights() {
        return MemoryFlightScheduler.getInstance().getActiveFlights();
    }

    /** 完了 UAV 数 */
    public int getCompletedFlights() {
        return MemoryFlightScheduler.getInstance().getCompletedFlights();
    }

    /** ジョブキューサイズ */
    public int getJobQueueSize() {
        return MemoryJobQueue.getInstance().getQueueSize();
    }

    // ─────────────────────────────────────────────────────────────────
    // 終了処理
    // ─────────────────────────────────────────────────────────────────

    /**
     * シミュレーターを停止する。BoundaryController の終了時に呼ぶ。
     */
    public void shutdown() {
        // ワーカー停止
        for (MemoryUAVWorker worker : workers) {
            worker.stop();
        }
        if (workerExecutor != null) {
            workerExecutor.shutdownNow();
        }

        // MemoryFlightScheduler 停止
        MemoryFlightScheduler.reset();

        System.out.println("[EventDrivenMode] EventDrivenMemorySimulator 停止");
        LogManager.getInstance().log("[EventDrivenMode] EventDrivenMemorySimulator 停止");
    }
}

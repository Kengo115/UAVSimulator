package legacy.polling;

import legacy.polling.route.PollingDijkstraRouteSearcher;
import legacy.polling.route.PollingPGEPSRouteSearcher;
import legacy.polling.route.PollingPSRouteSearcher;
import operator.controller.ServerController;
import operator.route.RouteSearcher;
import shared.client.Client;
import shared.client.ClientController;
import shared.item.BeaconCluster;
import shared.item.Link;
import shared.item.Uav;
import shared.util.LogManager;

import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Option A (ポーリング方式) メモリシミュレーター
 *
 * BoundaryController から委譲されるメモリモードの全体制御クラス。
 * PollingUAVFlyScheduler を起動し、ルートサーチャーを管理する。
 * Singleton パターン（実行期間中に1インスタンス）。
 */
public class PollingMemorySimulator {

    private static PollingMemorySimulator instance;

    // インメモリキュー（スレッドセーフ）
    private final Queue<Uav> flyingUavQueue = new ConcurrentLinkedQueue<>();
    private final Queue<Uav> uavQueue       = new ConcurrentLinkedQueue<>();

    // ルートサーチャー
    private PollingDijkstraRouteSearcher dijkstraSearcher;
    private PollingPSRouteSearcher       psSearcher;
    private PollingPGEPSRouteSearcher    pgepsSearcher;

    // スケジューラ
    private PollingUAVFlyScheduler scheduler;

    // 実行カウンタ（reset() を初回スキップするため）
    private final AtomicInteger runCounter = new AtomicInteger(0);

    private PollingMemorySimulator() {}

    public static synchronized PollingMemorySimulator getInstance() {
        if (instance == null) {
            instance = new PollingMemorySimulator();
        }
        return instance;
    }

    // ─────────────────────────────────────────────────────────────────
    // 初期化
    // ─────────────────────────────────────────────────────────────────

    /**
     * シミュレーター初期化。BoundaryController の起動時に呼ぶ。
     *
     * @param server           ServerController（既にトポロジ設定済み）
     * @param clientController クライアントコントローラー
     * @param beaconCluster    ビーコンクラスター
     */
    public synchronized void initialize(
            ServerController server,
            ClientController clientController,
            BeaconCluster beaconCluster) {

        int node       = ServerController.getNodeCount();
        Link[][] link  = ServerController.getLinkArray();
        int[][] adjMatrix = server.getAdjMatrix();  // minimal getter added to ServerController

        // ルートサーチャー生成
        dijkstraSearcher = new PollingDijkstraRouteSearcher(
                server, adjMatrix, link, beaconCluster, node,
                flyingUavQueue, uavQueue);

        psSearcher = new PollingPSRouteSearcher(
                server, adjMatrix, link, beaconCluster, node,
                flyingUavQueue, uavQueue);

        pgepsSearcher = new PollingPGEPSRouteSearcher(
                server, adjMatrix, link, beaconCluster, node,
                flyingUavQueue, uavQueue);

        // スケジューラ生成・起動
        scheduler = new PollingUAVFlyScheduler(
                flyingUavQueue, uavQueue,
                clientController, beaconCluster, node);
        scheduler.start();

        System.out.println("[PollingMode] PollingMemorySimulator 初期化完了");
        LogManager.getInstance().log("[PollingMode] PollingMemorySimulator 初期化完了");
    }

    // ─────────────────────────────────────────────────────────────────
    // ルートリクエスト（BoundaryController.routeRequest から呼ばれる）
    // ─────────────────────────────────────────────────────────────────

    /**
     * クライアントのルートリクエストを処理する。
     * Dijkstra のみ numLoop は無視される。
     *
     * @param client           クライアント
     * @param clientController クライアントコントローラー
     * @param server           ServerController（reset/adjMatrix 更新用）
     * @param methodName       手法名（RouteSearchMethod.getName() の値）
     *                         "Dijkstra" / "PS" / "EPS" / "Bisectional" / "StepControlled" など
     * @param numLoop          ループ数（PS/PG-EPS で使用）
     */
    public void routeRequest(
            Client client,
            ClientController clientController,
            ServerController server,
            String methodName,
            int numLoop) throws IOException {

        // Physarum パラメータ・隣接行列リセット（初回以外）
        // server.reset() は link.capacity に触れないため、ポーリングキューに影響しない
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

        searcher.search(client, numLoop);
    }

    // ─────────────────────────────────────────────────────────────────
    // 圧縮倍率・ドレイン
    // ─────────────────────────────────────────────────────────────────

    /**
     * 時間圧縮倍率を設定し、スケジューラの tick 間隔を更新する。
     * @param compressionFactor 圧縮倍率（1, 10, 50, 100 など）
     */
    public synchronized void setCompressionFactor(double compressionFactor) {
        if (scheduler != null) {
            scheduler.setCompressionFactor(compressionFactor);
        }
        System.out.println("[PollingMode] compressionFactor=" + compressionFactor);
        LogManager.getInstance().log("[PollingMode] compressionFactor=" + compressionFactor);
    }

    /**
     * 飛行中・待機中 UAV がすべて完了するまで待機する（drain フェーズ）。
     *
     * remaining == 0 になるまで無制限に待機する。
     * 10秒ごとに進捗ログを出力する。
     * 60秒間進捗がない場合はスタックとみなしてログ出力後に返る。
     */
    public void waitForDrain() {
        System.out.println("[PollingMode] drain 待機開始"
            + " (tickInterval=" + (scheduler != null ? scheduler.getTickIntervalMs() : "N/A") + "ms"
            + ", schedulerRunning=" + (scheduler != null && scheduler.isRunning()) + ")");
        long lastLogTime      = System.currentTimeMillis();
        long lastProgressTime = System.currentTimeMillis();
        long lastRemaining    = Long.MAX_VALUE;
        final long STALL_DETECT_MS = 60_000;
        // tick レート計測用（drain 開始時点のカウンタを記録）
        long drainStartMs    = System.currentTimeMillis();
        long ticksAtDrainStart = (scheduler != null) ? scheduler.getTickCount() : 0;

        while (true) {
            int flying  = flyingUavQueue.size();
            int waiting = uavQueue.size();
            long remaining = flying + waiting;

            if (remaining == 0) {
                System.out.println("[PollingMode] drain 完了 (飛行・待機 UAV なし)");
                return;
            }

            // 進捗チェック（スタック検知）
            if (remaining < lastRemaining) {
                lastRemaining    = remaining;
                lastProgressTime = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - lastProgressTime > STALL_DETECT_MS) {
                long elapsedMs   = System.currentTimeMillis() - drainStartMs;
                long ticksDone   = (scheduler != null ? scheduler.getTickCount() : 0) - ticksAtDrainStart;
                double actualTps = elapsedMs > 0 ? ticksDone * 1000.0 / elapsedMs : 0;
                double expectedTps = scheduler != null && scheduler.getTickIntervalMs() > 0
                    ? 1000.0 / scheduler.getTickIntervalMs() : 0;
                System.err.println("[PollingMode] ★スタック検知: " + (STALL_DETECT_MS / 1000)
                    + "秒間進捗なし。残 UAV=" + remaining
                    + " (flying=" + flying + ", waiting=" + waiting
                    + ", schedulerRunning=" + (scheduler != null && scheduler.isRunning())
                    + ", tickRate=" + String.format("%.1f", actualTps) + "/"
                    + String.format("%.1f", expectedTps) + " tps)");
                diagnoseNegativeCapacity();
                return;
            }

            // 10秒ごとに進捗ログ
            if (System.currentTimeMillis() - lastLogTime >= 10_000) {
                long elapsedMs   = System.currentTimeMillis() - drainStartMs;
                long ticksDone   = (scheduler != null ? scheduler.getTickCount() : 0) - ticksAtDrainStart;
                double actualTps = elapsedMs > 0 ? ticksDone * 1000.0 / elapsedMs : 0;
                double expectedTps = scheduler != null && scheduler.getTickIntervalMs() > 0
                    ? 1000.0 / scheduler.getTickIntervalMs() : 0;
                String rateStatus = (expectedTps > 0 && actualTps < expectedTps * 0.8)
                    ? " ★スペック限界(tick遅延)" : "";
                System.out.println("[PollingMode] drain 進捗: 残 UAV=" + remaining
                    + " (flying=" + flying + ", waiting=" + waiting
                    + ", schedulerRunning=" + (scheduler != null && scheduler.isRunning())
                    + ", ticks=" + (scheduler != null ? scheduler.getTickCount() : "N/A")
                    + ", tickRate=" + String.format("%.1f", actualTps) + "/"
                    + String.format("%.1f", expectedTps) + " tps" + rateStatus + ")");
                lastLogTime = System.currentTimeMillis();
            }

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                System.err.println("[PollingMode] waitForDrain: 割り込み発生");
                return;
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 終了処理
    // ─────────────────────────────────────────────────────────────────

    /**
     * シミュレーターを停止する。BoundaryController の終了時に呼ぶ。
     */
    public void shutdown() {
        if (scheduler != null) {
            scheduler.stop();
        }
        System.out.println("[PollingMode] PollingMemorySimulator 停止");
        LogManager.getInstance().log("[PollingMode] PollingMemorySimulator 停止");
    }

    // ─────────────────────────────────────────────────────────────────
    // 診断
    // ─────────────────────────────────────────────────────────────────

    /**
     * 容量が負値になっているリンクを列挙して stderr とログに出力する。
     * スタック検知時に呼び出すことで、route searcher の並行インジェクション競合による
     * 容量負値化デッドロックを確認できる。
     */
    private void diagnoseNegativeCapacity() {
        shared.item.Link[][] link = operator.controller.ServerController.getLinkArray();
        int nodeCount = operator.controller.ServerController.getNodeCount();
        if (link == null) {
            System.err.println("[PollingMode] 容量負値診断: link 配列未初期化");
            return;
        }
        int negativeCount = 0;
        StringBuilder sb = new StringBuilder("[PollingMode] 容量負値診断:\n");
        for (int i = 0; i < nodeCount; i++) {
            for (int j = 0; j < nodeCount; j++) {
                if (link[i][j] != null
                        && link[i][j].getL_tubeLength() != Double.POSITIVE_INFINITY) {
                    double cap = link[i][j].getCapacity();
                    if (cap < 0) {
                        sb.append(String.format("  link%d→%d: cap=%.0f (initCap=%.0f)%n",
                            i, j, cap, link[i][j].getInitCapacity()));
                        negativeCount++;
                    }
                }
            }
        }
        sb.append("  負値リンク総数: ").append(negativeCount);
        if (negativeCount == 0) {
            sb.append(" ← 容量負値なし（deadlock は循環依存の可能性）");
        } else {
            sb.append(" ← ★容量負値あり（並行インジェクション競合が原因）");
        }
        System.err.println(sb.toString());
        LogManager.getInstance().log(sb.toString());
    }

    // ─────────────────────────────────────────────────────────────────
    // キュー状態取得
    // ─────────────────────────────────────────────────────────────────

    /** 飛行中 UAV 数 */
    public int getFlyingCount() {
        return flyingUavQueue.size();
    }

    /** 待機中 UAV 数 */
    public int getWaitingCount() {
        return uavQueue.size();
    }

    /** 累計ポーリングtick数 */
    public long getTickCount() {
        return scheduler != null ? scheduler.getTickCount() : 0;
    }

}

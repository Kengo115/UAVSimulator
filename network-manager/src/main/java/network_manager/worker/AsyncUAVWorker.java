package network_manager.worker;
import shared.config.NullLinkAccessor;
import shared.config.SimulationContext;
import shared.redis.RedisConnectionManager;
import shared.redis.VizStateManager;

import network_manager.redis.*;
import network_manager.scheduler.FlightScheduler;
import shared.item.UAVJob;
import shared.redis.LinkCapacityManager;
import shared.redis.UAVJobQueue;
import shared.util.LogManager;

import org.redisson.api.RMap;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.MessageListener;
import org.redisson.client.codec.StringCodec;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 非同期UAVワーカー
 * Phase 3b-3: イベントスケジューリング方式の非同期Worker
 *
 * ジョブを取得し、容量チェック後にFlightSchedulerに委譲する
 * 飛行処理自体はブロックせず、即座に次のジョブを取得可能
 */
public class AsyncUAVWorker {

    private String workerId;
    private UAVJobQueue jobQueue;
    private LinkCapacityManager capacityManager;
    private WaitingUAVManager waitingManager;
    private FlightScheduler flightScheduler;

    private AtomicBoolean running = new AtomicBoolean(true);
    private AtomicInteger processedJobs = new AtomicInteger(0);

    // ジョブ取得タイムアウト（秒）
    private static final int DEQUEUE_TIMEOUT_SECONDS = 1;

    /**
     * コンストラクタ
     *
     * @param workerId ワーカーID
     */
    public AsyncUAVWorker(String workerId) {
        this.workerId = workerId;

        try {
            RedisConnectionManager connectionManager = RedisConnectionManager.getInstance();
            if (connectionManager.isConnected()) {
                this.jobQueue = new UAVJobQueue();
                this.capacityManager = new LinkCapacityManager();
                this.waitingManager = new WaitingUAVManager();
                this.flightScheduler = FlightScheduler.getInstance();

                LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " initialized");
            } else {
                throw new RuntimeException("Redis connection required");
            }
        } catch (Exception e) {
            LogManager.getInstance().error("AsyncUAVWorker " + workerId + " initialization failed", e);
            throw new RuntimeException("AsyncUAVWorker initialization failed", e);
        }
    }

    /**
     * テスト用コンストラクタ（依存性注入）
     */
    public AsyncUAVWorker(String workerId, UAVJobQueue jobQueue, LinkCapacityManager capacityManager,
                          WaitingUAVManager waitingManager, FlightScheduler flightScheduler) {
        this.workerId = workerId;
        this.jobQueue = jobQueue;
        this.capacityManager = capacityManager;
        this.waitingManager = waitingManager;
        this.flightScheduler = flightScheduler;

        LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " initialized (test mode)");
    }

    /**
     * メインループを開始
     */
    public void start() {
        LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " started");

        while (running.get()) {
            try {
                // ジョブを取得（ブロッキング、最大1秒待機）
                UAVJob job = jobQueue.dequeueJob(DEQUEUE_TIMEOUT_SECONDS, TimeUnit.SECONDS);

                if (job != null) {
                    processJob(job);
                }
                // タイムアウト時は次のループへ

            } catch (InterruptedException e) {
                LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " interrupted");
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                LogManager.getInstance().error("AsyncUAVWorker " + workerId + " error", e);
                // エラーでもワーカーは継続
            }
        }

        LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " stopped");
    }

    /**
     * ジョブを処理（非同期・即座にreturn）
     *
     * @param job UAVジョブ
     */
    private void processJob(UAVJob job) {
        // Phase 3b-8: セッションID検証
        if (!flightScheduler.isValidSession(job)) {
            LogManager.getInstance().log(
                "Phase 3b-8: Worker " + workerId + " 別セッションのジョブをスキップ (client" + job.getClientId() + " UAV" + job.getUavId() + ")"
            );
            return;
        }

        int[] path = job.getPath();
        int startIndex = job.getCurrentPathIndex();
        int fromNode = path[startIndex];
        int toNode = path[startIndex + 1];

        LogManager.getInstance().log(
            "Phase 3b-3: Worker " + workerId + " ジョブ取得 client" + job.getClientId() + " UAV" + job.getUavId() +
            " (linkIndex=" + startIndex + ", link=" + fromNode + "→" + toNode + ")"
        );

        // 容量チェック + 消費
        boolean acquired = capacityManager.tryConsumeCapacity(fromNode, toNode);

        if (!acquired) {
            // 容量不足 → 待機キューへ
            // Phase 3b-9: 待機開始時刻を記録
            job.startWaiting();
            waitingManager.enqueue(fromNode, toNode, job);

            // 可視化: PRE_WAIT（第一ホップ容量超過、未飛行）として記録
            VizStateManager.getInstance().reportPreWait(job.getUavId(), job.getClientId(), fromNode);

            LogManager.getInstance().log(
                "Phase 3b-3: Worker " + workerId + " client" + job.getClientId() + " UAV" + job.getUavId() +
                " 容量不足、待機 (link=" + fromNode + "→" + toNode + ")"
            );
            return;
        }

        // 飛行開始（FlightSchedulerに委譲、即座にreturn）
        flightScheduler.startFlight(job);

        processedJobs.incrementAndGet();

        // ← ここで即座にreturn、次のジョブを取得可能
    }

    /**
     * ワーカーを停止
     */
    public void stop() {
        running.set(false);
        LogManager.getInstance().log("Phase 3b-3: AsyncUAVWorker " + workerId + " stop requested");
    }

    /**
     * 処理したジョブ数を取得
     */
    public int getProcessedJobs() {
        return processedJobs.get();
    }

    /**
     * ワーカーIDを取得
     */
    public String getWorkerId() {
        return workerId;
    }

    /**
     * 実行中かどうか
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * メインメソッド（別プロセス/コンテナとして起動時）
     * Redis Hashからセッション設定を読み取り、SimulationContextを初期化し、
     * WORKER_COUNT個のワーカースレッドを起動する。
     * FlightSchedulerはシングルトンとして全ワーカーで共有される。
     */
    public static void main(String[] args) {
        // ワーカー数を取得（デフォルト4）
        int workerCount = 4;
        String wcEnv = System.getenv("WORKER_COUNT");
        if (wcEnv != null && !wcEnv.isEmpty()) {
            try {
                workerCount = Integer.parseInt(wcEnv);
            } catch (NumberFormatException e) {
                // デフォルト値を使用
            }
        }

        LogManager.getInstance().log("Phase 3b-3: Starting network-manager (workers=" + workerCount + ")");

        try {
            // Redis接続
            RedisConnectionManager.getInstance().connect();
            RedissonClient redisClient = RedisConnectionManager.getInstance().getClient();

            // SimulationContextをNullLinkAccessorで初期化（worker側ではLink[][]不在）
            SimulationContext ctx = SimulationContext.getInstance();
            ctx.setLinkAccessor(new NullLinkAccessor());

            // Redis Hashからセッション設定を読み取り（operatorが書き込むまで待機）
            String sessionId = waitForSessionConfig(redisClient);

            RMap<String, String> sessionConfig = redisClient.getMap("session:config");
            String resultDir = sessionConfig.get("resultDir");
            if (resultDir != null) {
                ctx.setResultDir(resultDir);
            }
            String largeScaleStr = sessionConfig.get("largeScaleMode");
            if (largeScaleStr != null) {
                ctx.setLargeScaleMode(Boolean.parseBoolean(largeScaleStr));
            }
            String cfStr = sessionConfig.get("compressionFactor");
            double compressionFactor = cfStr != null ? Double.parseDouble(cfStr) : 1.0;

            // FlightSchedulerにセッション設定を反映（シングルトン、全ワーカーで共有）
            FlightScheduler scheduler = FlightScheduler.getInstance();
            scheduler.setSessionId(sessionId);
            scheduler.setCompressionFactor(compressionFactor);
            scheduler.resetCounters();

            LogManager.getInstance().log("Phase 3b-3: セッション設定読み取り完了 (sessionId=" + sessionId +
                ", resultDir=" + resultDir + ", cf=" + compressionFactor + ")");

            // 複数ワーカースレッドを起動
            final java.util.List<AsyncUAVWorker> workers = new java.util.ArrayList<>();
            ExecutorService workerExecutor = Executors.newFixedThreadPool(workerCount);
            for (int i = 0; i < workerCount; i++) {
                AsyncUAVWorker worker = new AsyncUAVWorker("worker-" + (i + 1));
                workers.add(worker);
                workerExecutor.submit(() -> worker.start());
            }
            LogManager.getInstance().log("Phase 3b-3: " + workerCount + "ワーカースレッドを起動しました");

            // session:control Pub/Subを購読（SHUTDOWN, 設定変更に対応）
            RTopic controlTopic = redisClient.getTopic(UAVEventChannels.SESSION_CONTROL, StringCodec.INSTANCE);
            controlTopic.addListener(String.class, new MessageListener<String>() {
                @Override
                public void onMessage(CharSequence channel, String message) {
                    LogManager.getInstance().log("Phase 3b-3: session:control 受信: " + message);
                    if (message.startsWith("SHUTDOWN")) {
                        for (AsyncUAVWorker w : workers) {
                            w.stop();
                        }
                    } else if (message.startsWith("SET_COMPRESSION:")) {
                        try {
                            double cf = Double.parseDouble(message.substring("SET_COMPRESSION:".length()));
                            FlightScheduler.getInstance().setCompressionFactor(cf);
                            LogManager.getInstance().log("Phase 3b-3: compressionFactor更新: " + cf);
                        } catch (NumberFormatException e) {
                            LogManager.getInstance().error("Phase 3b-3: SET_COMPRESSION パース失敗: " + message, e);
                        }
                    } else if (message.equals("PAUSE")) {
                        FlightScheduler.getInstance().setPaused(true);
                    } else if (message.equals("RESUME")) {
                        FlightScheduler.getInstance().setPaused(false);
                    } else if (message.equals("CANCEL_ALL")) {
                        FlightScheduler.getInstance().cancelAllFlights();
                    } else if (message.startsWith("START:")) {
                        // 新セッション開始: セッションIDを更新して再初期化
                        String newSessionId = message.substring("START:".length());
                        FlightScheduler.getInstance().setSessionId(newSessionId);
                        FlightScheduler.getInstance().resetCounters();
                        // セッション設定を再読み取り
                        RMap<String, String> config = redisClient.getMap("session:config");
                        String cf = config.get("compressionFactor");
                        if (cf != null) {
                            FlightScheduler.getInstance().setCompressionFactor(Double.parseDouble(cf));
                        }
                        LogManager.getInstance().log("Phase 3b-3: 新セッション開始: " + newSessionId);
                    }
                }
            });

            // シャットダウンフック
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                LogManager.getInstance().log("Phase 3b-3: Shutdown hook - stopping all workers");
                for (AsyncUAVWorker w : workers) {
                    w.stop();
                }
                workerExecutor.shutdownNow();
                FlightScheduler.getInstance().shutdown();
                RedisConnectionManager.getInstance().disconnect();
            }));

            // 全ワーカースレッドの完了を待機
            workerExecutor.shutdown();
            workerExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS);

        } catch (Exception e) {
            LogManager.getInstance().error("AsyncUAVWorker startup failed", e);
            System.exit(1);
        }
    }

    /**
     * Redis Hashからセッション設定が書き込まれるまで待機する
     * @param redisClient RedissonClient
     * @return セッションID
     */
    private static String waitForSessionConfig(RedissonClient redisClient) {
        // SESSION_ID環境変数が設定されている場合はそれを使用
        String envSessionId = System.getenv("SESSION_ID");
        if (envSessionId != null && !envSessionId.isEmpty()) {
            LogManager.getInstance().log("Phase 3b-3: SESSION_ID環境変数を使用: " + envSessionId);
            return envSessionId;
        }

        // Redis Hashからセッション設定を待機
        LogManager.getInstance().log("Phase 3b-3: セッション設定を待機中...");
        while (true) {
            try {
                RMap<String, String> sessionConfig = redisClient.getMap("session:config");
                String sessionId = sessionConfig.get("sessionId");
                if (sessionId != null && !sessionId.isEmpty()) {
                    return sessionId;
                }
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("セッション設定待機中に中断されました", e);
            }
        }
    }
}

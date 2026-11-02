package shared.util;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * ログを管理するクラス
 * コンソールへの出力とログファイルへの書き込みを管理する
 * 1時間ごとにログファイルをローテーションする機能を持つ
 * Phase 9: 環境変数LOG_DIRに対応
 */
public class LogManager {
    // シングルトンインスタンス
    private static LogManager instance;

    // Phase 9: ログファイルのパス（環境変数から取得、デフォルトは src/log）
    private static final String LOG_DIRECTORY = initLogDirectory();
    private static final String LOG_FILE_PREFIX = LOG_DIRECTORY + "/simulator_";
    private static final String LOG_FILE_SUFFIX = ".log";

    /**
     * Phase 9: 環境変数からログディレクトリを取得
     */
    private static String initLogDirectory() {
        String envLogDir = System.getenv("LOG_DIR");
        if (envLogDir != null && !envLogDir.isEmpty()) {
            return envLogDir;
        }
        return "src/log";  // デフォルト
    }

    /**
     * Phase 9: ログディレクトリを取得
     * @return ログディレクトリのパス
     */
    public static String getLogDirectory() {
        return LOG_DIRECTORY;
    }

    // ログモード
    private boolean loggingEnabled = false;

    // ファイルライター
    private PrintWriter logWriter;

    // シミュレーション時間管理
    private long simulationStartTime = 0;
    private int currentLogHour = 0;
    private String currentLogFilePath;

    // Phase 9: スレッド数遷移ログ（LOG_DIRECTORYを使用）
    private String threadCountLogFile;
    private PrintWriter threadCountWriter;
    private int lastRecordedThreadCount = -1;

    // Redis I/O レイテンシ統計ログ
    private PrintWriter redisIoWriter;

    // JVM メモリ使用量遷移ログ
    private PrintWriter memoryLogWriter;

    /**
     * プライベートコンストラクタ
     */
    private LogManager() {
        // ログディレクトリが存在しない場合は作成
        File logDir = new File(LOG_DIRECTORY);
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
    }
    
    /**
     * シングルトンインスタンスを取得する
     * @return LogManagerのインスタンス
     */
    public static synchronized LogManager getInstance() {
        if (instance == null) {
            instance = new LogManager();
        }
        return instance;
    }
    
    /**
     * シミュレーション開始時刻を設定する
     * これを呼び出すと、ログファイルが1時間ごとにローテーションされる
     * @param startTime シミュレーション開始時刻（ミリ秒）
     */
    public void setSimulationStartTime(long startTime) {
        this.simulationStartTime = startTime;
        this.currentLogHour = 0;

        // 既存のログファイルがあれば閉じる
        if (logWriter != null) {
            logWriter.close();
            logWriter = null;
        }

        // 最初のログファイルを開く
        if (loggingEnabled) {
            openLogFileForHour(0);
        }
    }

    /**
     * 指定した時間のログファイルを開く
     * @param hour シミュレーション開始からの時間（時）
     */
    private void openLogFileForHour(int hour) {
        // 既存のログファイルがあれば閉じる
        if (logWriter != null) {
            logWriter.flush();
            logWriter.close();
            logWriter = null;
        }

        try {
            currentLogFilePath = LOG_FILE_PREFIX + hour + LOG_FILE_SUFFIX;
            logWriter = new PrintWriter(new FileWriter(currentLogFilePath, false));
            currentLogHour = hour;

            // ヘッダーを書き込む
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
            String timestamp = dateFormat.format(new Date());
            logWriter.println("# ログファイル: simulator_" + hour + ".log");
            logWriter.println("# 開始時刻: " + timestamp);
            logWriter.println("# シミュレーション時間: " + hour + "時間目〜" + (hour + 1) + "時間目");
            logWriter.println("#");
            logWriter.flush();

            System.out.println("[LogManager] ログファイルをローテーション: " + currentLogFilePath);
        } catch (IOException e) {
            System.err.println("ログファイルのオープンに失敗しました: " + e.getMessage());
        }
    }

    /**
     * シミュレーション時間に基づいてログファイルをローテーションする
     */
    private void checkAndRotateLogFile() {
        if (simulationStartTime == 0) {
            return; // シミュレーション時間管理が有効でない場合は何もしない
        }

        long elapsedMs = System.currentTimeMillis() - simulationStartTime;
        int newHour = (int) (elapsedMs / (60 * 60 * 1000));

        if (newHour > currentLogHour) {
            openLogFileForHour(newHour);
        }
    }

    /**
     * ログモードを設定する
     * @param enabled ログを有効にするかどうか
     */
    public void setLoggingEnabled(boolean enabled) {
        this.loggingEnabled = enabled;

        if (enabled) {
            try {
                // 初期ログファイルを開く（シミュレーション時間が設定されていれば hour 0 から）
                if (simulationStartTime > 0) {
                    openLogFileForHour(0);
                } else {
                    currentLogFilePath = LOG_FILE_PREFIX + "0" + LOG_FILE_SUFFIX;
                    logWriter = new PrintWriter(new FileWriter(currentLogFilePath, false));
                }
                log("ログ記録を開始しました");
            } catch (IOException e) {
                System.err.println("ログファイルのオープンに失敗しました: " + e.getMessage());
                this.loggingEnabled = false;
            }
        } else if (logWriter != null) {
            log("ログ記録を終了しました");
            logWriter.close();
            logWriter = null;
        }
    }
    
    /**
     * ログモードが有効かどうかを取得する
     * @return ログモードが有効な場合はtrue
     */
    public boolean isLoggingEnabled() {
        return loggingEnabled;
    }
    
    /**
     * ログを記録する
     * @param message ログメッセージ
     */
    public void log(String message) {
        if (!loggingEnabled) return;

        // タイムスタンプを追加
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String timestamp = dateFormat.format(new Date());
        String formattedMessage = timestamp + " - " + message;

        // コンソールに出力
        System.out.println(formattedMessage);

        // ログファイルに書き込み
        // ログファイルのローテーションチェック
        checkAndRotateLogFile();

        if (logWriter != null) {
            logWriter.println(formattedMessage);
            logWriter.flush();
        }
    }
    
    /**
     * エラーログを記録する
     * @param message エラーメッセージ
     */
    public void error(String message) {
        if (!loggingEnabled) return;

        // タイムスタンプを追加
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String timestamp = dateFormat.format(new Date());
        String formattedMessage = timestamp + " - ERROR: " + message;

        // コンソールに出力
        System.err.println(formattedMessage);

        // ログファイルに書き込み
        checkAndRotateLogFile();

        if (logWriter != null) {
            logWriter.println(formattedMessage);
            logWriter.flush();
        }
    }

    /**
     * エラーログを記録する
     * @param message エラーメッセージ
     * @param e 例外
     */
    public void error(String message, Exception e) {
        if (!loggingEnabled) return;

        // タイムスタンプを追加
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String timestamp = dateFormat.format(new Date());
        String formattedMessage = timestamp + " - ERROR: " + message + ": " + e.getMessage();

        // コンソールに出力
        System.err.println(formattedMessage);

        // ログファイルに書き込み
        checkAndRotateLogFile();

        if (logWriter != null) {
            logWriter.println(formattedMessage);
            e.printStackTrace(logWriter);
            logWriter.flush();
        }

        // コンソールにスタックトレースを出力
        e.printStackTrace(System.err);
    }
    
    /**
     * リソースを解放する
     */
    public void close() {
        if (logWriter != null) {
            logWriter.close();
            logWriter = null;
        }
        // スレッド数遷移ログを閉じる
        closeThreadCountLog();
        // Redis I/O 統計ログを閉じる
        closeRedisIoLog();
        // メモリ使用量遷移ログを閉じる
        closeMemoryLog();
        // シミュレーション時間管理をリセット
        simulationStartTime = 0;
        currentLogHour = 0;
        currentLogFilePath = null;
    }

    /**
     * 現在のログファイルパスを取得する
     * @return 現在のログファイルパス
     */
    public String getCurrentLogFilePath() {
        return currentLogFilePath;
    }

    /**
     * 現在のログファイル番号（時間）を取得する
     * @return 現在のログファイル番号
     */
    public int getCurrentLogHour() {
        return currentLogHour;
    }

    /**
     * スレッド数遷移ログを初期化する
     * シミュレーション開始時に呼び出す
     */
    public void initThreadCountLog() {
        try {
            // Phase 9: LOG_DIRECTORYを使用
            threadCountLogFile = LOG_DIRECTORY + "/thread_count.log";
            threadCountWriter = new PrintWriter(new FileWriter(threadCountLogFile, false));
            threadCountWriter.println("# スレッド数遷移ログ");
            threadCountWriter.println("# timestamp,elapsed_sec,thread_count,event");
            threadCountWriter.flush();
            lastRecordedThreadCount = -1;
            System.out.println("[LogManager] スレッド数遷移ログを初期化: " + threadCountLogFile);
        } catch (IOException e) {
            System.err.println("スレッド数遷移ログのオープンに失敗しました: " + e.getMessage());
        }
    }

    /**
     * スレッド数の変更を記録する
     * 前回と異なる場合のみ出力する
     *
     * @param threadCount 現在のスレッド数
     * @param event イベント種別（SCALE_UP, SCALE_DOWN, INIT など）
     */
    public void logThreadCountChange(int threadCount, String event) {
        if (threadCount == lastRecordedThreadCount) {
            return; // 変更なしの場合は出力しない
        }

        lastRecordedThreadCount = threadCount;

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String timestamp = dateFormat.format(new Date());

        double elapsedSec = 0.0;
        if (simulationStartTime > 0) {
            elapsedSec = (System.currentTimeMillis() - simulationStartTime) / 1000.0;
        }

        String logLine = String.format("%s,%.3f,%d,%s", timestamp, elapsedSec, threadCount, event);

        // コンソールにも出力
        System.out.println("[ThreadCount] " + logLine);

        // ファイルに書き込み
        if (threadCountWriter != null) {
            threadCountWriter.println(logLine);
            threadCountWriter.flush();
        }
    }

    /**
     * スレッド数遷移ログを閉じる
     */
    public void closeThreadCountLog() {
        if (threadCountWriter != null) {
            threadCountWriter.flush();
            threadCountWriter.close();
            threadCountWriter = null;
            System.out.println("[LogManager] スレッド数遷移ログを閉じました");
        }
    }

    /**
     * Redis I/O レイテンシ統計ログを初期化する。
     * FlightScheduler の初期化時に呼ぶ。
     */
    public void initRedisIoLog() {
        try {
            String path = LOG_DIRECTORY + "/redis_io.log";
            redisIoWriter = new PrintWriter(new FileWriter(path, false));
            redisIoWriter.println("# Redis I/O レイテンシ統計ログ (10秒ごとの集計)");
            redisIoWriter.println("# timestamp,elapsed_sec"
                + ",recover_count,recover_avg_us,recover_max_us"
                + ",consume_count,consume_avg_us,consume_max_us"
                + ",hasWait_count,hasWait_avg_us,hasWait_max_us"
                + ",dequeue_count,dequeue_avg_us,dequeue_max_us"
                + ",enqueue_count,enqueue_avg_us,enqueue_max_us");
            redisIoWriter.flush();
            System.out.println("[LogManager] Redis I/O 統計ログを初期化: " + path);
        } catch (IOException e) {
            System.err.println("Redis I/O 統計ログのオープンに失敗しました: " + e.getMessage());
        }
    }

    /**
     * Redis I/O 統計を1行書き込む。
     * loggingEnabled に依存しない（常に書き込む）。
     *
     * @param rc  recover 呼び出し数
     * @param rt  recover 合計ns
     * @param rm  recover 最大ns
     * @param cc  consume 呼び出し数
     * @param ct  consume 合計ns
     * @param cm  consume 最大ns
     * @param hc  hasWait 呼び出し数
     * @param ht  hasWait 合計ns
     * @param hm  hasWait 最大ns
     * @param dc  dequeue 呼び出し数
     * @param dt  dequeue 合計ns
     * @param dm  dequeue 最大ns
     * @param ec  enqueue 呼び出し数
     * @param et  enqueue 合計ns
     * @param em  enqueue 最大ns
     */
    public void logRedisIoStats(
            long rc, long rt, long rm,
            long cc, long ct, long cm,
            long hc, long ht, long hm,
            long dc, long dt, long dm,
            long ec, long et, long em) {

        if (redisIoWriter == null) return;

        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String ts = fmt.format(new Date());
        double elapsed = simulationStartTime > 0
            ? (System.currentTimeMillis() - simulationStartTime) / 1000.0 : 0.0;

        String line = String.format("%s,%.3f"
            + ",%d,%.1f,%.1f"
            + ",%d,%.1f,%.1f"
            + ",%d,%.1f,%.1f"
            + ",%d,%.1f,%.1f"
            + ",%d,%.1f,%.1f",
            ts, elapsed,
            rc, rc > 0 ? rt / 1000.0 / rc : 0.0, rm / 1000.0,
            cc, cc > 0 ? ct / 1000.0 / cc : 0.0, cm / 1000.0,
            hc, hc > 0 ? ht / 1000.0 / hc : 0.0, hm / 1000.0,
            dc, dc > 0 ? dt / 1000.0 / dc : 0.0, dm / 1000.0,
            ec, ec > 0 ? et / 1000.0 / ec : 0.0, em / 1000.0
        );

        redisIoWriter.println(line);
        redisIoWriter.flush();
    }

    /**
     * Redis I/O 統計ログを閉じる
     */
    public void closeRedisIoLog() {
        if (redisIoWriter != null) {
            redisIoWriter.flush();
            redisIoWriter.close();
            redisIoWriter = null;
        }
    }

    /**
     * JVM メモリ使用量遷移ログを初期化する。
     * シミュレーション開始直前（PerformanceSampler 起動前）に呼ぶ。
     */
    public void initMemoryLog() {
        try {
            String path = LOG_DIRECTORY + "/memory_usage.log";
            memoryLogWriter = new PrintWriter(new FileWriter(path, false));
            memoryLogWriter.println("# JVM メモリ使用量遷移ログ (10秒ごとの集計)");
            memoryLogWriter.println("# timestamp,elapsed_sec,"
                + "heap_used_MB,heap_committed_MB,heap_max_MB,"
                + "gc_count,gc_time_ms,cpu_percent");
            memoryLogWriter.flush();
            System.out.println("[LogManager] メモリ使用量遷移ログを初期化: " + path);
        } catch (IOException e) {
            System.err.println("メモリ使用量遷移ログのオープンに失敗しました: " + e.getMessage());
        }
    }

    /**
     * JVM メモリ使用量を1行書き込む。
     *
     * @param heapUsedMB      ヒープ使用量 (MB)
     * @param heapCommittedMB ヒープコミット量 (MB)
     * @param heapMaxMB       ヒープ最大量 (MB)
     * @param gcCount         GC 累積実行回数
     * @param gcTimeMs        GC 累積時間 (ms)
     * @param cpuPercent      プロセス CPU 利用率 (%)
     */
    public void logMemoryUsage(double heapUsedMB, double heapCommittedMB, double heapMaxMB,
                               long gcCount, long gcTimeMs, double cpuPercent) {
        if (memoryLogWriter == null) return;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        String ts = fmt.format(new Date());
        double elapsed = simulationStartTime > 0
            ? (System.currentTimeMillis() - simulationStartTime) / 1000.0 : 0.0;
        memoryLogWriter.println(String.format("%s,%.3f,%.1f,%.1f,%.1f,%d,%d,%.1f",
            ts, elapsed, heapUsedMB, heapCommittedMB, heapMaxMB, gcCount, gcTimeMs, cpuPercent));
        memoryLogWriter.flush();
    }

    /**
     * JVM メモリ使用量遷移ログを閉じる
     */
    public void closeMemoryLog() {
        if (memoryLogWriter != null) {
            memoryLogWriter.flush();
            memoryLogWriter.close();
            memoryLogWriter = null;
        }
    }

    /**
     * Phase 7-10: メモリ使用量をログに記録する
     */
    public void logMemoryUsage() {
        Runtime runtime = Runtime.getRuntime();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        long maxMemory = runtime.maxMemory();

        String message = String.format(
            "Phase 7-10 [メモリ]: 使用=%dMB, 空き=%dMB, 合計=%dMB, 最大=%dMB (使用率=%.1f%%)",
            usedMemory / (1024 * 1024),
            freeMemory / (1024 * 1024),
            totalMemory / (1024 * 1024),
            maxMemory / (1024 * 1024),
            (double) usedMemory / totalMemory * 100
        );

        log(message);
    }

    /**
     * Phase 7-10: メモリ使用量を取得する（MB単位）
     * @return 使用中メモリ（MB）
     */
    public long getUsedMemoryMB() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    /**
     * Phase 7-10: 統計サマリーをログに出力
     * @param clientCount 生成クライアント数
     * @param elapsedMs 経過時間（ミリ秒）
     */
    public void logSimulationSummary(int clientCount, long elapsedMs) {
        log("=== Phase 7-10 シミュレーションサマリー ===");
        log("  生成クライアント数: " + clientCount);
        log("  経過時間: " + (elapsedMs / 1000) + "秒 (" + (elapsedMs / 60000) + "分)");
        log("  平均生成間隔: " + String.format("%.2f", (double) elapsedMs / clientCount / 1000) + "秒/クライアント");
        logMemoryUsage();
        log("==========================================");
    }
}

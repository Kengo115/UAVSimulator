package shared.util;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/**
 * 時間圧縮シミュレーション比較実験のベンチマーク結果を CSV に記録する。
 *
 * 出力先: {baseDir}/benchmark.csv
 * 列: mode, compressionFactor, simulationHours,
 *     loopElapsedSec, drainElapsedSec,
 *     completedUAVs_actual, generatedUAVs,
 *     peakMemoryMB, avgCpuPercent
 */
public class BenchmarkRecorder {

    /**
     * ベンチマーク結果を CSV に追記する。
     *
     * @param baseDir             出力先ベースディレクトリ（RESULT_BASE_DIR など）
     * @param mode                ワーカーモード名（"Redis", "MemoryPolling", "MemoryEventDriven"）
     * @param compressionFactor   時間圧縮倍率（1, 10, 50, 100 など）
     * @param simulationHours     シミュレーション時間（時）
     * @param loopElapsedSec      生成フェーズのループ実経過時間（秒）
     * @param drainElapsedSec     ドレインフェーズの実経過時間（秒）
     * @param completedUAVs_actual 実際に完了した UAV 数
     * @param generatedUAVs       生成した UAV 総数
     * @param peakMemoryMB        ピーク JVM メモリ使用量（MB）
     * @param avgCpuPercent       平均 CPU 利用率（%）
     */
    public static void record(String baseDir, String mode, double compressionFactor,
                              double simulationHours, double loopElapsedSec, double drainElapsedSec,
                              int completedUAVs_actual, int generatedUAVs,
                              double peakMemoryMB, double avgCpuPercent) {
        new File(baseDir).mkdirs();
        String csvPath = baseDir + "/benchmark.csv";

        File file = new File(csvPath);
        boolean writeHeader = !file.exists() || file.length() == 0;

        try (FileWriter writer = new FileWriter(csvPath, true)) {
            if (writeHeader) {
                writer.write("mode,compressionFactor,simulationHours,"
                    + "loopElapsedSec,drainElapsedSec,"
                    + "completedUAVs_actual,generatedUAVs,"
                    + "peakMemoryMB,avgCpuPercent\n");
            }
            writer.write(String.format("%s,%.0f,%.4f,%.1f,%.1f,%d,%d,%.1f,%.1f\n",
                mode, compressionFactor, simulationHours,
                loopElapsedSec, drainElapsedSec,
                completedUAVs_actual, generatedUAVs,
                peakMemoryMB, avgCpuPercent));
            System.out.println("[BenchmarkRecorder] 記録完了: " + csvPath
                + " (mode=" + mode + ", CF=" + (int)compressionFactor
                + ", loop=" + String.format("%.1f", loopElapsedSec) + "s"
                + ", drain=" + String.format("%.1f", drainElapsedSec) + "s"
                + ", completed=" + completedUAVs_actual + "/" + generatedUAVs + ")");
        } catch (IOException e) {
            System.err.println("[BenchmarkRecorder] CSV書き込みエラー: " + e.getMessage());
        }
    }
}

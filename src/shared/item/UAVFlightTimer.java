package shared.item;

import shared.util.LogManager;

public class UAVFlightTimer {
    private long startTime;
    private long totalElapsedTime;
    private boolean isTiming;

    public UAVFlightTimer() {
        this.startTime = 0;
        this.totalElapsedTime = 0;
        this.isTiming = false;
    }

    public void start(Uav uav) {
        if (!isTiming) {
            // 再開時に累積飛行時間をリセットする。
            // processWaitingUAVs が setBaseFlightDistance で「再開ノードまでの累積距離」を
            // 保存するため、タイマーは 0 から再スタートしないと flightDistance が
            // 二重計上になり UAV が実際より先の位置に計算されてしまう。
            this.totalElapsedTime = 0;
            this.startTime = System.currentTimeMillis();
            this.isTiming = true;
            String message = "client" + uav.getClientId() + " No" + uav.getId() + " 飛行タイマーが開始されました。";
            LogManager.getInstance().log(message);
        }
    }

    public void stop(Uav uav) {
        if (isTiming) {
            totalElapsedTime += (System.currentTimeMillis() - startTime);
            isTiming = false;
            String message = "client" + uav.getClientId() + " No" + uav.getId() + " 飛行タイマーが停止されました 累積飛行時間 " + totalElapsedTime / 1000 + " s";
            LogManager.getInstance().log(message);
        }
    }

    public long getFlightTime() {
        if (isTiming) {
            return (totalElapsedTime + (System.currentTimeMillis() - startTime)) / 1000;
        }
        return totalElapsedTime / 1000;
    }

    /** ミリ秒精度で飛行時間を返す（高CF環境での切り捨て誤差対策用）。 */
    public long getFlightTimeMs() {
        if (isTiming) {
            return totalElapsedTime + (System.currentTimeMillis() - startTime);
        }
        return totalElapsedTime;
    }

    public void reset() {
        this.startTime = 0;
        this.totalElapsedTime = 0;
        this.isTiming = false;
        LogManager.getInstance().log("飛行タイマーがリセットされました");
    }

    public void cancel(Uav uav) {
        if (isTiming) {
            stop(uav);
        }
        
        String message = "client" + uav.getClientId() + " No" + uav.getId() + " が目的地に到着しました。";
        LogManager.getInstance().log(message);
    }
    
    public void cancel(Uav uav, Link[][] link, double totalPathDistance) {
        if (isTiming) {
            stop(uav);
        }
        
        // 実際の飛行距離（飛行時間×速度）を計算
        double actualFlightDistance = (totalElapsedTime / 1000.0) * uav.getSpeed();
        
        // 正確な飛行距離は引数から取得
        double accurateFlightDistance = totalPathDistance;
        
        String message = "client" + uav.getClientId() + " No" + uav.getId() + " が目的地に到着しました。" + 
                        "（実際の飛行距離：" + String.format("%.2f", actualFlightDistance) + 
                        "，正確な飛行距離：" + String.format("%.2f", accurateFlightDistance) + "）";
        LogManager.getInstance().log(message);
    }
}

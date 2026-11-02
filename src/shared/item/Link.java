package shared.item;

public class Link {
    //beacon1-beacon2のリンク情報
    private Beacon beacon1;
    private Beacon beacon2;
    private double distance;
    private double capacity;
    private double initCapacity;
    private int flyingUAV;
    private int waitingUAV;  // Phase 7-4: 待機中UAV数
    private double congestionRate;
    private double loadRate;  // Phase 7-4: 負荷率（飛行中+待機中）/容量
    // リンクの基本パラメータ
    private double Q_tubeFlow;
    private double D_tubeThickness;
    private double initD_tubeThickness;
    private double L_tubeLength;
    private double initL_tubeLength;


    public void setLink(Beacon beacon1, Beacon beacon2, double capacity) {
        this.beacon1 = beacon1;
        this.beacon2 = beacon2;
        this.capacity = capacity;
        this.initCapacity = capacity;
    }


    public void setDistance(double distance) {
        this.distance = distance;
    }
    public void setD_tubeThickness(double D_tubeThickness) {
        this.D_tubeThickness = D_tubeThickness;
    }
    public void setL_tubeLength(double L_tubeLength) {
        this.L_tubeLength = L_tubeLength;
    }
    public void setQ_tubeFlow(double q_tubeFlow) {
        Q_tubeFlow = q_tubeFlow;
    }
    public void setInitD_tubeThickness(double initD_tubeThickness) {
        this.initD_tubeThickness = initD_tubeThickness;
    }
    public void setInitL_tubeLength(double initL_tubeLength) {
        this.initL_tubeLength = initL_tubeLength;
    }
    public void setCongestionRate(double congestionRate) {
        this.congestionRate = congestionRate;
    }
    public void setFlyingUAV(int flyingUAV) {
        this.flyingUAV = flyingUAV;
    }

    //接続ビーコンを返す
    public Beacon getBeacon1() {
        return beacon1;
    }
    public Beacon getBeacon2() {
        return beacon2;
    }
    public synchronized void setCapacity(double capacity) {
        this.capacity = capacity;
    }

    //容量を返す
    public synchronized double getCapacity() {
        return capacity;
    }

    public synchronized void decrementCapacity() {
        capacity--;
    }

    /**
     * 容量が 1 以上あれば 1 消費して true を返す。0 以下なら何もせず false を返す。
     * check と decrement をアトミックに行い、並行スレッドによる負値化を防ぐ。
     */
    public synchronized boolean tryDecrementCapacity() {
        if (capacity <= 0) return false;
        capacity--;
        return true;
    }

    public synchronized void incrementCapacity() {
        capacity++;
    }

    /**
     * 双方向リンクの容量をアトミックに検査・消費する。
     *
     * tryDecrementCapacity(A→B) + decrementCapacity(B→A) の非アトミックペアを置き換える。
     * 反対方向同時進入による TOCTOU 競合（容量負値化デッドロック）を防ぐ。
     *
     * ロック取得順を System.identityHashCode の昇順に固定することで
     * スレッド間デッドロックを防止する。
     *
     * @param forward 進行方向リンク (A→B)
     * @param reverse 逆方向リンク (B→A)
     * @return 両方向とも capacity >= 1 ならデクリメントして true、不足なら false
     */
    public static boolean tryDecrementBidirectional(Link forward, Link reverse) {
        Link first  = System.identityHashCode(forward) <= System.identityHashCode(reverse)
                      ? forward : reverse;
        Link second = (first == forward) ? reverse : forward;
        synchronized (first) {
            synchronized (second) {
                if (forward.capacity >= 1 && reverse.capacity >= 1) {
                    forward.capacity--;
                    reverse.capacity--;
                    return true;
                }
                return false;
            }
        }
    }
    //飛行中のUAV数を返す
    public double getFlyingUAV() {
        return flyingUAV;
    }
    //混雑率を返す
    public double getCongestionRate() {
        return congestionRate;
    }
    //管の太さを返す
    public double getD_tubeThickness() {
        return D_tubeThickness;
    }
    //管の長さを返す
    public double getL_tubeLength() {
        return L_tubeLength;
    }
    public double getInitD_tubeThickness() {
        return initD_tubeThickness;
    }
    public double getInitL_tubeLength() {
        return initL_tubeLength;
    }

    public double getDistance() {
        return distance;
    }

    public double getQ_tubeFlow() {
        return Q_tubeFlow;
    }

    //混雑率を計算する
    public void calcCongestionRate() {
        congestionRate = flyingUAV / capacity;
    }

    public double getInitCapacity() {
        return initCapacity;
    }

    // Phase 7-4: 待機中UAV関連メソッド
    public int getWaitingUAV() {
        return waitingUAV;
    }

    public void setWaitingUAV(int waitingUAV) {
        this.waitingUAV = waitingUAV;
    }

    public void incrementWaitingUAV() {
        this.waitingUAV++;
        calcLoadRate();
    }

    public void decrementWaitingUAV() {
        if (this.waitingUAV > 0) {
            this.waitingUAV--;
        }
        calcLoadRate();
    }

    // Phase 7-4: 飛行中UAV増減メソッド
    public void incrementFlyingUAV() {
        this.flyingUAV++;
        calcLoadRate();
    }

    public void decrementFlyingUAV() {
        if (this.flyingUAV > 0) {
            this.flyingUAV--;
        }
        calcLoadRate();
    }

    // Phase 7-4: 負荷率を計算する（飛行中+待機中）/容量 × 100
    public void calcLoadRate() {
        if (initCapacity > 0) {
            loadRate = (flyingUAV + waitingUAV) / initCapacity * 100.0;
        } else {
            loadRate = 0.0;
        }
    }

    public double getLoadRate() {
        return loadRate;
    }

    // Phase 7-4: リンク状態をリセット
    public void resetStatus() {
        this.flyingUAV = 0;
        this.waitingUAV = 0;
        this.loadRate = 0.0;
        this.congestionRate = 0.0;
    }
}

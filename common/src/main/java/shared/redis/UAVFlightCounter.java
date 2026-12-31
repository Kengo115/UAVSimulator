package shared.redis;

import org.redisson.api.RAtomicLong;

/**
 * Redis 上で飛行中 UAV 総数を管理するカウンター。
 *
 * ドレインフェーズで「全 UAV が完了したか」を判定するために使用する。
 * Redis 未接続時はすべての操作が no-op / 0 返しになる。
 */
public class UAVFlightCounter {

    private static final String KEY = "uav:active_count";

    private static RAtomicLong getAtomicLong() {
        RedisConnectionManager cm = RedisConnectionManager.getInstance();
        if (!cm.isConnected()) return null;
        try {
            return cm.getClient().getAtomicLong(KEY);
        } catch (Exception e) {
            return null;
        }
    }

    /** UAV がキューに投入されたときにインクリメント */
    public static void increment() {
        RAtomicLong al = getAtomicLong();
        if (al != null) {
            try { al.incrementAndGet(); } catch (Exception ignored) {}
        }
    }

    /** UAV の飛行が完了したときにデクリメント */
    public static void decrement() {
        RAtomicLong al = getAtomicLong();
        if (al != null) {
            try { al.decrementAndGet(); } catch (Exception ignored) {}
        }
    }

    /** 現在の飛行中 UAV 数を返す（Redis 未接続時は 0） */
    public static long get() {
        RAtomicLong al = getAtomicLong();
        if (al == null) return 0;
        try { return al.get(); } catch (Exception ignored) { return 0; }
    }

    /** シミュレーション開始前にカウンターをリセットする */
    public static void reset() {
        RAtomicLong al = getAtomicLong();
        if (al != null) {
            try { al.set(0); } catch (Exception ignored) {}
        }
    }
}

package shared.redis;

import org.redisson.api.RAtomicLong;

/**
 * Redis 上で完了済み UAV 総数を管理する共有カウンター。
 *
 * 複数ワーカーコンテナから安全にインクリメントできる。
 * FlightScheduler.onFlightCompleted() からインクリメントされ、
 * operator が完了数を取得する際に参照する。
 */
public class UAVCompletedCounter {

    private static final String KEY = "uav:completed_count";

    private static RAtomicLong getAtomicLong() {
        RedisConnectionManager cm = RedisConnectionManager.getInstance();
        if (!cm.isConnected()) return null;
        try {
            return cm.getClient().getAtomicLong(KEY);
        } catch (Exception e) {
            return null;
        }
    }

    /** UAV の飛行が完了したときにインクリメント */
    public static void increment() {
        RAtomicLong al = getAtomicLong();
        if (al != null) {
            try { al.incrementAndGet(); } catch (Exception ignored) {}
        }
    }

    /** 完了済み UAV 数を返す（Redis 未接続時は 0） */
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

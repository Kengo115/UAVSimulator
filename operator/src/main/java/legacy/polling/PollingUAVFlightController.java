package legacy.polling;

import operator.uav.FlightDataRecorder;
import shared.client.ClientController;
import shared.item.BeaconCluster;
import shared.item.Link;
import shared.item.Uav;
import shared.util.LinkStatusRecorder;
import shared.util.LogManager;

import java.util.Queue;

/**
 * Option A (ポーリング方式) UAV 飛行制御クラス
 *
 * 2秒ごとに呼び出され、全 UAV の位置を一括更新する。
 * 容量管理は UAV 1機処理ごとに即時更新する（per-UAV トランザクション方式）。
 */
public class PollingUAVFlightController {

    /**
     * 全 UAV の移動を一括処理する。
     * PollingUAVFlyScheduler から tick ごとに呼び出す。
     *
     * @param compressionFactor 時間圧縮倍率。getFlightTime() は wall-clock ベースのため、
     *                          flightDistance = flightTime × compressionFactor × speed で補正する。
     */
    public static void flyUAV(
            ClientController clientController,
            Queue<Uav> flyingUavQueue,
            Queue<Uav> uavQueue,
            Link[][] link,
            BeaconCluster beaconCluster,
            int node,
            double compressionFactor) {

        // 飛行中 UAV を処理
        int queueSize = flyingUavQueue.size();
        for (int i = 0; i < queueSize; i++) {
            Uav uav = flyingUavQueue.poll();
            if (uav == null) continue;

            // ミリ秒精度の飛行時間を使用（高CF環境での秒単位切り捨て誤差を防ぐ）
            // baseFlightDistance: 待機→再開時にタイマーがリセットされるため、
            //   再開前に通過済みの距離をオフセットとして加算する。
            // + 1ms 分の距離 epsilon を加算:
            //   scheduleAtFixedRate は遅延時に次tickを即座に発火するため
            //   processWaitingUAVs 後の elapsed が 0ms になり得る。
            //   totalElapsedTime の 1ms 切り捨てで distance_to_node より
            //   flightDistance が小さくなるのを防ぐ。
            double flightDistance = uav.getBaseFlightDistance()
                    + (uav.getFlightTimeMs() / 1000.0) * compressionFactor * uav.getSpeed()
                    + compressionFactor * uav.getSpeed() * 0.001;
            int[] path = uav.getPath();

            // 総経路距離を計算
            double totalPathDistance = 0.0;
            for (int k = 0; k < path.length - 1; k++) {
                totalPathDistance += link[path[k]][path[k + 1]].getDistance();
            }

            if (flightDistance >= totalPathDistance) {
                // 目的地到着: 最終リンクを即時解放
                if (uav.isFlying()) {
                    uav.cancelTimer(link, totalPathDistance);
                }
                if (uav.getFlyingLink() != null) {
                    // flyingLink を path 上で探して解放する。
                    // 到着時に複数リンクをスキップしている場合でも正しいリンクを解放する。
                    Link fl = uav.getFlyingLink();
                    for (int p = 0; p < path.length - 1; p++) {
                        if (link[path[p]][path[p + 1]] == fl) {
                            link[path[p]][path[p + 1]].incrementCapacity();
                            link[path[p + 1]][path[p]].incrementCapacity();
                            LinkStatusRecorder.getInstance().onLinkExit(path[p], path[p + 1]);
                            break;
                        }
                    }
                }
                clientController.getClient(uav.getClientId() - 1)
                        .incrementFinishFlyingCounter();
                FlightDataRecorder.saveFlightData(clientController, uav, totalPathDistance, compressionFactor);

                System.out.println("[PollingMode] UAV" + uav.getId()
                        + " 到着完了 (飛行時間: "
                        + uav.getFlightTime() + "s)");
            } else {
                processUavMovement(uav, flightDistance, path,
                        flyingUavQueue, uavQueue, link, beaconCluster);
            }
        }

        // 待機 UAV を再チェック（flyingUAV 処理後に容量が回復している可能性あり）
        processWaitingUAVs(uavQueue, flyingUavQueue, link, beaconCluster);

        LogManager.getInstance().log("[PollingCapacityManager] 容量更新完了 (node=" + node + ")");
    }

    /**
     * UAV の現在位置を特定し、次のリンクへの移行または中継ノード待機を処理する。
     * リンク進入・退出時に容量を即時更新する。
     */
    private static void processUavMovement(
            Uav uav,
            double flightDistance,
            int[] path,
            Queue<Uav> flyingUavQueue,
            Queue<Uav> uavQueue,
            Link[][] link,
            BeaconCluster beaconCluster) {

        double traveledDistance = 0.0;
        for (int k = 0; k < path.length - 1; k++) {
            int startNode = path[k];
            int endNode   = path[k + 1];
            double linkLength = link[startNode][endNode].getDistance();

            if (traveledDistance + linkLength >= flightDistance) {
                // UAV はこのリンク上にいる
                if (link[startNode][endNode] != uav.getFlyingLink()) {
                    // 前リンクを即時解放。
                    // path[k-1]→path[k] ではなく flyingLink を直接探して解放する。
                    // 高速 UAV が複数リンクを 1 tick でスキップした場合でも
                    // 正しいリンクの容量を回復できる。
                    if (uav.getFlyingLink() != null) {
                        Link fl = uav.getFlyingLink();
                        for (int p = 0; p < path.length - 1; p++) {
                            if (link[path[p]][path[p + 1]] == fl) {
                                link[path[p]][path[p + 1]].incrementCapacity();
                                link[path[p + 1]][path[p]].incrementCapacity();
                                LinkStatusRecorder.getInstance().onLinkExit(path[p], path[p + 1]);
                                break;
                            }
                        }
                    }

                    if (Link.tryDecrementBidirectional(link[startNode][endNode], link[endNode][startNode])) {
                        // リンク移行可能: 新リンクを即時確保
                        uav.setFlyingLink(link[startNode][endNode]);
                        LinkStatusRecorder.getInstance().onLinkEnter(startNode, endNode);
                        LogManager.getInstance().log(
                                "[PollingMode] UAV" + uav.getId()
                                + " " + startNode + "→" + endNode + " へ移動");
                        flyingUavQueue.add(uav);
                    } else {
                        // 容量不足 → 中継ノードで待機（確保せず）
                        if (uav.isFlying()) uav.stopTimer();
                        if (!uav.isWaiting()) uav.startWaitingTimer();
                        uav.setStayedBeaconId(startNode);
                        beaconCluster.getBeacon(startNode).addUav(uav);
                        beaconCluster.getBeacon(startNode).incrementWaitingUavCount();
                        LinkStatusRecorder.getInstance().onWaitingStart(startNode, endNode);
                        uavQueue.add(uav);

                        System.out.println("[PollingMode] UAV" + uav.getId()
                                + " ノード" + startNode + " で待機（容量不足）");
                    }
                } else {
                    // 同一リンク継続（容量変化なし）
                    flyingUavQueue.add(uav);
                }
                return;
            }
            traveledDistance += linkLength;
        }
    }

    /**
     * 待機 UAV を確認し、容量が回復していれば flyingUavQueue へ移動する。
     * 容量確保も即時実行する。
     */
    private static void processWaitingUAVs(
            Queue<Uav> uavQueue,
            Queue<Uav> flyingUavQueue,
            Link[][] link,
            BeaconCluster beaconCluster) {

        int waitQueueSize = uavQueue.size();
        for (int i = 0; i < waitQueueSize; i++) {
            Uav uav = uavQueue.poll();
            if (uav == null) continue;

            int[] path = uav.getPath();
            int startNode = uav.getStayedBeaconId();

            // path 上で startNode の次のノードを探す
            int nextNode = -1;
            for (int k = 0; k < path.length - 1; k++) {
                if (path[k] == startNode) {
                    nextNode = path[k + 1];
                    break;
                }
            }

            if (nextNode < 0) {
                LogManager.getInstance().log(
                        "[PollingMode] 警告: UAV" + uav.getId()
                        + " の stayed beacon が path 上に存在しない");
                continue;
            }

            if (Link.tryDecrementBidirectional(link[startNode][nextNode], link[nextNode][startNode])) {
                // 容量回復 → リンクを即時確保して飛行再開
                if (uav.isWaiting()) uav.stopWaitingTimer();
                LinkStatusRecorder.getInstance().onWaitingEnd(startNode, nextNode);
                // タイマーリセット前に「再開ノードまでの累積距離」を保存する。
                // startTimer() でタイマーが 0 にリセットされるため、そのままでは
                // flightDistance が path の先頭からの計算になってしまうのを防ぐ。
                double base = 0.0;
                for (int k = 0; k < path.length - 1; k++) {
                    if (path[k] == startNode) break;
                    base += link[path[k]][path[k + 1]].getDistance();
                }
                uav.setBaseFlightDistance(base);
                uav.startTimer();
                uav.setFlyingLink(link[startNode][nextNode]);
                LinkStatusRecorder.getInstance().onLinkEnter(startNode, nextNode);
                beaconCluster.getBeacon(startNode).removeUav(uav);
                beaconCluster.getBeacon(startNode).decrementWaitingUavCount();
                flyingUavQueue.add(uav);

                LogManager.getInstance().log(
                        "[PollingMode] UAV" + uav.getId()
                        + " 待機解除 (" + startNode + "→" + nextNode + ")");
            } else {
                // まだ容量不足 → 継続待機
                uavQueue.add(uav);
            }
        }
    }
}

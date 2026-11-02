package operator;

import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.MessageListener;
import org.redisson.client.codec.StringCodec;
import shared.redis.RedisConnectionManager;
import shared.util.LinkStatusRecorder;
import shared.util.LogManager;

/**
 * Redis Pub/Subからリンク状態イベントを受信し、LinkStatusRecorderに委譲するクラス。
 * operator側でのみ起動し、network-manager（worker）からのENTER/EXIT/WAIT_START/WAIT_END
 * イベントを処理する。
 *
 * メッセージ形式: "EVENT_TYPE:fromNode:toNode"
 */
public class LinkStatusEventSubscriber {

    private RTopic topic;
    private int listenerId = -1;

    public LinkStatusEventSubscriber() {
        try {
            RedissonClient client = RedisConnectionManager.getInstance().getClient();
            this.topic = client.getTopic("link:status:events", StringCodec.INSTANCE);
        } catch (Exception e) {
            LogManager.getInstance().error("LinkStatusEventSubscriber: 初期化失敗", e);
        }
    }

    /**
     * イベント購読を開始する
     */
    public void startListening() {
        if (topic == null) {
            LogManager.getInstance().error("LinkStatusEventSubscriber: トピックが初期化されていません");
            return;
        }

        listenerId = topic.addListener(String.class, new MessageListener<String>() {
            @Override
            public void onMessage(CharSequence channel, String message) {
                handleEvent(message);
            }
        });

        LogManager.getInstance().log("LinkStatusEventSubscriber: 購読開始 (listenerId=" + listenerId + ")");
    }

    /**
     * イベント購読を停止する
     */
    public void stopListening() {
        if (topic != null && listenerId >= 0) {
            topic.removeListener(listenerId);
            LogManager.getInstance().log("LinkStatusEventSubscriber: 購読停止");
        }
    }

    /**
     * イベントメッセージを処理する
     * @param message "EVENT_TYPE:fromNode:toNode"
     */
    private void handleEvent(String message) {
        try {
            String[] parts = message.split(":");
            if (parts.length != 3) {
                LogManager.getInstance().error("LinkStatusEventSubscriber: 不正なメッセージ形式: " + message);
                return;
            }

            String eventType = parts[0];
            int fromNode = Integer.parseInt(parts[1]);
            int toNode = Integer.parseInt(parts[2]);

            LinkStatusRecorder recorder = LinkStatusRecorder.getInstance();
            switch (eventType) {
                case "ENTER":
                    recorder.onLinkEnter(fromNode, toNode);
                    break;
                case "EXIT":
                    recorder.onLinkExit(fromNode, toNode);
                    break;
                case "WAIT_START":
                    recorder.onWaitingStart(fromNode, toNode);
                    break;
                case "WAIT_END":
                    recorder.onWaitingEnd(fromNode, toNode);
                    break;
                default:
                    LogManager.getInstance().error("LinkStatusEventSubscriber: 不明なイベント種別: " + eventType);
            }
        } catch (Exception e) {
            LogManager.getInstance().error("LinkStatusEventSubscriber: イベント処理エラー: " + message, e);
        }
    }
}

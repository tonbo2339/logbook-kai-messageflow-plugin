package logbook.messageflow.queue;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 受け取ったメッセージを、consumer が処理するまでためておくキュー。件数と文字数の両方に上限がある。
 * 上限を超える分は受け取らない (offer が false)。1 つの接続が送り続けても、航海日誌改のメモリーを使い切らせない。
 * (セキュリティ監査 2026-12-13: 元は上限なしの LinkedBlockingQueue だった)
 */
public final class PayloadQueue {

    private final LinkedBlockingQueue<String> queue;
    private final long maxChars;
    private final AtomicLong chars = new AtomicLong();

    public PayloadQueue(int maxItems, long maxChars) {
        this.queue = new LinkedBlockingQueue<>(maxItems);
        this.maxChars = maxChars;
    }

    /** ためる。件数か文字数の上限を超えるときは、ためずに false */
    public boolean offer(String payload) {
        long len = payload.length();
        long after = this.chars.addAndGet(len);
        if (after > this.maxChars || !this.queue.offer(payload)) {
            this.chars.addAndGet(-len);
            return false;
        }
        return true;
    }

    /** 1 件取り出す。空なら timeout まで待ち、それでも無ければ null */
    public String poll(long timeout, TimeUnit unit) throws InterruptedException {
        String payload = this.queue.poll(timeout, unit);
        if (payload != null) {
            this.chars.addAndGet(-payload.length());
        }
        return payload;
    }

    public boolean isEmpty() {
        return this.queue.isEmpty();
    }

    public int size() {
        return this.queue.size();
    }
}

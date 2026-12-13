package logbook.messageflow.queue;

public class QueueHolder {
    private static final QueueHolder INSTANCE = new QueueHolder();

    // 受け取ったメッセージをためておく上限 (件数・文字数)。上限を超える分は受け取らない (PayloadQueue)。
    // ふだんは consumer がすぐ取り出すので、たまるのは数件。航海日誌改が止まっている間にたまる分と、
    // 1 つの接続が送り続ける分で、メモリーを使い切らせないための値 (画像は Base64 なので、1 文字 = 1 バイト程度)
    private static final int MAX_ITEMS = 2000;
    private static final long MAX_API_CHARS = 64L * 1024 * 1024;
    private static final long MAX_IMAGE_CHARS = 128L * 1024 * 1024;
    private static final long MAX_IMAGE_JSON_CHARS = 64L * 1024 * 1024;

    private final PayloadQueue apiQueue = new PayloadQueue(MAX_ITEMS, MAX_API_CHARS);
    private final PayloadQueue imageQueue = new PayloadQueue(MAX_ITEMS, MAX_IMAGE_CHARS);
    private final PayloadQueue imageJsonQueue = new PayloadQueue(MAX_ITEMS, MAX_IMAGE_JSON_CHARS);

    private volatile boolean isShuttingDown = false;

    private QueueHolder() {
    }

    public static QueueHolder getInstance() {
        return INSTANCE;
    }

    public PayloadQueue getAPIQueue() {
        return this.apiQueue;
    }

    public PayloadQueue getImageQueue() {
        return this.imageQueue;
    }

    public PayloadQueue getImageJsonQueue() {
        return this.imageJsonQueue;
    }

    public boolean isShuttingDown() {
        return this.isShuttingDown;
    }

    public void setShuttingDown(boolean shuttingDown) {
        this.isShuttingDown = shuttingDown;
    }
}

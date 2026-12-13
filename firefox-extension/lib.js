// 背景 (background.js) から使う、画面にも Chrome にも依存しない部分。Node でテストできる。

/** messageflow へ送る 1 件ぶんの JSON (元の拡張機能の createSendData と同じ形)。 */
export function buildPayload(kind, message) {
  const queryParams = {};
  new URLSearchParams(message.queryString || '').forEach((value, key) => {
    queryParams[key] = value;
  });
  return JSON.stringify({
    method: message.method || 'GET',
    encoding: kind === 'image' ? 'base64' : '',
    uri: message.uri || '',
    queryString: message.queryString || '',
    queryParams,
    postData: message.postData || '',
    responseBody: message.responseBody || '',
  });
}

/** 通信の種類 → messageflow の受け口 (パス)。 */
export const CHANNEL_PATH = {
  api: '/api',
  image: '/image',
  json: '/imageJson',
};

/**
 * messageflow (Spring の SockJS) の受け口へつなぐ、WebSocket の窓口。
 * SockJS の WebSocket の形 (/{パス}/{3 桁}/{セッション}/websocket。送るときは JSON の配列に包む) を、
 * SockJS のライブラリなしで話す。つながるまでの分は、順番にためておく。
 */
export class SockJsChannel {
  constructor(path, options = {}) {
    this.path = path;
    this.host = options.host || '127.0.0.1'; // localhost ではなく番号で (::1 を別のプロセスが先に使っていても、そちらへ送らない)
    this.port = options.port || 8890;
    this.WebSocketImpl = options.WebSocketImpl || WebSocket;
    this.onState = options.onState || (() => {});
    this.maxQueue = options.maxQueue || 500;
    // 件数だけでなく、大きさにも上限をつける (画像は 1 件が数 MB。つながらないまま、数百件ためると、メモリを食う)
    this.maxBytes = options.maxBytes || 64 * 1024 * 1024;
    this.minDelay = options.minDelay || 3000;
    this.maxDelay = options.maxDelay || 60000;
    this.delay = this.minDelay;
    this.queue = [];
    this.queueBytes = 0;
    this.ws = null;
    this.state = 'closed'; // closed | connecting | open
    this.timer = null;
  }

  send(text) {
    this.queue.push(text);
    this.queueBytes += text.length;
    // 古いものから捨てる (つながらないまま溜め込まない)。最新の 1 件は、大きくても残す
    while (this.queue.length > 1 && (this.queue.length > this.maxQueue || this.queueBytes > this.maxBytes)) {
      this.queueBytes -= this.queue.shift().length;
    }
    this.#flush();
    this.#ensure();
  }

  /** つなぎにいく (送るものが無くても、つながっているか分かるように)。 */
  start() {
    this.#ensure();
  }

  close() {
    clearTimeout(this.timer);
    this.timer = null;
    if (this.ws) {
      const ws = this.ws;
      this.ws = null;
      ws.onclose = null;
      ws.onmessage = null;
      ws.onerror = () => {}; // 接続中に閉じると、あとからエラーが届く
      ws.close();
    }
    this.#setState('closed');
  }

  #setState(state) {
    if (this.state !== state) {
      this.state = state;
      this.onState(state, this.path);
    }
  }

  #ensure() {
    if (this.state !== 'closed' || this.timer) {
      return;
    }
    this.#connect();
  }

  #connect() {
    this.timer = null;
    const server = String(Math.floor(Math.random() * 1000)).padStart(3, '0');
    const session = Math.random().toString(36).slice(2, 10);
    let ws;
    try {
      ws = new this.WebSocketImpl(`ws://${this.host}:${this.port}${this.path}/${server}/${session}/websocket`);
    } catch (e) {
      this.#scheduleReconnect();
      return;
    }
    this.ws = ws;
    this.#setState('connecting');
    ws.onmessage = (event) => {
      const data = String(event.data);
      if (data === 'o') {
        this.delay = this.minDelay;
        this.#setState('open');
        this.#flush();
      } else if (data.startsWith('c')) {
        ws.close();
      }
      // 'h' (心拍) と 'a["ok"]' (受け取りの返事) は読み捨てる
    };
    const lost = () => {
      if (this.ws !== ws) {
        return;
      }
      this.ws = null;
      this.#setState('closed');
      this.#scheduleReconnect();
    };
    ws.onclose = lost;
    ws.onerror = lost;
  }

  #scheduleReconnect() {
    clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.timer = null;
      this.#connect();
    }, this.delay);
    this.delay = Math.min(this.delay * 2, this.maxDelay);
  }

  #flush() {
    while (this.state === 'open' && this.queue.length > 0) {
      const text = this.queue[0];
      try {
        this.ws.send(JSON.stringify([text]));
        this.queue.shift();
        this.queueBytes -= text.length;
      } catch (e) {
        return; // 閉じかけ。onclose で再接続して、残りを送る
      }
    }
  }
}

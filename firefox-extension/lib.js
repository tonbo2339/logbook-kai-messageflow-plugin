// 背景 (background.js) と設定画面 (options.js) から使う、画面にも Chrome にも依存しない部分。Node でテストできる。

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

// ---- ペアリング (プロトコルのバージョン 1) ----
// 航海日誌改の messageflow プラグインが作ったキー (32 バイト・base64url の 43 文字) を、設定画面で入力してもらう。
// つないだら、お互いにキーを知っていることを HMAC-SHA256 で確認してから送る (キーそのものは送らない)。
// 証明には、つないだポートと受け口 (/api など) も入れる: "mf1|server|<port>|<path>|<送り手の nonce>|<プラグインの nonce>"、
// "mf1|client|<port>|<path>|<プラグインの nonce>|<送り手の nonce>" (別のポートのプロセスが中継しても通らない)。
// プラグインがキーを知っていると分かるまで、ためた通信 (api_token を含む) は送らない。
// (セキュリティ監査 2026-12-13: 'o' を返しただけの、ポートを先に使った別のプロセスへ送っていた)
export const PAIRING_VERSION = 1;
const KEY_TEXT = /^[A-Za-z0-9_-]{43}$/;
const NONCE_BYTES = 16;

/** 貼り付けたキーから、空白と改行を取り除く。 */
export function normalizeKey(text) {
  return String(text ?? '').replace(/\s+/g, '');
}

/** バイト列を base64url (パディングなし) にする。 */
export function base64UrlEncode(bytes) {
  let binary = '';
  for (const b of bytes) {
    binary += String.fromCharCode(b);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** base64url (パディングなし) をバイト列にする。形が違えば null。 */
export function base64UrlDecode(text) {
  if (typeof text !== 'string' || !/^[A-Za-z0-9_-]*$/.test(text) || text.length % 4 === 1) {
    return null;
  }
  try {
    const binary = atob(text.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (text.length % 4)) % 4));
    return Uint8Array.from(binary, (c) => c.charCodeAt(0));
  } catch (e) {
    return null;
  }
}

/** キーの文字列 (前後の空白は取り除く) を 32 バイトにする。形が違えば null。 */
export function decodeKey(text) {
  const key = normalizeKey(text);
  if (!KEY_TEXT.test(key)) {
    return null;
  }
  const bytes = base64UrlDecode(key);
  return bytes && bytes.length === 32 ? bytes : null;
}

/** HMAC-SHA256 (WebCrypto)。 */
export async function hmacSha256(cryptoImpl, keyBytes, message) {
  const key = await cryptoImpl.subtle.importKey('raw', keyBytes, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  return new Uint8Array(await cryptoImpl.subtle.sign('HMAC', key, new TextEncoder().encode(message)));
}

/** 2 つのバイト列が同じか。かかる時間が、中身によらない比べ方 (長さは秘密ではない)。 */
export function constantTimeEqual(a, b) {
  if (!a || !b || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a[i] ^ b[i];
  }
  return diff === 0;
}

/**
 * messageflow (Spring の SockJS) の受け口へつなぐ、WebSocket の窓口。
 * SockJS の WebSocket の形 (/{パス}/{3 桁}/{セッション}/websocket。送るときは JSON の配列に包む) を、
 * SockJS のライブラリなしで話す。つながるまでの分は、順番にためておく。
 * つないだら、まずペアリングの確認をして、プラグインがキーを知っていると分かってから送る。
 *
 * authError: null (問題なし) | 'nokey' (キーが未設定・形が違う。つなぎにいかない) | 'mismatch' (相手がキーを証明できなかった)
 */
export class SockJsChannel {
  constructor(path, options = {}) {
    this.path = path;
    this.host = options.host || '127.0.0.1'; // localhost ではなく番号で (::1 を別のプロセスが先に使っていても、そちらへ送らない)
    this.port = options.port || 8890;
    this.key = options.key || ''; // ペアリングキー (base64url の 43 文字)
    this.crypto = options.crypto || globalThis.crypto;
    this.handshakeTimeout = options.handshakeTimeout || 10000;
    this.authError = null;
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
    this.state = 'closed'; // closed | connecting (つないで、ペアリングの確認をしている間) | open (確認が済んだ)
    this.timer = null;
    this.handshakeTimer = null;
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

  /** 閉じて、止める (ポートやキーを変えたとき・一時停止のとき)。キーの問題 (authError) も、いったん消す。 */
  close() {
    clearTimeout(this.timer);
    this.timer = null;
    clearTimeout(this.handshakeTimer);
    this.handshakeTimer = null;
    if (this.ws) {
      const ws = this.ws;
      this.ws = null;
      ws.onclose = null;
      ws.onmessage = null;
      ws.onerror = () => {}; // 接続中に閉じると、あとからエラーが届く
      ws.close();
    }
    this.authError = null;
    this.#setState('closed');
  }

  #setState(state) {
    if (this.state !== state) {
      this.state = state;
      this.onState(state, this.path);
    }
  }

  #setAuthError(error) {
    if (this.authError !== error) {
      this.authError = error;
      this.onState(this.state, this.path);
    }
  }

  #ensure() {
    if (this.state !== 'closed' || this.timer) {
      return;
    }
    if (!decodeKey(this.key)) {
      this.#setAuthError('nokey'); // キーが無ければ、つなぎにいかない (ためるだけ)
      return;
    }
    this.#connect();
  }

  #connect() {
    this.timer = null;
    const server = String(Math.floor(Math.random() * 1000)).padStart(3, '0');
    const session = Math.random().toString(36).slice(2, 10);
    // 証明には、つないだポートと受け口を入れる (別のポートのプロセスが、本物のプラグインの証明を中継しても通らない)
    const endpoint = { port: this.port, path: this.path };
    let ws;
    try {
      ws = new this.WebSocketImpl(`ws://${this.host}:${endpoint.port}${endpoint.path}/${server}/${session}/websocket`);
    } catch (e) {
      this.#scheduleReconnect();
      return;
    }
    this.ws = ws;
    this.#setState('connecting');
    // 'o' → hello を送る → 相手の hello (証明つき) を確認する → auth を送って、送り始める
    // ここまでが handshakeTimeout のうちに済まなければ (相手が答えない)、切って、つなぎ直す
    clearTimeout(this.handshakeTimer);
    this.handshakeTimer = setTimeout(() => {
      if (this.ws === ws && this.state !== 'open') {
        ws.close();
      }
    }, this.handshakeTimeout);
    let phase = 'open';
    let clientNonce = '';
    ws.onmessage = (event) => {
      if (this.ws !== ws) {
        return;
      }
      const data = String(event.data);
      if (data.startsWith('c')) {
        ws.close();
      } else if (phase === 'open' && data === 'o') {
        phase = 'hello';
        clientNonce = base64UrlEncode(this.crypto.getRandomValues(new Uint8Array(NONCE_BYTES)));
        this.#sendFrame(ws, { type: 'mf-hello', v: PAIRING_VERSION, nonce: clientNonce });
      } else if (phase === 'hello' && data !== 'h') {
        phase = 'verify';
        this.#verifyServer(ws, data, clientNonce, endpoint);
      }
      // 確認のあとの 'h' (心拍) と 'a["ok"]' (受け取りの返事) は読み捨てる
    };
    const lost = () => {
      if (this.ws !== ws) {
        return;
      }
      clearTimeout(this.handshakeTimer);
      this.handshakeTimer = null;
      this.ws = null;
      // 相手の返事 (証明) を見る前に切れた (つながらない・"o" が来ない・答えない) なら、キーの不一致の知らせは消す
      // (前に不一致だった相手が、今は動いていないだけのとき、KEY のままにしない)
      if (phase === 'open' || phase === 'hello') {
        this.authError = null;
      }
      this.#setState('closed');
      this.#scheduleReconnect();
    };
    ws.onclose = lost;
    ws.onerror = lost;
  }

  /** SockJS のメッセージとして 1 つ送る (JSON の配列に包む)。 */
  #sendFrame(ws, message) {
    try {
      ws.send(JSON.stringify([JSON.stringify(message)]));
    } catch (e) {
      // 閉じかけ。onclose で、つなぎ直す
    }
  }

  /**
   * 相手の hello を確認する。キーを知っていると証明できたら auth を送って、ためた分を送り始める。
   * 証明できなければ、何も送らずに閉じる (ためた分は残し、ふだんの間隔で、つなぎ直す)。
   */
  async #verifyServer(ws, data, clientNonce, endpoint) {
    const bound = `${endpoint.port}|${endpoint.path}`;
    const keyBytes = decodeKey(this.key);
    let reply = null;
    try {
      const messages = data.startsWith('a') ? JSON.parse(data.slice(1)) : null;
      reply = Array.isArray(messages) && typeof messages[0] === 'string' ? JSON.parse(messages[0]) : null;
    } catch (e) {
      reply = null;
    }
    try {
      const serverNonce = reply && typeof reply.nonce === 'string' ? reply.nonce : '';
      let ok = false;
      if (keyBytes && reply && reply.type === 'mf-hello' && reply.v === PAIRING_VERSION
          && base64UrlDecode(serverNonce)?.length === NONCE_BYTES && typeof reply.proof === 'string') {
        const expected = await hmacSha256(this.crypto, keyBytes, `mf1|server|${bound}|${clientNonce}|${serverNonce}`);
        ok = constantTimeEqual(expected, base64UrlDecode(reply.proof));
      }
      if (this.ws !== ws) {
        return; // 確認している間に、閉じた・つなぎ直した
      }
      if (!ok) {
        this.#setAuthError('mismatch');
        ws.close();
        return;
      }
      const proof = base64UrlEncode(await hmacSha256(this.crypto, keyBytes, `mf1|client|${bound}|${serverNonce}|${clientNonce}`));
      if (this.ws !== ws) {
        return;
      }
      this.#sendFrame(ws, { type: 'mf-auth', proof });
      clearTimeout(this.handshakeTimer);
      this.handshakeTimer = null;
      this.delay = this.minDelay;
      this.#setAuthError(null);
      this.#setState('open');
      this.#flush();
    } catch (e) {
      if (this.ws === ws) {
        ws.close(); // WebCrypto が使えないなど。送らずに、つなぎ直す
      }
    }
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

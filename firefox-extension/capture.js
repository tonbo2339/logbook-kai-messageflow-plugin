// Firefox 版の、ブラウザに依存しない部分 (Node でテストできる)。

/** 画像・json の対象。航海日誌改の ImageListener が受け取る場所だけ。 */
export const RESOURCE = /\/kcs2\/(resources\/(ship|map|gauge)|img\/(common|duty|sally))\//;

/** URL の種類: 'api' | 'image' | 'json' | null (対象外)。 */
export function classify(url) {
  let u;
  try {
    u = new URL(url);
  } catch (e) {
    return null;
  }
  if (u.pathname.includes('/kcsapi/')) {
    return 'api';
  }
  if (RESOURCE.test(u.pathname)) {
    return u.pathname.endsWith('.json') ? 'json' : 'image';
  }
  return null;
}

/**
 * 通信を始めたのが艦これのゲームのページ (*.kancolle-server.com のフレーム) か。
 * ほかのサイトのページが艦これのサーバーへ送った通信 (送る内容をそのページが決められる) は、航海日誌改へ送らない。
 * Chrome 版は、hook.js が *.kancolle-server.com のフレームでだけ動くので、同じ範囲になる。(セキュリティ監査 2026-12-13)
 * details = webRequest の details (documentUrl = 読み込むフレームの URL、originUrl = 通信を始めた資源の URL)
 */
export function fromGamePage(details) {
  const page = details.documentUrl || details.originUrl;
  if (!page) {
    return false;
  }
  try {
    const host = new URL(page).hostname;
    return host.endsWith('.kancolle-server.com');
  } catch (e) {
    return false;
  }
}

/** webRequest の requestBody → 送信内容の文字列 (POST の本文)。 */
export function requestBodyToString(requestBody) {
  if (!requestBody) {
    return '';
  }
  if (requestBody.raw && requestBody.raw.length > 0) {
    const decoder = new TextDecoder();
    return requestBody.raw.map((part) => (part.bytes ? decoder.decode(part.bytes, { stream: true }) : '')).join('');
  }
  if (requestBody.formData) {
    const params = new URLSearchParams();
    for (const [key, values] of Object.entries(requestBody.formData)) {
      for (const value of values) {
        params.append(key, value);
      }
    }
    return params.toString();
  }
  return '';
}

/** Uint8Array の断片 → 1 つにつないだ Uint8Array。 */
export function concat(chunks) {
  let total = 0;
  for (const c of chunks) {
    total += c.byteLength;
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    out.set(c, offset);
    offset += c.byteLength;
  }
  return out;
}

export function toBase64(bytes) {
  // 新しい Firefox (133 以降) には、組み込みの速い変換がある
  if (typeof bytes.toBase64 === 'function') {
    return bytes.toBase64();
  }
  let binary = '';
  const STEP = 0x8000;
  for (let i = 0; i < bytes.length; i += STEP) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + STEP));
  }
  return btoa(binary);
}

/** 取れた応答 → background が channel に流すメッセージ (kind は classify の結果)。 */
export function buildMessage(kind, { method, url, postData, bytes }) {
  const u = new URL(url);
  return {
    kind,
    method,
    uri: u.pathname,
    queryString: u.search,
    postData: kind === 'api' ? postData : '',
    responseBody: kind === 'image' ? toBase64(bytes) : new TextDecoder().decode(bytes),
  };
}

/** 画像・json の同一判定に使う鍵 (パス + クエリ)。 */
export function resourceKey(url) {
  const u = new URL(url);
  return u.pathname + u.search;
}

/**
 * 同じ URL (パス + クエリ) を 1 度だけ送るための、記憶。上限を超えたら、全部忘れる。
 * 画像・json は、キャッシュに入らなかったとき、同じものを何度も読み込むので、そのたびに送らないようにする。
 */
export function createSeen(limit = 50000) {
  const set = new Set();
  return {
    /** 初めて見たら true (覚える)。見たことがあれば false。 */
    add(key) {
      if (set.has(key)) {
        return false;
      }
      if (set.size >= limit) {
        set.clear();
      }
      set.add(key);
      return true;
    },
    /** 取れなかったときに、あとで取り直せるよう、忘れる。 */
    forget(key) {
      set.delete(key);
    },
    get size() {
      return set.size;
    },
  };
}

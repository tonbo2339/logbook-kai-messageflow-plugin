// ゲームのページ (MAIN world) に入れるスクリプト。DevTools なしで、通信の中身を取る。
//  - API (/kcsapi/): XMLHttpRequest と fetch をラップして、応答を読む (ページの動きは変えない)
//  - 画像・json (/kcs2/...): PerformanceObserver で「読み込まれた URL」を知り、同じページから fetch し直す
//    (ブラウザのキャッシュからだけ取る。キャッシュに無ければ諦める。サーバーへは一切通信しない)
// 取った内容は、relay.js (content script) との専用の通り道 (MessageChannel) で渡す。
// window.postMessage で直接渡すと、ゲーム自身の message の受け手にも、毎回大きなデータ (getData は数 MB) が届くため。
// window.postMessage を使うのは、通り道を作るときの小さな合図だけ。
(() => {
  'use strict';
  if (window.__kcCaptureInstalled) {
    return;
  }
  window.__kcCaptureInstalled = true;

  const TAG = '__kc_capture__';

  // ---- relay.js との通り道 ----
  // hook.js と relay.js は、どちらが先に動くか決まっていない。
  //  - hook.js は、動き始めたときに通り道 (port) を 1 つ送る
  //  - relay.js は、動き始めたときに 'hello' を送る。hook.js は、それを受けたら、もう 1 つ送る
  // relay.js が 'ack' を返した通り道を使う。それまでの分は、ためておく。
  let port = null;
  const waiting = [];
  const MAX_WAITING = 300;

  const offerPort = () => {
    const channel = new MessageChannel();
    const mine = channel.port1;
    mine.onmessage = (event) => {
      if (event.data === 'ack') {
        port = mine;
        while (waiting.length > 0) {
          port.postMessage(waiting.shift());
        }
      }
    };
    window.postMessage({ [TAG]: true, type: 'port' }, '*', [channel.port2]);
  };

  window.addEventListener('message', (event) => {
    const data = event.data;
    if (event.source === window && data && data[TAG] === true && data.type === 'hello') {
      offerPort();
    }
  });
  offerPort();

  const post = (kind, data) => {
    try {
      const message = Object.assign({ kind }, data);
      if (port) {
        port.postMessage(message);
      } else {
        waiting.push(message);
        if (waiting.length > MAX_WAITING) {
          waiting.shift();
        }
      }
    } catch (e) {
      // 取れなくてもゲームは止めない
    }
  };

  const absolute = (url) => new URL(String(url), location.href);
  const isApi = (url) => String(url).includes('/kcsapi/');

  const bodyToString = (body) => {
    if (body == null) {
      return '';
    }
    if (typeof body === 'string') {
      return body;
    }
    if (body instanceof URLSearchParams) {
      return body.toString();
    }
    return ''; // FormData / Blob などは艦これでは使わない
  };

  const responseToString = (xhr) => {
    const type = xhr.responseType;
    if (type === '' || type === 'text') {
      return xhr.responseText;
    }
    const r = xhr.response;
    if (typeof r === 'string') {
      return r;
    }
    if (r instanceof ArrayBuffer) {
      return new TextDecoder().decode(r);
    }
    return r == null ? '' : JSON.stringify(r);
  };

  const sendApi = (method, url, postData, responseBody) => {
    const u = absolute(url);
    post('api', {
      method,
      uri: u.pathname,
      queryString: u.search,
      postData,
      responseBody,
    });
  };

  // ---- XMLHttpRequest ----
  const xhrOpen = XMLHttpRequest.prototype.open;
  const xhrSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__kc = { method: String(method).toUpperCase(), url: String(url) };
    return xhrOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function (body) {
    const info = this.__kc;
    if (info && isApi(info.url)) {
      const postData = bodyToString(body);
      this.addEventListener('loadend', () => {
        if (this.status >= 200 && this.status < 300) {
          try {
            sendApi(info.method, info.url, postData, responseToString(this));
          } catch (e) {
            // 読めない応答は送らない
          }
        }
      }, { once: true }); // XHR を使い回しても、前の送信の listener が残って、二重に送らない
    }
    return xhrSend.apply(this, arguments);
  };

  // ---- fetch ----
  const originalFetch = window.fetch.bind(window);
  window.fetch = function (input, init) {
    const promise = originalFetch(input, init);
    try {
      const url = typeof input === 'string' ? input : input && input.url ? input.url : String(input);
      if (isApi(url)) {
        const method = String((init && init.method) || (input && input.method) || 'GET').toUpperCase();
        const postData = bodyToString(init && init.body);
        promise.then((res) => {
          if (res.ok) {
            res.clone().text().then((text) => sendApi(method, url, postData, text)).catch(() => {});
          }
        }).catch(() => {});
      }
    } catch (e) {
      // 取れなくてもゲームは止めない
    }
    return promise;
  };

  // ---- 画像・json ----
  // 航海日誌改の ImageListener が受け取る場所だけ
  const RESOURCE = /\/kcs2\/(resources\/(ship|map|gauge)|img\/(common|duty|sally))\//;
  const seen = new Set();
  const queue = [];
  let running = 0;
  const MAX_PARALLEL = 3;

  const toBase64 = (blob) => new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).replace(/^data:[^,]*,/, ''));
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(blob);
  });

  const transfer = async (url) => {
    const u = absolute(url);
    // only-if-cached: キャッシュに無ければ、サーバーへ取りに行かずに失敗する (同じオリジンのときだけ使える)
    const res = await originalFetch(u.href, { cache: 'only-if-cached', mode: 'same-origin' });
    if (!res.ok) {
      return;
    }
    if (u.pathname.endsWith('.json')) {
      post('json', { method: 'GET', uri: u.pathname, queryString: u.search, postData: '', responseBody: await res.text() });
    } else {
      post('image', { method: 'GET', uri: u.pathname, queryString: u.search, postData: '', responseBody: await toBase64(await res.blob()) });
    }
  };

  const pump = () => {
    while (running < MAX_PARALLEL && queue.length > 0) {
      const url = queue.shift();
      running++;
      transfer(url).catch(() => {}).finally(() => {
        running--;
        pump();
      });
    }
  };

  const onResource = (url) => {
    let u;
    try {
      u = absolute(url);
    } catch (e) {
      return;
    }
    if (u.origin !== location.origin || !RESOURCE.test(u.pathname)) {
      return; // 別のオリジンは CORS で読めない
    }
    const key = u.pathname + u.search;
    if (seen.has(key)) {
      return;
    }
    seen.add(key);
    queue.push(u.href);
    pump();
  };

  try {
    new PerformanceObserver((list) => {
      for (const entry of list.getEntries()) {
        onResource(entry.name);
      }
    }).observe({ type: 'resource', buffered: true });
  } catch (e) {
    // PerformanceObserver が使えなければ、API だけ送る
  }
})();

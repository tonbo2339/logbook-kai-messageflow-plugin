// hook.js (MAIN world) から専用の通り道 (MessageChannel) で届いた通信を、拡張機能の背景 (background.js) へ中継する。
(() => {
  'use strict';
  const TAG = '__kc_capture__';

  const forward = (data) => {
    if (!data || typeof data.kind !== 'string') {
      return;
    }
    try {
      chrome.runtime.sendMessage({
        kind: data.kind,
        method: data.method,
        uri: data.uri,
        queryString: data.queryString,
        postData: data.postData,
        responseBody: data.responseBody,
      }).catch(() => {});
    } catch (e) {
      // 拡張機能が更新された直後など。ページを読み込み直すと直る
    }
  };

  // hook.js が送ってきた通り道を受け取り、'ack' を返す (届いた通り道は、どれも聞く)
  window.addEventListener('message', (event) => {
    const data = event.data;
    if (event.source !== window || !data || data[TAG] !== true || data.type !== 'port' || !event.ports[0]) {
      return;
    }
    const port = event.ports[0];
    port.onmessage = (e) => forward(e.data);
    port.postMessage('ack');
  });

  // hook.js が先に動いていた場合に、通り道をもう一度送ってもらう
  window.postMessage({ [TAG]: true, type: 'hello' }, '*');
})();

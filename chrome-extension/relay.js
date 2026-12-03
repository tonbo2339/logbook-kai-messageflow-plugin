// hook.js (MAIN world) が window.postMessage で渡した通信を、拡張機能の背景 (background.js) へ中継する。
(() => {
  'use strict';
  const TAG = '__kc_capture__';
  window.addEventListener('message', (event) => {
    if (event.source !== window) {
      return;
    }
    const data = event.data;
    if (!data || data[TAG] !== true || typeof data.kind !== 'string') {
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
  });
})();

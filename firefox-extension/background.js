// Firefox 版。webRequest.filterResponseData で、艦これの応答をそのまま (ページには手を入れず) 読み、
// 航海日誌改の messageflow プラグインへ送る。DevTools・証明書は要らない。
import { buildPayload, CHANNEL_PATH, decodeKey, normalizeKey, SockJsChannel } from './lib.js';
import { buildMessage, classify, concat, createSeen, fromGamePage, requestBodyToString, resourceKey } from './capture.js';

// messageflow プラグインの待ち受けポートの既定値 (設定画面で変えられる)
const DEFAULT_PORT = 8890;
// ペアリングキーは、設定画面で入力してもらう (browser.storage.local の pairingKey)。無ければ、つなぎにいかない

// 一時停止中か (ツールバーのアイコンのクリックで切り替える。Firefox を起動し直すと、必ず送信中に戻る)
let paused = false;
let apiState = 'closed';
// 設定を読み終えたか (読み終えるまでは、つなぎにいかない。キーが無いと誤って出さないため)
let loaded = false;

function showState() {
  if (paused) {
    browser.browserAction.setBadgeText({ text: 'II' });
    browser.browserAction.setBadgeBackgroundColor({ color: '#757575' });
    browser.browserAction.setTitle({ title: 'logbook-messageflow-fff: 一時停止中 (クリックで再開)' });
    return;
  }
  const authError = channels.api.authError;
  if (authError) {
    browser.browserAction.setBadgeText({ text: 'KEY' });
    browser.browserAction.setBadgeBackgroundColor({ color: '#c62828' });
    browser.browserAction.setTitle({
      title: authError === 'nokey'
        ? 'logbook-messageflow-fff: ペアリングキーが未設定です (アドオンの「オプション」で入力)'
        : 'logbook-messageflow-fff: ペアリングキーが航海日誌改と一致しません (アドオンの「オプション」で入力し直す)',
    });
    return;
  }
  const open = apiState === 'open';
  browser.browserAction.setBadgeText({ text: open ? 'ON' : 'OFF' });
  browser.browserAction.setBadgeBackgroundColor({ color: open ? '#2e7d32' : '#c62828' });
  browser.browserAction.setTitle({
    title: `logbook-messageflow-fff: ${open ? '送信中' : 'messageflow に未接続'} (クリックで一時停止)`,
  });
}

const channels = {};
for (const [kind, path] of Object.entries(CHANNEL_PATH)) {
  channels[kind] = new SockJsChannel(path, {
    port: DEFAULT_PORT,
    onState: (state) => {
      if (kind === 'api') {
        apiState = state;
        showState();
      }
    },
  });
}

// 一時停止: 艦これの通信を読むのをやめ、messageflow への接続も閉じる (たまっていた分も捨てる)
function pause() {
  paused = true;
  for (const channel of Object.values(channels)) {
    channel.queue = [];
    channel.queueBytes = 0;
    channel.close();
  }
  showState();
}

function resume() {
  paused = false;
  if (loaded) {
    channels.api.start();
  }
  showState();
}

browser.browserAction.onClicked.addListener(() => {
  if (paused) {
    resume();
  } else {
    pause();
  }
});

// ポートの設定 (browser.storage.local の port)。変わったら、つなぎ直す
function applyPort(value) {
  const port = Number(value);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    return;
  }
  if (channels.api.port === port) {
    return;
  }
  for (const channel of Object.values(channels)) {
    channel.port = port;
    channel.queue = [];
    channel.queueBytes = 0;
    channel.close();
  }
  if (!paused && loaded) {
    channels.api.start();
  }
}

// ペアリングキーの設定 (browser.storage.local の pairingKey)。変わったら、つなぎ直す (ためた分は残す。新しいキーで確認してから送る)
function applyKey(value) {
  const key = decodeKey(value) ? normalizeKey(value) : '';
  if (channels.api.key === key) {
    return;
  }
  for (const channel of Object.values(channels)) {
    channel.close();
    channel.key = key;
  }
  startChannels();
  showState();
}

// つなぎにいく: API の受け口と、送り待ちのある受け口 (画像・json は、送るものができたときにつなぐ)
function startChannels() {
  if (paused || !loaded) {
    return;
  }
  for (const channel of Object.values(channels)) {
    if (channel === channels.api || channel.queue.length > 0) {
      channel.start();
    }
  }
}

// 設定を読んでから、つなぎにいく
browser.storage.local.get(['port', 'pairingKey'])
  .then((saved) => {
    applyPort(saved.port);
    applyKey(saved.pairingKey);
  })
  .catch(() => {})
  .finally(() => {
    loaded = true;
    startChannels();
  });
browser.storage.onChanged.addListener((changes, area) => {
  if (area === 'local' && changes.port) {
    applyPort(changes.port.newValue);
  }
  if (area === 'local' && changes.pairingKey) {
    applyKey(changes.pairingKey.newValue);
  }
});

// 割り込む (blocking) のは、送る対象の URL だけにする。艦これのほかの通信 (音・スクリプト・対象外の画像) は、待たせない。
// classify() の対象 (capture.js の RESOURCE と /kcsapi/) と同じ範囲にすること。
const HOST = '*://*.kancolle-server.com';
const FILTER = {
  urls: [
    `${HOST}/kcsapi/*`,
    `${HOST}/kcs2/resources/ship/*`,
    `${HOST}/kcs2/resources/map/*`,
    `${HOST}/kcs2/resources/gauge/*`,
    `${HOST}/kcs2/img/common/*`,
    `${HOST}/kcs2/img/duty/*`,
    `${HOST}/kcs2/img/sally/*`,
  ],
};

// requestId → { method, postData, status }
const pending = new Map();
// 画像・json は、同じ URL を 1 度だけ送る
const seen = createSeen();

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (paused) {
      return {};
    }
    const kind = classify(details.url);
    if (!kind || !fromGamePage(details)) {
      return {};
    }
    // 画像・json は、すでに送ったものなら、読まない (API は、毎回送る)
    const key = kind === 'api' ? null : resourceKey(details.url);
    if (key && !seen.add(key)) {
      return {};
    }
    const entry = {
      method: details.method,
      postData: kind === 'api' ? requestBodyToString(details.requestBody) : '',
      status: 0,
    };
    pending.set(details.requestId, entry);

    let filter;
    try {
      filter = browser.webRequest.filterResponseData(details.requestId);
    } catch (e) {
      // 読めない通信 (すでに終わっている、など) は、あきらめる。ゲームの通信は止めない
      pending.delete(details.requestId);
      if (key) {
        seen.forget(key);
      }
      return {};
    }
    const chunks = [];
    const giveUp = () => {
      pending.delete(details.requestId);
      if (key) {
        seen.forget(key); // 取れなかったので、次に読み込まれたときに、取り直す
      }
    };
    filter.ondata = (event) => {
      chunks.push(new Uint8Array(event.data.slice(0)));
      filter.write(event.data); // ゲームにはそのまま渡す
    };
    filter.onstop = () => {
      filter.disconnect();
      pending.delete(details.requestId);
      if (entry.status < 200 || entry.status >= 300) {
        if (key) {
          seen.forget(key);
        }
        return;
      }
      if (paused) {
        giveUp(); // 一時停止中に終わった通信は送らない (画像は、再開後に取り直す)
        return;
      }
      try {
        const bytes = concat(chunks);
        if (bytes.byteLength === 0) {
          giveUp(); // 空の応答は送らない
          return;
        }
        const message = buildMessage(kind, {
          method: entry.method,
          url: details.url,
          postData: entry.postData,
          bytes,
        });
        channels[kind].send(buildPayload(kind, message));
      } catch (e) {
        giveUp(); // 読めない応答は送らない
      }
    };
    filter.onerror = giveUp;
    return {};
  },
  FILTER,
  ['blocking', 'requestBody'],
);

browser.webRequest.onHeadersReceived.addListener(
  (details) => {
    const entry = pending.get(details.requestId);
    if (entry) {
      entry.status = details.statusCode;
    }
    return {};
  },
  FILTER,
  ['blocking'], // blocking にしないと、onstop より後に届いて、状態が 0 のままになることがある
);

browser.webRequest.onErrorOccurred.addListener((details) => pending.delete(details.requestId), FILTER);

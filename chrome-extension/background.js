// Chrome / Edge 版の service worker。
// ゲームのページ (hook.js → relay.js) から届いた通信を、航海日誌改の messageflow プラグインへ送る。
import { buildPayload, CHANNEL_PATH, decodeKey, normalizeKey, SockJsChannel } from './lib.js';

const NAME = 'logbook-messageflow-chrome';

// messageflow プラグインの待ち受けポートの既定値 (設定画面で変えられる。chrome.storage.local の port)
const DEFAULT_PORT = 8890;
// ペアリングキーは、設定画面で入力してもらう (chrome.storage.local の pairingKey)。無ければ、つなぎにいかない

// 再接続の間隔 (ms)。延ばさず一定にする (航海日誌改をあとから起動しても、すぐつながるように)
const RETRY_DELAY = 3000;

const validPort = (value) => Number.isInteger(value) && value >= 1 && value <= 65535;

// ---- 受け口 (api / image / imageJson) ----
const channels = {};
for (const [kind, path] of Object.entries(CHANNEL_PATH)) {
  channels[kind] = new SockJsChannel(path, {
    port: DEFAULT_PORT,
    minDelay: RETRY_DELAY,
    maxDelay: RETRY_DELAY,
    onState: () => showState(),
  });
}
const all = () => Object.values(channels);

// 一時停止中か。chrome.storage.session に置く:
// service worker が止まって起き直しても保たれ、ブラウザを起動し直すと消える (必ず送信中に戻る)
let paused = false;

// ---- ツールバーのアイコン ----
// 3 本すべてつながっていれば緑の ✓、一時停止中は灰色の II、キーの問題 (未設定・不一致) は赤の KEY、それ以外は何も出さない
function showState() {
  if (paused) {
    chrome.action.setBadgeText({ text: 'II' });
    chrome.action.setBadgeBackgroundColor({ color: '#757575' });
    chrome.action.setTitle({ title: `${NAME}: 一時停止中 (クリックで再開)` });
    return;
  }
  const keyProblem = all().some((c) => c.authError === 'nokey') ? 'nokey'
    : all().some((c) => c.authError === 'mismatch') ? 'mismatch' : null;
  if (keyProblem) {
    chrome.action.setBadgeText({ text: 'KEY' });
    chrome.action.setBadgeBackgroundColor({ color: '#c62828' });
    chrome.action.setTitle({
      title: keyProblem === 'nokey'
        ? `${NAME}: ペアリングキーが未設定です (右クリック →「オプション」で入力)`
        : `${NAME}: ペアリングキーが航海日誌改と一致しません (右クリック →「オプション」で入力し直す)`,
    });
    return;
  }
  const open = all().filter((c) => c.state === 'open').length;
  const allGreen = open === all().length;
  chrome.action.setBadgeText({ text: allGreen ? '✓' : '' });
  chrome.action.setBadgeBackgroundColor({ color: '#2e7d32' });
  chrome.action.setTitle({
    title: allGreen
      ? `${NAME}: つながっています (クリックで一時停止)`
      : `${NAME}: 航海日誌改に未接続 ${open}/${all().length} (クリックで一時停止)`,
  });
}

function startAll() {
  if (!paused) {
    all().forEach((c) => c.start());
  }
}

function setPort(port) {
  for (const c of all()) {
    if (c.port !== port) {
      c.close();
      c.port = port;
    }
  }
  startAll();
}

// キーが変わったら、つなぎ直す (ためた分は残す。新しいキーで確認してから送る)
function setKey(value) {
  const key = normalizeKey(value);
  for (const c of all()) {
    if (c.key !== key) {
      c.close();
      c.key = key;
    }
  }
  startAll();
  showState();
}

// ---- 起動時: 設定を読んでから、つなぎにいく ----
const ready = (async () => {
  try {
    const [local, session] = await Promise.all([
      chrome.storage.local.get(['port', 'pairingKey']),
      chrome.storage.session.get('paused'),
    ]);
    paused = session.paused === true;
    if (validPort(local.port)) {
      all().forEach((c) => { c.port = local.port; });
    }
    if (decodeKey(local.pairingKey)) {
      all().forEach((c) => { c.key = normalizeKey(local.pairingKey); });
    }
  } catch (e) {
    // 読めなければ既定値で動く
  }
  showState();
  startAll();
})();

// ---- ゲームのページから届いた通信 ----
chrome.runtime.onMessage.addListener((message) => {
  ready.then(() => {
    if (paused) {
      return; // 一時停止中は送らない (さかのぼっても送らない)
    }
    const channel = channels[message && message.kind];
    if (channel) {
      channel.send(buildPayload(message.kind, message));
    }
  });
});

// ---- アイコンのクリック: 一時停止 / 再開 ----
chrome.action.onClicked.addListener(async () => {
  await ready;
  paused = !paused;
  await chrome.storage.session.set({ paused });
  if (paused) {
    all().forEach((c) => c.close());
  } else {
    startAll();
  }
  showState();
});

// ---- 設定画面でポート・キーが変わったら、つなぎ直す ----
chrome.storage.onChanged.addListener((changes, area) => {
  if (area === 'local' && changes.port && validPort(changes.port.newValue)) {
    ready.then(() => setPort(changes.port.newValue));
  }
  if (area === 'local' && changes.pairingKey) {
    ready.then(() => setKey(changes.pairingKey.newValue));
  }
});

// service worker は、しばらく何もないと止まる。止まっているあいだは再接続も止まるので、
// 30 秒ごとのアラームで起こし、つながっていない受け口をつなぎにいく。
// (つながっているあいだは、messageflow の心拍で service worker が動き続ける)
chrome.alarms.create('reconnect', { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === 'reconnect') {
    ready.then(startAll);
  }
});

// 設定画面: messageflow のポート番号とペアリングキーを、browser.storage.local に保存する (background.js が、変わったらつなぎ直す)
import { decodeKey, normalizeKey } from './lib.js';

const DEFAULT_PORT = 8890;
const input = document.getElementById('port');
const keyInput = document.getElementById('key');
const message = document.getElementById('msg');

function show(text, ok) {
  message.textContent = text;
  message.className = ok ? 'ok' : 'ng';
}

browser.storage.local.get(['port', 'pairingKey']).then((saved) => {
  input.value = Number.isInteger(saved.port) ? saved.port : DEFAULT_PORT;
  keyInput.value = saved.pairingKey || '';
  if (!decodeKey(saved.pairingKey)) {
    show('ペアリングキーが未設定です。航海日誌改の「MessageFlow 設定」に表示されたキーを貼り付けて、保存してください。', false);
  }
});

async function save(value) {
  const port = Number(value);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    show('1 から 65535 の整数を入力してください。', false);
    return;
  }
  await browser.storage.local.set({ port });
  input.value = port;
  show(`保存しました (${port})。つなぎ直します。`, true);
}

async function saveKey(value) {
  const key = normalizeKey(value);
  keyInput.value = key;
  if (!decodeKey(key)) {
    show('キーの形が正しくありません。航海日誌改に表示されたキー (43 文字) を、そのまま貼り付けてください。', false);
    return;
  }
  await browser.storage.local.set({ pairingKey: key });
  show('キーを保存しました。つなぎ直します。', true);
}

document.getElementById('save').addEventListener('click', () => save(input.value));
document.getElementById('reset').addEventListener('click', () => save(DEFAULT_PORT));
document.getElementById('save-key').addEventListener('click', () => saveKey(keyInput.value));
input.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') {
    save(input.value);
  }
});
keyInput.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') {
    saveKey(keyInput.value);
  }
});
// 貼り付けたときに、前後の空白・改行を取り除く
keyInput.addEventListener('paste', () => {
  setTimeout(() => { keyInput.value = normalizeKey(keyInput.value); }, 0);
});

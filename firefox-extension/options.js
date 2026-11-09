// 設定画面: messageflow のポート番号を、browser.storage.local に保存する (background.js が、変わったらつなぎ直す)
const DEFAULT_PORT = 8890;
const input = document.getElementById('port');
const message = document.getElementById('msg');

function show(text, ok) {
  message.textContent = text;
  message.className = ok ? 'ok' : 'ng';
}

browser.storage.local.get('port').then((saved) => {
  input.value = Number.isInteger(saved.port) ? saved.port : DEFAULT_PORT;
});

async function save(value) {
  const port = Number(value);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    show('1 から 65535 の整数を入れてください。', false);
    return;
  }
  await browser.storage.local.set({ port });
  input.value = port;
  show(`保存しました (${port})。つなぎ直します。`, true);
}

document.getElementById('save').addEventListener('click', () => save(input.value));
document.getElementById('reset').addEventListener('click', () => save(DEFAULT_PORT));
input.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') {
    save(input.value);
  }
});

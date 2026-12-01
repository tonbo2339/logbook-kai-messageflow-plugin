# logbook-messageflow-fff

Firefox で遊ぶ艦これの通信を、航海日誌改の messageflow プラグインへ送る拡張機能です。[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) の Chrome 拡張の Firefox 版にあたります。非公式です。**DevTools を開く必要はありません。**

> **ベータ版です。** 機能はひととおり揃っていて、実際の艦これで動くことを確認しています。現在、長時間運用のテストをしていただける~~人柱~~心優しい協力者を募集中です！ 不具合は [Issues](../../../issues) か [作者X](https://x.com/tonbo2339/) へお願いします。

## 導入

1. [Releases](../../../releases) から、最新の `.xpi` (Mozilla の署名つき) をダウンロードします。
2. 保存した `.xpi` を、Firefox で開きます。次のどれでもかまいません。
   - Firefox の窓へドラッグ & ドロップする
   - `.xpi` をダブルクリックして、Firefox で開く
   - `about:addons` を開き、歯車 → 「ファイルからアドオンをインストール」
3. 「追加」を押します。

更新があったときは、新しい `.xpi` を同じ手順で入れ直してください (自動では更新されません)。

## 使い方

1. 航海日誌改を起動します。
2. Firefox で艦これを開きます (DevTools を開く必要はありません)。
3. 拡張機能のアイコンのバッジで、状態が分かります。

   | バッジ | 意味 |
   |---|---|
   | 緑の `ON` | つながっていて、送っている |
   | 赤の `OFF` | つながっていない (航海日誌改が起動しているかを確認) |
   | 灰色の `II` | 一時停止中 |

### 一時停止と再開

ツールバーの拡張機能のアイコンを**クリックすると、一時停止**します。もう一度クリックすると**再開**します。

- 一時停止中は、艦これの通信を読まず、messageflow への接続も閉じます。
- 一時停止している間の通信は、航海日誌改へ届きません。再開しても、さかのぼっては送れません。
- Firefox を起動し直すと、必ず送信中に戻ります (止めたまま忘れて、何も届かない、という事故を防ぐため)。

### 設定 (ポート番号の変更)

送り先のポート番号は、既定で 8890 です。航海日誌改側で変えたときだけ、ここも同じ値にします。

1. `about:addons` を開く (または、メニュー → 「拡張機能とテーマ」)。
2. この拡張機能の右にある「**…**」(3 つの点のボタン) →「**オプション**」を開く。
3. ポート番号を入れて「保存」する。保存すると、すぐにつなぎ直します。

元の Chrome 拡張や七四式フックとは、同時に使わないでください。

## プライバシー

通信の内容を読みますが、送り先は PC 内 (`localhost`) の messageflow だけです。外部のサーバーには何も送りません。対象のホストは `*.kancolle-server.com` のみです。

---

## 開発者向けの情報

### 仕組み

`webRequest.filterResponseData` で、艦これの応答 (API・画像・json) を、ページには手を入れずに読み、SockJS の WebSocket の形で messageflow の `/api` `/image` `/imageJson` へ送ります。送る JSON の形は、元の Chrome 拡張と同じです。

| ファイル | 役割 |
|---|---|
| `manifest.json` | MV2。権限は `webRequest` `webRequestBlocking` `storage` (ポートの保存用) と `*://*.kancolle-server.com/*` |
| `background.js` | 応答を読んで、messageflow へ送る。アイコンのクリックで一時停止・再開。ポートの設定を読む。`onHeadersReceived` は `blocking` にすること (しないと、応答の状態が間に合わず取りこぼす) |
| `capture.js` | ブラウザに依存しない部分 (URL の分類・送信内容の組み立て) |
| `lib.js` | WebSocket の窓口 |
| `options.html` / `options.js` | 設定画面 (ポート番号を `browser.storage.local` の `port` に保存する) |

### ポート

ポート番号は、設定画面から `browser.storage.local` の `port` に保存します。`background.js` が、起動時に読み、変わったらつなぎ直します (1〜65535 の整数のみ。範囲外は無視)。既定値は `background.js` の `DEFAULT_PORT` (8890) です。

### 確認の状況

最終確認日: 2026-12-01 (文章の見直し。動作の確認は、下の 2026-11-09 のもの)

署名済みの 0.2.0 を、Firefox に入れて確認しました (2026-11-09、航海日誌改 25.0.9 / 25.0.10 + messageflow プラグイン 2.0.1.1)。

- 接続 (`/api`・`/image`・`/imageJson`)
- 艦これの通信が、航海日誌改に届くこと (編成の変更の反映)
- 設定画面からのポート番号の変更 (8890 → 8891 に変えて、つなぎ直しを確認)
- アイコンのクリックによる、一時停止と再開

長時間の運用、出撃・戦闘中の動きは、まだ確認していません。

## ライセンス

MIT。送る JSON の形・受け口の使い方は、[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) (MIT, sakura0689) に倣っています。

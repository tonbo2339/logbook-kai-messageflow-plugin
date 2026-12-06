# logbook-messageflow-fff

Firefox で遊ぶ艦これの通信を、航海日誌改の messageflow プラグインへ送る拡張機能です。[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) の Chrome 拡張の Firefox 版にあたります。非公式です。**DevTools を開く必要はありません。**

> **ベータ版です。** 機能はひととおり揃っていて、実際の艦これで動くことを確認しています。現在、長時間運用のテストをしていただける~~人柱~~心優しい協力者を募集中です！ 不具合は [Issues](../../../issues) か [作者X](https://x.com/tonbo2339/) へお願いします。

## 導入

Firefox 110 以降が必要です。

1. [Releases](../../../releases) から、最新の `.xpi` (Mozilla の署名つき) をダウンロードします。
2. 保存した `.xpi` を、Firefox で開きます。次のどれでもかまいません。
   - Firefox のウィンドウへドラッグ & ドロップする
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
   | 赤の `OFF` | つながっていない (航海日誌改が起動しているか、設定画面のポート番号が航海日誌改の設定と同じかを確認) |
   | 灰色の `II` | 一時停止中 |

- バッジは、API の受け口 (`/api`) の接続を表します。画像・json の受け口 (`/image`・`/imageJson`) は、最初に送るものができたときにつなぎます。
- つながらないあいだは、つなぎ直す間隔が 3 秒から最大 60 秒まで延びます。航海日誌改をあとから起動して、すぐにつなぎたいときは、アイコンを 2 回クリック (一時停止 → 再開) してください。

### 一時停止と再開

ツールバーの拡張機能のアイコンを**クリックすると、一時停止**します。もう一度クリックすると**再開**します。

- 一時停止中は、艦これの通信を読まず、messageflow への接続も閉じます。まだ送れていなかった分も捨てます。
- 一時停止している間の通信は、航海日誌改へ届きません。再開しても、さかのぼっては送れません。
- Firefox を起動し直すと、必ず送信中に戻ります (止めたまま忘れて、何も届かない、という事故を防ぐため)。

### 設定 (ポート番号の変更)

送り先のポート番号は、既定で 8890 です。航海日誌改側で変えたときだけ、ここも同じ値にします。

1. `about:addons` を開く (または、メニュー → 「拡張機能とテーマ」)。
2. この拡張機能の右にある「**…**」(3 つの点のボタン) →「**オプション**」を開く。
3. ポート番号を入力して「保存」を押す (「既定 (8890) に戻す」で既定値に戻せます)。保存すると、すぐにつなぎ直します (まだ送れていなかった分は捨てます)。

Chrome 拡張 (このリポジトリのもの・元のもの) や七四式フックとは、同じ航海日誌改に向けて同時に使わないでください (二重に送ってしまいます)。

## プライバシー

通信の内容を読みますが、送り先は PC 内 (`localhost`) の messageflow だけです。外部のサーバーには何も送りません。対象のホストは `*.kancolle-server.com` のみです。

---

## 開発者向けの情報

### 仕組み

Firefox の拡張機能だけが使える `webRequest.filterResponseData` で、サーバーからの応答がゲームのページに届く途中に割り込み、流れてくる中身の写しを取ります。ゲームのページには変更を加えません。

```mermaid
flowchart LR
  subgraph X["Firefox"]
    F["filterResponseData<br>(background.js)"] -->|"① 中身をそのまま渡す"| G["ゲームのページ"]
    F -->|"② 写しをためる"| B["background.js"]
  end
  S["艦これのサーバー"] -->|"HTTPS の応答"| F
  B -->|"③ WebSocket"| L["航海日誌改<br>messageflow :8890<br>/api・/image・/imageJson"]
```

1. **応答の途中に割り込む**: `webRequest.onBeforeRequest` で、`*.kancolle-server.com` への通信のうち、API (`/kcsapi/`) と対象の画像・json (`/kcs2/resources/{ship,map,gauge}/`、`/kcs2/img/{common,duty,sally}/`) にだけ、`filterResponseData` を付けます。POST の本文 (`requestBody`) も、ここで控えます。
2. **写しを取って、そのまま渡す**: 応答の中身は少しずつ (`ondata`) 流れてきます。そのたびに写しをためて、元のデータはそのままゲームへ渡します (`filter.write`)。流れ終わったら (`onstop`)、ためた写しをつなげて 1 件にします。応答の状態 (200 など) は `onHeadersReceived` で受け取ります。
3. **航海日誌改へ送る**: 状態が 2xx で中身が空でなければ、元の Chrome 拡張と同じ形の JSON にして、SockJS の WebSocket の形で `/api` `/image` `/imageJson` へ送ります。

Firefox はブラウザの中で暗号を解いたあとの中身を渡すので、HTTPS でも読めます。ページの中のスクリプトに頼らないので、ゲームの作り (XHR か fetch か) に左右されません。ほかの送り手の読み方は、リポジトリの [README](../README.md#送り手のしくみ) にまとめています。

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

最終確認日: 2026-12-03

- 署名済みの 0.2.1 (Firefox 159・航海日誌改 24.0.2・messageflow プラグイン 2.0.1.1) で、普通に使用できることを確認しました。0.2.0 からの上書きの更新でも動きます。
- 設定画面からのポート番号の変更と、アイコンのクリックでの一時停止・再開も確認しています (2026-11-09)。
- 未確認: 長時間の運用、出撃・戦闘中の動き。

## ライセンス

MIT。送る JSON の形・受け口の使い方は、[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) (MIT, sakura0689) に倣っています。

アイコンは、[ICOOON MONO](https://icooon-mono.com/) の「船のアイコン1」を加工して使っています。

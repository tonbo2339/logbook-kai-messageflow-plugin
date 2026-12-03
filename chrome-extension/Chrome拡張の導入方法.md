# logbook-messageflow-chrome

Chrome (または Edge) で遊ぶ艦これの通信を、航海日誌改の messageflow プラグインへ送る拡張機能です。[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) の Chrome 拡張と同じ役目で、**DevTools (F12) を開く必要がありません。** 非公式です。

> **ベータ版です。** 実際の艦これで、母港・編成の通信が航海日誌改に届くことを確認しています。長時間の運用や、出撃・戦闘中の動きは、まだ確認中です。不具合は [Issues](../../../issues) か [作者X](https://x.com/tonbo2339/) へお願いします。

## 導入

Chrome ウェブストアには出していないので、「パッケージ化されていない拡張機能」として読み込みます。

1. [Releases](../../../releases) から、最新の `logbook-messageflow-chrome-*.zip` をダウンロードし、展開します。
   - 展開したフォルダーは、**消したり動かしたりしない場所**に置いてください (Chrome は、このフォルダーから拡張機能を読み続けます)。
2. 拡張機能の画面を開きます。
   - Chrome: アドレスバーに `chrome://extensions` と入れる
   - Edge: アドレスバーに `edge://extensions` と入れる
3. 「**デベロッパー モード**」(Edge では「開発者モード」) をオンにします。
4. 「**パッケージ化されていない拡張機能を読み込む**」(Edge では「展開して読み込み」) を押し、展開したフォルダー (`manifest.json` が入っているフォルダー) を選びます。
5. ツールバーのパズルのアイコンから、この拡張機能を**ピン留め**します (状態の表示が見えるようになります)。
6. **元の Chrome 拡張 (F12 を使うもの) が入っていたら、オフにします。** 両方オンだと、航海日誌改へ二重に送ってしまいます。
7. 艦これのタブを開いていたら、**読み込み直します** (開いたままのタブには、拡張機能が入りません)。

### 更新

新しい zip を展開して、前のフォルダーの中身と入れ替え、拡張機能の画面でこの拡張機能の「再読み込み」(丸い矢印) を押します。そのあと、**艦これのタブを読み込み直してください。**

## 使い方

1. 航海日誌改を起動します。
2. Chrome で艦これを開きます (F12 は要りません)。
3. 拡張機能のアイコンのバッジで、状態が分かります。マウスを乗せると、説明も出ます。

   | バッジ | 意味 |
   |---|---|
   | 緑の `✓` | 航海日誌改の 3 つの受け口 (API・画像・json) にすべてつながっていて、送れる状態 |
   | 何も出ない | つながっていない (航海日誌改が起動しているか、設定画面のポート番号が航海日誌改の設定と同じかを確認) |
   | 灰色の `II` | 一時停止中 |

- 航海日誌改をあとから起動しても、閉じて起動し直しても、3 秒ごとにつなぎ直すので、自動でつながります。
- `✓` は「航海日誌改とつながっている」という意味です。艦これの情報が航海日誌改に出ないときは、まず艦これのタブを読み込み直してください。

### 一時停止と再開

ツールバーの拡張機能のアイコンを**クリックすると、一時停止**します。もう一度クリックすると**再開**します。

- 一時停止中は、航海日誌改へ送らず、接続も閉じます。
- 一時停止している間の通信は、航海日誌改へ届きません。再開しても、さかのぼっては送れません。
- ブラウザを起動し直すと、必ず送信中に戻ります (止めたまま忘れて、何も届かない、という事故を防ぐため)。

### 設定 (ポート番号の変更)

送り先のポート番号は、既定で 8890 です。航海日誌改側で変えたときだけ、ここも同じ値にします。

1. ツールバーのアイコンを右クリック →「**オプション**」(Edge では「拡張機能のオプション」) を開く。
2. ポート番号を入れて「保存」する。保存すると、すぐにつなぎ直します。

元の Chrome 拡張や Firefox 拡張、七四式フックとは、同じ航海日誌改に向けて同時に使わないでください (二重に送ってしまいます)。

## プライバシー

艦これのページの通信の内容を読みますが、送り先は PC 内 (`localhost`) の messageflow だけです。外部のサーバーには何も送りません。対象のホストは `*.kancolle-server.com` のみです。

---

## 開発者向けの情報

### 仕組み

ゲームのページの中で通信の写しを取り、拡張機能の中を 2 回中継して、航海日誌改の 3 つの受け口へ送ります。

```mermaid
flowchart LR
  subgraph C["Chrome / Edge"]
    subgraph P["ゲームのページ (*.kancolle-server.com の iframe)"]
      G["ゲーム"] -->|"① API の応答の写し<br>② 画像・json の取り直し"| H["hook.js"]
    end
    H -->|"③ postMessage"| R["relay.js"]
    R -->|"sendMessage"| B["background.js<br>(service worker)"]
  end
  S["艦これのサーバー"] <-->|"HTTPS"| G
  B -->|"④ WebSocket ×3"| L["航海日誌改<br>messageflow :8890<br>/api・/image・/imageJson"]
```

1. **API の応答の写しを取る (`hook.js`)**: ゲームは API を `XMLHttpRequest` か `fetch` で呼びます。`hook.js` はこの 2 つを薄く包み、送った中身 (POST の本文) と、返ってきた応答 (`svdata=…`) の写しを取ります。ゲームには元の応答をそのまま渡すので、ゲームの動きは変わりません。
2. **画像・json は、キャッシュから取り直す (`hook.js`)**: 画像は API と同じ関数を通らないことがあります。そこで、ブラウザの `PerformanceObserver` で「読み込まれた URL」を知り、同じページから `fetch` し直します。取り直しは、ブラウザのキャッシュからだけ行います (`cache: 'only-if-cached'`)。キャッシュに無いものは取らずに諦めるので、サーバーへの通信は一切増えません。対象は `/kcs2/resources/{ship,map,gauge}/` と `/kcs2/img/{common,duty,sally}/` だけで、同じ URL は 1 度だけ取ります。
3. **拡張機能の側へ渡す (`relay.js`)**: ゲームのページの中 (MAIN world) で動く `hook.js` は、拡張機能の機能 (`chrome.*`) を使えません。そこで `window.postMessage` で、同じページにいる `relay.js` (isolated world) へ渡します。`relay.js` は決まった目印の付いたメッセージだけを受け取り、`chrome.runtime.sendMessage` で service worker へ転送します。
4. **航海日誌改へ送る (`background.js`)**: 元の Chrome 拡張と同じ形の JSON に組み立て、種類ごとに `/api` `/image` `/imageJson` の 3 本の WebSocket (SockJS の形) で送ります。航海日誌改からは、元の拡張から届いたのと区別がつかないので、プラグインは変えずに済みます。

#### ファイル

| ファイル | 役割 |
|---|---|
| `manifest.json` | MV3。権限は `storage` (ポートと一時停止の保存) と `alarms` (再接続のため service worker を起こす)。content script の対象は `*://*.kancolle-server.com/*` (`all_frames`・`document_start`) |
| `hook.js` | ゲームのページ (MAIN world) で通信を読む。`window.postMessage` で `relay.js` へ渡す |
| `relay.js` | content script (isolated world)。`hook.js` からのメッセージを、service worker へ中継する |
| `background.js` | messageflow へ送る。3 本すべてつながったらバッジに `✓`。アイコンのクリックで一時停止・再開。ポートの設定を読む |
| `lib.js` | WebSocket の窓口 (SockJS の形を、ライブラリなしで話す。つながるまでの分は、件数 500 件・大きさ 64MB を上限にためる) |
| `options.html` / `options.js` | 設定画面 (ポート番号を `chrome.storage.local` の `port` に保存する) |

- 再接続: 切れたら 3 秒ごと、回数の上限なし。service worker は何もないと止まるので、30 秒ごとのアラームで起こしてつなぎにいく (つながっている間は、messageflow の心拍で動き続ける)。
- 一時停止の状態は `chrome.storage.session` に置く (service worker が起き直しても保たれ、ブラウザを起動し直すと消える)。
- `hook.js` はページが開く瞬間に入るので、拡張機能を入れた・更新したあとは、艦これのタブを読み込み直すまで通信を拾わない。

### 確認の状況

最終確認日: 2026-12-03

- 実機 (2026-12-03、Chrome 158、航海日誌改 24.0.2 + messageflow プラグイン 2.0.1.1): DevTools を開かずに、API (`api_start2/getData` 約 2.7MB、`api_port/port`、編成の変更 `api_req_hensei/change` など)・画像・json が航海日誌改に届き、編成の変更が反映されることを確認。バッジの `✓` も確認。
- 自動テスト: 本物の Chrome (headless・一時プロファイル) に読み込み、試験用の艦これのページと偽の messageflow で、API・画像・json が届くこと、同じ画像をサーバーへ二重に取りにいかないことを確認。

まだ確認していないこと: 長時間の運用、出撃・戦闘中の動き、Edge、設定画面からのポート番号の変更、一時停止と再開。

## ライセンス

MIT。送る JSON の形・受け口の使い方は、[logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) (MIT, sakura0689) に倣っています。

アイコンは、[ICOOON MONO](https://icooon-mono.com/) の「船のアイコン1」を加工して使っています。

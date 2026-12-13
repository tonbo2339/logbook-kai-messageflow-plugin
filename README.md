# logbook-kai-messageflow-plugin

[航海日誌改 (logbook-kai)](https://github.com/sakura0689/logbook-kai) 用の非公式プラグイン「messageflow」と、そこへ艦これの通信を送るための周辺ツールです。

もともと [logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) は、Chrome 拡張と航海日誌改を中継するための、別プロセス・別ウィンドウのツールでした。このプラグインはその機能を航海日誌改本体に統合したもので、**別ウィンドウや別プロセスを起動せず、航海日誌改だけで完結**します。

> 非公式のツールです。艦これの運営、航海日誌改、七四式電子観測儀の作者とは関係ありません。

最終更新: 2026-12-13

## 構成

| フォルダー | 内容 |
|---|---|
| [`plugin/`](./plugin) | 航海日誌改のプラグイン本体 (messageflow サーバー) |
| [`chrome-extension/`](./chrome-extension) ([導入方法](./chrome-extension/Chrome拡張の導入方法.md)) | Chrome / Edge から messageflow へ通信を送る拡張機能 (DevTools 不要) |
| [`firefox-extension/`](./firefox-extension) ([導入方法](./firefox-extension/Firefox拡張の導入方法.md)) | Firefox から messageflow へ通信を送る拡張機能 (DevTools 不要) |
| [`74-hook/`](./74-hook) ([導入方法](./74-hook/七四式フックの導入方法.md)) | 七四式電子観測儀 (岩川版・EN 版) から messageflow へ通信を送るフック |

Chrome / Edge で遊ぶ人は、このリポジトリの Chrome 拡張 (F12 を開かずに使える) を使います。元の [logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) の Chrome 拡張 (F12 の DevTools を開いて使う) は、ペアリングキー (下の「ペアリングキー」) に対応していませんが、既定の設定のままなら、このプラグインへ送れます (下の「ペアリングキーを使わない送り手」)。

どれか 1 つを選んで、プラグインと組み合わせます。**送り手は同時に 2 つ使わないでください** (二重に送ってしまいます)。

## プラグインの導入

1. [Releases](../../releases) から `logbook-kai-messageflow-plugin.jar` をダウンロードします。
2. 航海日誌改の `plugins` フォルダーに置きます。
3. 航海日誌改を起動します。

初回起動時に `config/messageflow.json` が自動生成されます。ペアリングキーも、このときに作られます。

### 何ができるか

- messageflow の WebSocket (SockJS) サーバーを、航海日誌改のプロセス内で起動します (既定のポートは 8890。同じ PC からの接続だけを受け付けます)。
- 受け取った通信内容を、航海日誌改の処理へ**直接**渡します (プロキシを経由した折り返しが不要)。
- メインウィンドウのタイトルバーに接続状況を表示します (例: `航海日誌 25.0.8 [MessageFlow: 接続中]`)。
- 「拡張」メニューの MessageFlow から、「MessageFlow 状態」ダイアログを開けます。接続状況や直近 5 分の処理件数の確認、「通信ログ表示」で通信ログ (`logs/messageflow_traffic.log`) の表示ができます。
- 送り手との接続が切れたときに、音とポップアップで通知します (設定で ON/OFF と猶予を変更可)。
- ポート番号・受け渡し方式・切断の通知・デバッグログは、ダイアログの「設定」から変えられます。ポート番号の変更は、航海日誌改の再起動後に反映されます。
- ペアリングキーを知っている送り手と確認し合ってから、通信を受け付けます (下の「ペアリングキー」)。既定では、ペアリングキーを使わない今までの送り手からも受け付けます。

設定の「通信内容を航海日誌改へ直接渡す (推奨)」を OFF にすると、元の logbook-kai-messageflow と同じく、航海日誌改のプロキシ経由で渡します。

### ペアリングキー

プラグインと送り手は、つないだあと、お互いに同じキーを知っていることを確認してから、通信をやり取りします。同じ PC の別のプログラムが航海日誌改のふりをして通信 (ログインの情報を含む) を受け取ったり、勝手に通信を送り込んだりできないようにするためです。キーそのものは、通信では送りません。

1. 「拡張」メニューの MessageFlow から「MessageFlow 状態」を開き、「設定」を開きます。
2. 「ペアリングキー」の「コピー」を押します。
3. 送り手の設定に貼り付けます (Chrome 拡張と Firefox 拡張は設定画面、七四式フックは `74-hook\set-key.bat`)。

キーは送り手ごとに 1 回入力すれば、そのまま使えます。「作り直す」を押すと新しいキーになり、接続中の送り手は切断されます。そのときは、すべての送り手に新しいキーを入力し直してください。

#### ペアリングキーを使わない送り手

元の Chrome 拡張 (F12) や、ペアリングに対応する前のこのリポジトリの送り手は、ペアリングキーを使いません。設定の「ペアリングキーを使わない送り手からも受け取る」が ON (既定) のあいだは、こうした送り手からも、今までどおり受け取ります (Web ページからの接続を断る制限などは、ON でも同じです)。

ON のあいだは、同じ PC の別のプログラムも、キーなしで通信を送り込めます。すべての送り手にペアリングキーを入力したら、この設定を OFF にしてください。OFF にすると、キーで確認できた送り手からだけ受け取り、キーを使わない送り手の接続は切断されます。

### 接続の確認

- タイトルバーが `[MessageFlow: 接続中]` / `[MessageFlow: 未接続]`
- 「拡張」メニューの「MessageFlow (接続中)」/「MessageFlow (未接続)」 (● が緑なら接続中、赤なら未接続)

`[MessageFlow: 未接続]` のままのときは、送り手が動いているか、プラグインと送り手のポート番号とペアリングキーが同じかを確認してください。届いた通信は、「MessageFlow 状態」の「通信ログ表示」で確認できます。

## 送り手の導入

通信の送り手 (Chrome 拡張・Firefox 拡張・七四式フック) の手順は、それぞれのフォルダーの「導入方法」にあります。航海日誌改、ブラウザ、七四式そのものの導入は、各アプリの公式の手順を参照してください。

どの送り手にも、プラグインのペアリングキーを入力します (上の「ペアリングキー」)。このリポジトリの送り手は、キーが未設定のあいだ、航海日誌改へつなぎません。

プラグイン側のポート番号を既定 (8890) から変更したときは、送り手側も同じ値に合わせてください (Chrome 拡張と Firefox 拡張は設定画面、七四式フックは `74-hook\change-port.bat`)。

ブラウザや七四式のプロキシを航海日誌改へ向ける設定は必要ありません。

## 送り手のしくみ

航海日誌改そのものは、ブラウザとサーバーのあいだに立つプロキシです。艦これは HTTPS で通信するので、あいだに立っても中身は読めません。そこで、messageflow の送り手は、どれも**暗号が解かれたあとの中身を、ブラウザ (またはブラウザを内蔵するアプリ) の中で読み**、同じ形の JSON にして、messageflow の `/api` `/image` `/imageJson` へ WebSocket (SockJS の形) で送ります。違うのは、どこで読むかだけです。つないだら、送る前に、ペアリングキーでお互いを確認します (HMAC-SHA256 のチャレンジ・レスポンス)。

```mermaid
flowchart LR
  S["艦これのサーバー"] <-->|"HTTPS"| R
  subgraph R["読む場所 (送り手ごとに違う)"]
    direction TB
    A["元の Chrome 拡張<br>DevTools の通信の記録"]
    D["Chrome 拡張 (このリポジトリ)<br>ゲームのページの中"]
    B["Firefox 拡張<br>応答が流れる途中"]
    C["七四式フック<br>観測儀が解読した結果"]
  end
  R -->|"同じ形の JSON<br>WebSocket"| L["messageflow プラグイン<br>(航海日誌改の中)"]
```

| 送り手 | どこで読むか | 読み方 | DevTools | 気をつけること |
|---|---|---|---|---|
| 元の Chrome 拡張 ([logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow)) | DevTools | `chrome.devtools.network.onRequestFinished` で、ブラウザが受け取り終えた通信を読む | 必要 (F12 を開いたまま) | DevTools を閉じると送れない。ペアリングキーに対応していないため、このプラグインへは送れない |
| [Chrome 拡張](./chrome-extension/Chrome拡張の導入方法.md#仕組み) (このリポジトリ) | ゲームのページの中 | ページに挿入したスクリプトが、ゲームの `XMLHttpRequest` / `fetch` をラップして API の応答の写しを取る。画像・json は、読み込まれた URL をキャッシュから取り直す | 不要 | ゲームのページの中にスクリプトを挿入する方式 (ページ側から検出できる)。ゲームが API を XHR か fetch で呼ぶ実装に依存する。導入・更新したあとは、艦これのタブを読み込み直す |
| [Firefox 拡張](./firefox-extension/Firefox拡張の導入方法.md#仕組み) | ブラウザの通信の層 | `webRequest.filterResponseData` で、応答がページに届く途中に割り込み、写しを取ってそのまま渡す (Firefox だけの機能) | 不要 | Firefox で遊ぶ必要がある |
| [七四式フック](./74-hook/七四式フックの導入方法.md#しくみ) | 七四式電子観測儀のプロセスの中 | 観測儀の `APIObserver` のイベント (API) と、内蔵プロキシの `BeforeResponse` (画像・json) を購読する | 不要 | 観測儀の内部の名前に頼るので、観測儀の更新で使えなくなることがある |

## ビルド

JDK 21 と Maven が必要です。

```
cd plugin
mvn package
```

`plugin/target/` に shaded jar ができます。

## 質問・不具合報告

[Issues](../../issues) や [作者 X](https://x.com/tonbo2339/) にお気軽にどうぞ。

## クレジット

- 本プラグイン、Chrome 拡張、Firefox 拡張、七四式フック — tonbo
- [logbook-kai](https://github.com/sakura0689/logbook-kai) — sanaehirotaka, sakura0689
- [logbook-kai-messageflow](https://github.com/sakura0689/logbook-kai-messageflow) — sakura0689

上の 2 つのプロジェクトはどちらも MIT ライセンスで公開されており、このプラグインはそれぞれのソースコードを移植・改変して作っています。Chrome 拡張と Firefox 拡張のアイコンは、[ICOOON MONO](https://icooon-mono.com/) の素材を加工して使っています。実装は Anthropic の AI アシスタント [Claude](https://claude.ai) の助けを借りています。

## ライセンス

MIT License。詳しくは [LICENSE](./LICENSE) を、同梱しているサードパーティライブラリについては [NOTICE.md](./NOTICE.md) を見てください。

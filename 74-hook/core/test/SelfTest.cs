// EoForward.cs の単体テスト。EoForward.cs と一緒にコンパイルして (同じアセンブリ。internal にもさわれる)、実行する。
//   test\run-selftest.bat
// 観測儀・航海日誌改・ネットワークには、つながない (偽の SockJS サーバーを、この中で立てる)。
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using EoForward;

static class SelfTest
{
    static int failed;
    static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };

    /// <summary>テストで使うペアリングキー (プラグイン (Java)・拡張機能 (lib.js) のテストと同じ値。0x00..0x1f)</summary>
    const string TestKeyText = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
    static readonly byte[] TestKey = Pairing.DecodeKey(TestKeyText);
    /// <summary>別のキー (キーの違う送り手・偽物のサーバー用)</summary>
    static readonly byte[] OtherKey = Pairing.DecodeKey("_" + TestKeyText.Substring(1));

    static void Check(bool ok, string name)
    {
        Console.WriteLine((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failed++;
    }

    static int Main()
    {
        string logDir = Path.Combine(Path.GetTempPath(), "eohook-selftest-" + Guid.NewGuid().ToString("N").Substring(0, 8));
        Directory.CreateDirectory(logDir);
        Environment.SetEnvironmentVariable("EO_HOOK_DIR", logDir); // ログは、テスト用のフォルダーへ

        Console.WriteLine("J (JSON の組み立て)");
        JsonTests();
        Console.WriteLine("JsonRead・Pairing (ペアリングの計算と、航海日誌改の返事の読み方)");
        PairingTests();
        Console.WriteLine("SockJsChannel (送信待ちの上限)");
        QueueLimitTests();
        Console.WriteLine("SockJsChannel (偽のサーバーへの送信)");
        DeliveryTests().Wait();
        Console.WriteLine("SockJsChannel (ペアリング: キーを証明できない相手には送らない)");
        PairingDeliveryTests(logDir).Wait();
        Console.WriteLine("Settings (ポートと、settings.ini の読み方)");
        SettingsTests(logDir);
        Console.WriteLine("Hook.ResponseJson (観測儀が渡す値を JSON にする)");
        ResponseJsonTests();
        Console.WriteLine("Log (5MB を超えたら、1 世代だけ残す)");
        LogRotationTest(logDir);

        try { Directory.Delete(logDir, true); } catch (Exception) { }
        Console.WriteLine(failed == 0 ? "ALL OK" : failed + " FAILED");
        return failed == 0 ? 0 : 1;
    }

    static void JsonTests()
    {
        string tricky = "a\"b\\c\n\r\t\u0001あ😀 </script>";
        Check(Json.Deserialize<string>(J.Q(tricky)) == tricky, "Q: 引用符・バックスラッシュ・改行・制御文字・日本語・絵文字が、往復で変わらない");
        Check(J.Q(null) == "\"\"", "Q: null は空の文字列");

        string payload = J.Payload("POST", "", "/kcsapi/api_port/port", "?a=1", "api_token=x&y=あ", "svdata={\"api_result\":1}");
        var d = Json.Deserialize<Dictionary<string, object>>(payload);
        Check(d["method"].ToString() == "POST" && d["uri"].ToString() == "/kcsapi/api_port/port", "Payload: method と uri");
        Check(d["postData"].ToString() == "api_token=x&y=あ", "Payload: postData");
        Check(d["responseBody"].ToString() == "svdata={\"api_result\":1}", "Payload: responseBody (中の引用符が、壊れない)");
        Check(d["queryParams"] is Dictionary<string, object>, "Payload: queryParams は、空のオブジェクト");
        Check(string.Join(",", new List<string>(d.Keys).ToArray()) == "method,encoding,uri,queryString,queryParams,postData,responseBody", "Payload: 項目の順番が、元の拡張機能と同じ");
    }

    static void PairingTests()
    {
        const string cn = "AAAAAAAAAAAAAAAAAAAAAA", sn = "AQEBAQEBAQEBAQEBAQEBAQ";
        Check(TestKey != null && TestKey.Length == 32 && TestKey[0] == 0 && TestKey[31] == 31, "キー: 43 文字を 32 バイトに読む");
        Check(Pairing.Encode(Pairing.ServerProof(TestKey, 8890, "/api", cn, sn)) == "2xi61zYGS_nyY-WNu7LVQuQgtAAnPA5rj7aK0iacQOA", "プラグインの証明の計算が、Java・lib.js と同じ (ポート 8890・/api)");
        Check(Pairing.Encode(Pairing.ClientProof(TestKey, 8890, "/api", sn, cn)) == "0wvQJdVzXk5V-NLtBZ9x1AEGBrQyDF6xkSW0Rnh9SCA", "フックの証明の計算が、Java・lib.js と同じ (ポート 8890・/api)");
        Check(Pairing.Encode(Pairing.ServerProof(TestKey, 8891, "/api", cn, sn)) == "VSR8nLzpcBym8dDP_0fnWbkqiI8T-5JBuZto7OOpBAs"
            && Pairing.Encode(Pairing.ServerProof(TestKey, 8890, "/image", cn, sn)) == "712SunwmY4F6y55xA-XezYmsCC7RWCFHqaPaJUqtAxk", "ポート・受け口が違えば、証明も違う (Java・lib.js と同じ)");
        Check(Pairing.DecodeKey(" " + TestKeyText.Substring(0, 20) + "\r\n" + TestKeyText.Substring(20) + " ") != null, "キー: 貼り付けの空白・改行は取り除いて読む");
        Check(Pairing.DecodeKey(TestKeyText.Substring(1)) == null && Pairing.DecodeKey(TestKeyText + "A") == null && Pairing.DecodeKey(TestKeyText + "=") == null
            && Pairing.DecodeKey(TestKeyText.Replace('A', '+')) == null && Pairing.DecodeKey("") == null && Pairing.DecodeKey(null) == null, "キー: 42・44 文字、パディング、base64url でない文字、空は、だめ");
        Check(Pairing.DecodeNonce(Pairing.NewNonce()) != null && Pairing.NewNonce() != Pairing.NewNonce(), "nonce: 16 バイトの乱数");
        Check(Pairing.FixedTimeEquals(new byte[] { 1, 2 }, new byte[] { 1, 2 }) && !Pairing.FixedTimeEquals(new byte[] { 1, 2 }, new byte[] { 1, 3 })
            && !Pairing.FixedTimeEquals(new byte[] { 1 }, new byte[] { 1, 2 }) && !Pairing.FixedTimeEquals(null, new byte[] { 1 }), "FixedTimeEquals");
        Check(Pairing.HelloJson(cn) == "{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"" + cn + "\"}", "hello の形");

        var arr = JsonRead.StringArray(" [ \"a\\\"b\" , \"\\u3042\\n\" ] ");
        Check(arr != null && arr.Count == 2 && arr[0] == "a\"b" && arr[1] == "あ\n", "JsonRead: 文字列の配列 (逃がした文字・\\u)");
        Check(JsonRead.StringArray("[\"a\"") == null && JsonRead.StringArray("[1]") == null && JsonRead.StringArray("[\"a\"] x") == null, "JsonRead: 形の違う配列は null");
        var obj = JsonRead.FlatObject("{\"type\":\"mf-hello\",\"v\":1,\"x\":true}");
        Check(obj != null && obj["type"] == "mf-hello" && obj["v"] == "1" && obj["x"] == "true", "JsonRead: 入れ子の無いオブジェクト");
        Check(JsonRead.FlatObject("{\"a\":{}}") == null && JsonRead.FlatObject("{\"a\":1,\"a\":2}") == null && JsonRead.FlatObject("{\"a\":1") == null, "JsonRead: 入れ子・同じ名前・閉じていないものは null");

        // 航海日誌改の返事 (a[...]) の確認
        string proof = Pairing.Encode(Pairing.ServerProof(TestKey, 8890, "/api", cn, sn));
        string reply = "{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"" + sn + "\",\"proof\":\"" + proof + "\"}";
        string frame = "a" + Json.Serialize(new[] { reply });
        string got;
        Check(Pairing.VerifyServerHello(TestKey, 8890, "/api", cn, frame, out got) && got == sn, "返事: 正しい証明なら通り、プラグインの nonce を返す");
        Check(!Pairing.VerifyServerHello(OtherKey, 8890, "/api", cn, frame, out got) && got == null, "返事: キーが違えば通らない");
        Check(!Pairing.VerifyServerHello(TestKey, 8890, "/api", "BBBBBBBBBBBBBBBBBBBBBB", frame, out got), "返事: 送った nonce と違う証明は通らない");
        Check(!Pairing.VerifyServerHello(TestKey, 8891, "/api", cn, frame, out got), "返事: ポート 8890 のプラグインの証明は、8891 につないだフックでは通らない (中継の防止)");
        Check(!Pairing.VerifyServerHello(TestKey, 8890, "/image", cn, frame, out got), "返事: /api の証明は、/image につないだフックでは通らない");
        Check(!Pairing.VerifyServerHello(TestKey, 8890, "/api", cn, "a[\"ok\"]", out got) && !Pairing.VerifyServerHello(TestKey, 8890, "/api", cn, "h", out got)
            && !Pairing.VerifyServerHello(TestKey, 8890, "/api", cn, "a" + Json.Serialize(new[] { reply.Replace("\"v\":1", "\"v\":2") }), out got), "返事: ok・心拍・バージョン違いは通らない");
    }

    static void QueueLimitTests()
    {
        // つながらないポート (9 = discard。何も待っていない) へ向けて、送信待ちだけを見る
        // 大きさは、メモリ上のバイト数 (文字数 × 2) で数える
        var ch = new SockJsChannel("127.0.0.1", 9, "/api", TestKey, 100, 20);
        ch.Send("a", "aaaa", 0);
        ch.Send("b", "bbbb", 0);
        ch.Send("c", "cccc", 0); // 24 > 20: 古い aaaa を捨てる
        Check(ch.QueueCount == 2 && ch.QueueBytes == 16, "大きさの上限 (バイト) を超えたら、古いものから捨てる");
        ch.Send("d", new string('x', 50), 0);
        Check(ch.QueueCount == 1 && ch.QueueBytes == 100, "1 件で上限を超えても、最新の 1 件は残す");
        Check(SockJsChannel.MaxRetryDelayMs <= 10000, "再接続の待ち時間は、10 秒まで");

        var ch2 = new SockJsChannel("127.0.0.1", 9, "/api", TestKey, 3, 1024 * 1024);
        for (int i = 1; i <= 5; i++) ch2.Send("m" + i, "m" + i, 0);
        Check(ch2.QueueCount == 3, "件数の上限を超えたら、古いものから捨てる");
    }

    /// <summary>
    /// SockJS の WebSocket の形 (o を送り、["..."] を受け取り、a["ok"] を返す) と、ペアリングの確認 (サーバーの側) を真似た、小さなサーバー。
    /// Received = 確認のあとに受け取ったもの (payload)、All = 受け取ったすべてのテキスト。
    /// </summary>
    sealed class FakeServer : IDisposable
    {
        public readonly int Port;
        public readonly List<string> Received = new List<string>();
        public readonly List<string> All = new List<string>();
        public readonly List<string> Paths = new List<string>();
        readonly HttpListener listener = new HttpListener();
        readonly bool silent;
        readonly string first;
        readonly string mode;
        readonly int proofPort;
        readonly string proofPath;
        /// <summary>
        /// silent: 確認のあと、何も読まない (固まった航海日誌改の真似)。first: 最初に送るフレーム (既定は "o")。
        /// mode: "paired" = 本物と同じ (TestKey で証明し、auth を確認する) / "impostor" = hello に答えるが、キーを知らない /
        /// "echo" = 何にでも a["ok"] と答える (昔の messageflow・ポートを先に使った別のプロセスの真似)
        /// proofPort・proofPath: 証明に入れるポート・受け口を、つながれたものと変える (別のポートの本物の証明を中継された、の真似)。0・null なら、つながれたもの
        /// </summary>
        public FakeServer(bool silent = false, string first = "o", string mode = "paired", int proofPort = 0, string proofPath = null)
        {
            this.silent = silent;
            this.first = first;
            this.mode = mode;
            this.proofPort = proofPort;
            this.proofPath = proofPath;
            var probe = new System.Net.Sockets.TcpListener(IPAddress.Loopback, 0);
            probe.Start();
            Port = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
            listener.Prefixes.Add("http://localhost:" + Port + "/");
            listener.Start();
            Task.Run(() => Accept());
        }

        async Task Accept()
        {
            while (listener.IsListening)
            {
                HttpListenerContext ctx;
                try { ctx = await listener.GetContextAsync(); } catch (Exception) { return; }
                var ignored = Task.Run(() => Serve(ctx));
            }
        }

        async Task Serve(HttpListenerContext ctx)
        {
            try
            {
                var wsc = await ctx.AcceptWebSocketAsync(null);
                var ws = wsc.WebSocket;
                lock (Paths) Paths.Add(ctx.Request.Url.AbsolutePath);
                // 証明に入れる、つながれたポートと受け口 (本物と同じ: /api/000/xxxx/websocket なら /api)
                int boundPort = proofPort != 0 ? proofPort : Port;
                string boundPath = proofPath ?? "/" + ctx.Request.Url.AbsolutePath.Split('/')[1];
                await SendText(ws, first);
                var buf = new byte[1 << 16];
                var sb = new StringBuilder();
                string state = "hello", clientNonce = null, serverNonce = null;
                while (ws.State == WebSocketState.Open)
                {
                    var r = await ws.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None);
                    if (r.MessageType == WebSocketMessageType.Close) break;
                    sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
                    if (!r.EndOfMessage) continue;
                    string[] texts = Json.Deserialize<string[]>(sb.ToString());
                    sb.Clear();
                    foreach (string text in texts)
                    {
                        lock (All) All.Add(text);
                        if (mode == "echo" || state == "authed")
                        {
                            if (mode != "echo") lock (Received) Received.Add(text);
                            await SendText(ws, "a[\"ok\"]");
                            continue;
                        }
                        Dictionary<string, object> d = null;
                        try { d = Json.Deserialize<Dictionary<string, object>>(text); } catch (Exception) { }
                        if (state == "hello" && d != null && "mf-hello".Equals(Value(d, "type")) && Value(d, "nonce") is string)
                        {
                            clientNonce = (string)d["nonce"];
                            serverNonce = Pairing.NewNonce();
                            byte[] proofKey = mode == "impostor" ? OtherKey : TestKey;
                            var reply = new Dictionary<string, object> { { "type", "mf-hello" }, { "v", 1 }, { "nonce", serverNonce },
                                { "proof", Pairing.Encode(Pairing.ServerProof(proofKey, boundPort, boundPath, clientNonce, serverNonce)) } };
                            await SendText(ws, "a" + Json.Serialize(new[] { Json.Serialize(reply) }));
                            state = "auth";
                            continue;
                        }
                        if (state == "auth" && mode == "paired" && d != null && "mf-auth".Equals(Value(d, "type"))
                            && Pairing.FixedTimeEquals(Pairing.DecodeProof(Value(d, "proof") as string), Pairing.ClientProof(TestKey, boundPort, boundPath, serverNonce, clientNonce)))
                        {
                            state = "authed";
                            if (silent) { await Task.Delay(Timeout.Infinite); return; }
                            continue;
                        }
                        // 確認の前に、ほかのものが来た・証明が合わない: 本物と同じく閉じる
                        await ws.CloseAsync(WebSocketCloseStatus.PolicyViolation, "pairing", CancellationToken.None);
                        return;
                    }
                }
            }
            catch (Exception) { }
        }

        static object Value(Dictionary<string, object> d, string name)
        {
            object v;
            return d.TryGetValue(name, out v) ? v : null;
        }

        static Task SendText(WebSocket ws, string text)
        {
            return ws.SendAsync(new ArraySegment<byte>(Encoding.UTF8.GetBytes(text)), WebSocketMessageType.Text, true, CancellationToken.None);
        }

        public int Count { get { lock (Received) return Received.Count; } }
        /// <summary>受け取ったもののうち、hello 以外 (キーを証明できない相手には、1 つも届いてはいけない)</summary>
        public int NonHelloCount
        {
            get
            {
                int n = 0;
                lock (All) foreach (string t in All) if (!t.StartsWith("{\"type\":\"mf-hello\"")) n++;
                return n;
            }
        }
        public void Dispose() { try { listener.Stop(); } catch (Exception) { } }
    }

    static async Task DeliveryTests()
    {
        using (var server = new FakeServer())
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            int openedCount = 0;
            ch.Opened = () => Interlocked.Increment(ref openedCount);
            string big = new string('x', 3 * 1024 * 1024) + "終"; // 3MB (getData くらい)
            ch.Send("1", "one", 0);
            ch.Send("2", big, 0);
            ch.Send("3", "あ\"い\\う\n", 0);
            for (int i = 0; i < 100 && server.Count < 3; i++) await Task.Delay(50);
            Check(server.Count == 3, "つながる前に送った 3 件が、全部届く");
            if (server.Count == 3)
            {
                Check(server.Received[0] == "one", "順番どおり (1)");
                Check(server.Received[1] == big, "3MB の大きなメッセージが、欠けずに届く (2)");
                Check(server.Received[2] == "あ\"い\\う\n", "引用符・改行・日本語が、壊れずに届く (3)");
            }
            lock (server.Paths) Check(server.Paths.Count > 0 && System.Text.RegularExpressions.Regex.IsMatch(server.Paths[0], @"^/api/\d{3}/[0-9a-f]{8}/websocket$"), "つなぐ先のパスが、SockJS の形");
            Check(ch.QueueCount == 0 && ch.QueueBytes == 0, "送り終わったら、送信待ちが空になる");
            Check(openedCount == 1, "つながったときに、Opened が 1 回呼ばれる");
        }

        // 航海日誌改が受け取らなくなったら、時間切れで切って、つなぎ直す
        using (var server = new FakeServer(true))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey, 500, 1L << 30, 500);
            ch.Send("big", new string('x', 32 * 1024 * 1024), 0); // 受け手が読まないと、途中で止まる大きさ
            int paths = 0;
            for (int i = 0; i < 160 && paths < 2; i++) { await Task.Delay(50); lock (server.Paths) paths = server.Paths.Count; }
            Check(paths >= 2, "送るのが止まったら、時間切れで切って、つなぎ直す");
            Check(ch.QueueCount == 1, "時間切れになったものは、捨てずに、送り待ちに残す");
        }

        // 航海日誌改のふりをした相手が、大きすぎるフレームを返したら、つながったことにしない (メモリーを使い切らせない。セキュリティ監査 2026-12-13)
        using (var server = new FakeServer(false, new string('x', SockJsChannel.MaxReceiveBytes + 1)))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            int openedCount = 0;
            ch.Opened = () => Interlocked.Increment(ref openedCount);
            ch.Start();
            int paths = 0;
            for (int i = 0; i < 100 && paths < 1; i++) { await Task.Delay(50); lock (server.Paths) paths = server.Paths.Count; }
            await Task.Delay(500);
            Check(paths >= 1 && openedCount == 0, "大きすぎる最初のフレームを返す相手には、つながったことにしない");
        }

        // 画像の窓口がつながったら、送り済みの一覧を空にする (航海日誌改の再起動のあと、送り直せるように)
        using (var server = new FakeServer())
        {
            ImageTap.ClearSeen();
            ImageTap.MarkSeen("/kcs2/resources/ship/full/0001.png?v=1");
            Check(ImageTap.SeenCount == 1, "画像: 送り済みとして覚える");
            var img = new SockJsChannel("localhost", server.Port, "/image", TestKey);
            img.Opened = ImageTap.ClearSeen;
            img.Start();
            for (int i = 0; i < 100 && ImageTap.SeenCount > 0; i++) await Task.Delay(50);
            Check(ImageTap.SeenCount == 0, "画像: つながったら、送り済みの一覧が空になる");
            Check(ImageTap.MarkSeen("/kcs2/resources/ship/full/0001.png?v=1"), "画像: 同じ画像を、もう一度送れる");
        }
    }

    /// <summary>ペアリング: "o" を返しても、キーを証明できない相手には、hello のほか何も送らない (セキュリティ監査 2026-12-13)。</summary>
    static async Task PairingDeliveryTests(string logDir)
    {
        string log = Path.Combine(logDir, "forward.log");
        // 偽物 ("o" を返し、hello に答えるが、キーを知らない)
        using (var server = new FakeServer(mode: "impostor"))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            int openedCount = 0;
            ch.Opened = () => Interlocked.Increment(ref openedCount);
            ch.Send("port", "api_token=secret1", 0);
            ch.Send("port", "api_token=secret2", 0);
            await WaitHello(server);
            await Task.Delay(500);
            Check(server.All.Count >= 1 && server.NonHelloCount == 0 && server.Count == 0, "偽物: hello のほかは、何も届かない (auth も送らない)");
            Check(ch.QueueCount == 2 && openedCount == 0, "偽物: 送り待ちは、そのまま残る (つながったことにしない)");
            Check(File.ReadAllText(log).Contains("channel /api: pairing key mismatch"), "偽物: forward.log に key mismatch と書く");
        }

        // 何にでも a["ok"] と答える相手 (昔の messageflow・ポートを先に使った別のプロセス)
        using (var server = new FakeServer(mode: "echo"))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            ch.Send("port", "api_token=secret", 0);
            await WaitHello(server);
            await Task.Delay(500);
            Check(server.NonHelloCount == 0 && ch.QueueCount == 1, "a[\"ok\"] と答えるだけの相手: hello のほかは、何も届かない");
        }

        // 別のポートの本物のプラグインの証明を中継された (キーは正しいが、ポートが違う)
        using (var real = new FakeServer())
        using (var server = new FakeServer(proofPort: real.Port))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            ch.Send("port", "api_token=secret", 0);
            await WaitHello(server);
            await Task.Delay(500);
            Check(server.NonHelloCount == 0 && server.Count == 0 && ch.QueueCount == 1, "別のポートの証明を中継されても、auth・payload を送らない");
        }

        // 受け口の違う証明 (/api につないだのに /image の証明)
        using (var server = new FakeServer(proofPath: "/image"))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            ch.Send("port", "api_token=secret", 0);
            await WaitHello(server);
            await Task.Delay(500);
            Check(server.NonHelloCount == 0 && server.Count == 0 && ch.QueueCount == 1, "受け口の違う証明では、auth・payload を送らない");
        }

        // フックのキーが違う (本物の航海日誌改でも、送らない)
        using (var server = new FakeServer())
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", OtherKey);
            ch.Send("port", "api_token=secret", 0);
            await WaitHello(server);
            await Task.Delay(500);
            Check(server.NonHelloCount == 0 && server.Count == 0 && ch.QueueCount == 1, "フックのキーが違う: 本物の相手にも、auth・payload を送らない");
        }

        // キーが未設定: つなぎにいかない (ためるだけ)
        using (var server = new FakeServer())
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", null);
            ch.Send("port", "api_token=secret", 0);
            ch.Start();
            await Task.Delay(500);
            int paths;
            lock (server.Paths) paths = server.Paths.Count;
            Check(paths == 0 && ch.QueueCount == 1, "キーが未設定: つなぎにいかず、送り待ちにためるだけ");
            Check(File.ReadAllText(log).Contains("pairing key not set: /api is not connected"), "キーが未設定: forward.log に書く");
        }

        // 正しいキー: hello と auth は payload に混ざらない
        using (var server = new FakeServer())
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api", TestKey);
            ch.Send("port", "api_token=ok", 0);
            for (int i = 0; i < 100 && server.Count < 1; i++) await Task.Delay(50);
            Check(server.Count == 1 && server.Received[0] == "api_token=ok" && server.All.Count == 3, "正しいキー: hello・auth のあとに、送り待ちが届く");
        }
    }

    static async Task WaitHello(FakeServer server)
    {
        for (int i = 0; i < 100; i++)
        {
            lock (server.All) if (server.All.Count > 0) return;
            await Task.Delay(50);
        }
    }

    static void ResponseJsonTests()
    {
        Check(Hook.ResponseJson(null) == "{}", "null (api_data が無い応答) は、空のオブジェクト");
        Check(Hook.ResponseJson("a\"b") == Json.Serialize("a\"b"), "文字列は、引用符で囲んで、中を逃がす");
        Check(Hook.ResponseJson(true) == "true" && Hook.ResponseJson(false) == "false", "真偽値は、小文字の true / false");
        var saved = System.Threading.Thread.CurrentThread.CurrentCulture;
        System.Threading.Thread.CurrentThread.CurrentCulture = new System.Globalization.CultureInfo("de-DE");
        Check(Hook.ResponseJson(1.5) == "1.5" && Hook.ResponseJson(3.0) == "3", "数値は、小数点がカンマの地域設定でも、JSON の形");
        System.Threading.Thread.CurrentThread.CurrentCulture = saved;
    }

    static void SettingsTests(string logDir)
    {
        var v = Settings.Parse("; comment\r\n# comment\r\n Port = 8891 \r\nimages=0\r\nbroken line\r\n=x\r\n");
        Check(v.Count == 2 && v["port"] == "8891" && v["IMAGES"] == "0", "Parse: 名前=値 を読む (前後の空白・大文字小文字・コメント・壊れた行)");
        int p;
        Check(Settings.TryParsePort("8891", out p) && p == 8891, "ポート: 8891 は正しい");
        Check(!Settings.TryParsePort("0", out p) && !Settings.TryParsePort("65536", out p) && !Settings.TryParsePort("88 90", out p) && !Settings.TryParsePort("", out p), "ポート: 0・65536・数字以外・空は、だめ");
        Check(Settings.FilePath() == Path.Combine(Path.GetDirectoryName(logDir.TrimEnd('\\')), "settings.ini"), "settings.ini は、ログの出力先の 1 つ上");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_PORT", "8892");
        Check(Settings.Port() == 8892, "ポート: 環境変数があれば、それを使う");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_PORT", "abc");
        Check(Settings.Port() == Settings.DefaultPort, "ポート: おかしな値なら、既定の 8890 のまま (0 にならない)");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_PORT", null);
        var kv = Settings.Parse("port=8891\r\nkey=" + TestKeyText + "\r\n");
        Check(kv["key"] == TestKeyText, "Parse: key= の行を読む");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_KEY", TestKeyText);
        byte[] key = Settings.Key();
        Check(key != null && Pairing.FixedTimeEquals(key, TestKey), "キー: 環境変数があれば、それを使う");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_KEY", "secretButWrongShape42");
        Check(Settings.Key() == null, "キー: 形の違う値なら null (つなぎにいかない)");
        Environment.SetEnvironmentVariable("EO_MESSAGEFLOW_KEY", null);
        string logText = File.ReadAllText(Path.Combine(logDir, "forward.log"));
        Check(logText.Contains("invalid pairing key in EO_MESSAGEFLOW_KEY") && !logText.Contains("secretButWrongShape42") && !logText.Contains(TestKeyText), "キー: 形が違うことをログに書く (値は書かない)");
    }

    static void LogRotationTest(string logDir)
    {
        string log = Path.Combine(logDir, "forward.log");
        File.WriteAllText(log, new string('a', 5 * 1024 * 1024 + 10));
        Log.Write("after");
        Check(File.Exists(log + ".1") && new FileInfo(log + ".1").Length > 5 * 1024 * 1024, "大きくなったログは、forward.log.1 に退避される");
        Check(File.ReadAllText(log).Contains("after") && new FileInfo(log).Length < 1000, "新しい forward.log に、続きが書かれる");
    }
}

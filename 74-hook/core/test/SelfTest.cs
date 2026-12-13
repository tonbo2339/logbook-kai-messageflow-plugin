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
        Console.WriteLine("SockJsChannel (送信待ちの上限)");
        QueueLimitTests();
        Console.WriteLine("SockJsChannel (偽のサーバーへの送信)");
        DeliveryTests().Wait();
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

    static void QueueLimitTests()
    {
        // つながらないポート (9 = discard。何も待っていない) へ向けて、送信待ちだけを見る
        // 大きさは、メモリ上のバイト数 (文字数 × 2) で数える
        var ch = new SockJsChannel("127.0.0.1", 9, "/api", 100, 20);
        ch.Send("a", "aaaa", 0);
        ch.Send("b", "bbbb", 0);
        ch.Send("c", "cccc", 0); // 24 > 20: 古い aaaa を捨てる
        Check(ch.QueueCount == 2 && ch.QueueBytes == 16, "大きさの上限 (バイト) を超えたら、古いものから捨てる");
        ch.Send("d", new string('x', 50), 0);
        Check(ch.QueueCount == 1 && ch.QueueBytes == 100, "1 件で上限を超えても、最新の 1 件は残す");
        Check(SockJsChannel.MaxRetryDelayMs <= 10000, "再接続の待ち時間は、10 秒まで");

        var ch2 = new SockJsChannel("127.0.0.1", 9, "/api", 3, 1024 * 1024);
        for (int i = 1; i <= 5; i++) ch2.Send("m" + i, "m" + i, 0);
        Check(ch2.QueueCount == 3, "件数の上限を超えたら、古いものから捨てる");
    }

    /// <summary>SockJS の WebSocket の形 (o を送り、["..."] を受け取り、a["ok"] を返す) を真似た、小さなサーバー。</summary>
    sealed class FakeServer : IDisposable
    {
        public readonly int Port;
        public readonly List<string> Received = new List<string>();
        public readonly List<string> Paths = new List<string>();
        readonly HttpListener listener = new HttpListener();
        readonly bool silent;
        readonly string first;
        /// <summary>silent: つないだあと、何も読まない (固まった航海日誌改の真似)。first: 最初に送るフレーム (既定は "o")。</summary>
        public FakeServer(bool silent = false, string first = "o")
        {
            this.silent = silent;
            this.first = first;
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
                await ws.SendAsync(new ArraySegment<byte>(Encoding.UTF8.GetBytes(first)), WebSocketMessageType.Text, true, CancellationToken.None);
                if (silent) { await Task.Delay(Timeout.Infinite); return; }
                var buf = new byte[1 << 16];
                var sb = new StringBuilder();
                while (ws.State == WebSocketState.Open)
                {
                    var r = await ws.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None);
                    if (r.MessageType == WebSocketMessageType.Close) break;
                    sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
                    if (!r.EndOfMessage) continue;
                    foreach (string text in Json.Deserialize<string[]>(sb.ToString()))
                        lock (Received) Received.Add(text);
                    sb.Clear();
                    await ws.SendAsync(new ArraySegment<byte>(Encoding.UTF8.GetBytes("a[\"ok\"]")), WebSocketMessageType.Text, true, CancellationToken.None);
                }
            }
            catch (Exception) { }
        }

        public int Count { get { lock (Received) return Received.Count; } }
        public void Dispose() { try { listener.Stop(); } catch (Exception) { } }
    }

    static async Task DeliveryTests()
    {
        using (var server = new FakeServer())
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api");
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
            var ch = new SockJsChannel("localhost", server.Port, "/api", 500, 1L << 30, 500);
            ch.Send("big", new string('x', 32 * 1024 * 1024), 0); // 受け手が読まないと、途中で止まる大きさ
            int paths = 0;
            for (int i = 0; i < 160 && paths < 2; i++) { await Task.Delay(50); lock (server.Paths) paths = server.Paths.Count; }
            Check(paths >= 2, "送るのが止まったら、時間切れで切って、つなぎ直す");
            Check(ch.QueueCount == 1, "時間切れになったものは、捨てずに、送り待ちに残す");
        }

        // 航海日誌改のふりをした相手が、大きすぎるフレームを返したら、つながったことにしない (メモリーを使い切らせない。セキュリティ監査 2026-12-13)
        using (var server = new FakeServer(false, new string('x', SockJsChannel.MaxReceiveBytes + 1)))
        {
            var ch = new SockJsChannel("localhost", server.Port, "/api");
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
            var img = new SockJsChannel("localhost", server.Port, "/image");
            img.Opened = ImageTap.ClearSeen;
            img.Start();
            for (int i = 0; i < 100 && ImageTap.SeenCount > 0; i++) await Task.Delay(50);
            Check(ImageTap.SeenCount == 0, "画像: つながったら、送り済みの一覧が空になる");
            Check(ImageTap.MarkSeen("/kcs2/resources/ship/full/0001.png?v=1"), "画像: 同じ画像を、もう一度送れる");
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

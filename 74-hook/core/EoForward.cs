// 七四式電子観測儀 (iwakawa 版 = .NET Framework 4.8 / EN 版 = .NET 10) の APIObserver の公開イベントを購読して、
// 来た API (リクエスト + 応答) と、画像・json を、航海日誌改の messageflow (SockJS の WebSocket) へ送る。
// 観測儀のファイルは書き換えない。観測儀の中で動くので、例外は必ず受け止めて、観測儀には投げない。
//
// 1 つの DLL で、両方の版に対応する:
//  - 観測儀の DLL は、型として参照しない (名前で探す = リフレクション / dynamic)。
//  - JSON は自前で組み立てる (System.Web.Extensions は .NET 10 に無い)。
//  - iwakawa 版: EoLauncher.exe が AppDomain に読み込む (EoForward.Hook)。
//  - EN 版: 環境変数 DOTNET_STARTUP_HOOKS で、起動時に読み込ませる (StartupHook.Initialize)。
// C# 5 (.NET Framework 付属の csc.exe v4.0.30319) でコンパイルできる書き方にしている。
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq.Expressions;
using System.Net.WebSockets;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

/// <summary>.NET (Core) の起動フック。DOTNET_STARTUP_HOOKS で指定した DLL の、この型の Initialize が、観測儀の Main より先に呼ばれる。</summary>
internal class StartupHook
{
    public static void Initialize()
    {
        try
        {
            // 内蔵ブラウザ (EOBrowser.exe) にも環境変数が引き継がれるので、本体のときだけ動かす
            string name = Process.GetCurrentProcess().ProcessName;
            if (!name.Equals("ElectronicObserver", StringComparison.OrdinalIgnoreCase)) return;
            new EoForward.Hook();
        }
        catch (Exception) { }
    }
}

namespace EoForward
{
    /// <summary>JSON を組み立てるだけの、小さな道具。</summary>
    static class J
    {
        public static string Q(string s)
        {
            if (s == null) return "\"\"";
            var sb = new StringBuilder(s.Length + 16);
            sb.Append('"');
            foreach (char c in s)
            {
                switch (c)
                {
                    case '"': sb.Append("\\\""); break;
                    case '\\': sb.Append("\\\\"); break;
                    case '\n': sb.Append("\\n"); break;
                    case '\r': sb.Append("\\r"); break;
                    case '\t': sb.Append("\\t"); break;
                    default:
                        if (c < 0x20) sb.Append("\\u").Append(((int)c).ToString("x4"));
                        else sb.Append(c);
                        break;
                }
            }
            return sb.Append('"').ToString();
        }

        /// <summary>messageflow へ送る、1 件ぶんの JSON (元の拡張機能と同じ形)。</summary>
        public static string Payload(string method, string encoding, string uri, string queryString, string postData, string responseBody)
        {
            return "{\"method\":" + Q(method) + ",\"encoding\":" + Q(encoding) + ",\"uri\":" + Q(uri)
                + ",\"queryString\":" + Q(queryString) + ",\"queryParams\":{},\"postData\":" + Q(postData)
                + ",\"responseBody\":" + Q(responseBody) + "}";
        }
    }

    /// <summary>時間を測る小さな道具 (遅れをログに書くため)。</summary>
    static class Clock
    {
        public static long Now() { return Stopwatch.GetTimestamp(); }
        public static double ElapsedMs(long t0) { return (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency; }
    }

    /// <summary>messageflow の 1 つの受け口 (/api など) へつなぐ、SockJS の WebSocket の窓口。つながるまでの分は溜める。</summary>
    sealed class SockJsChannel
    {
        sealed class Item { public string Text; public string Name; public long T0; }

        readonly string path, host;
        readonly int port;
        readonly object gate = new object();
        readonly LinkedList<Item> queue = new LinkedList<Item>();
        readonly AutoResetEvent signal = new AutoResetEvent(false);
        readonly Random rnd = new Random();
        readonly int maxQueue;
        readonly long maxBytes;
        readonly int sendTimeoutMs;
        long queueBytes; // 送り待ちの大きさ (メモリ上のバイト数 = 文字数 × 2。C# の文字列は UTF-16)
        Thread thread;

        /// <summary>つながるたびに (つなぎ直しも) 呼ぶ。読み取り用のスレッドとは別の、送るスレッドから呼ぶ。</summary>
        public Action Opened;

        /// <summary>読み取り用のスレッドが、切れたことを、送るスレッドへ知らせる合図 (スレッド間で、必ず最新の値を読む)。</summary>
        sealed class Link { public volatile bool Dead; }

        /// <summary>再接続までの待ち時間の上限。つなぐ先は同じ PC (localhost) なので、短くても負担は無い。航海日誌改をあとから起動しても、すぐつながる。</summary>
        internal const int MaxRetryDelayMs = 10000;
        /// <summary>再接続までの、最初の待ち時間。切れるたびに倍にして、MaxRetryDelayMs まで延ばす。</summary>
        const int InitialRetryDelayMs = 3000;

        // 件数だけでなく、大きさ (バイト) にも上限をつける (画像は 1 件が数 MB。つながらないまま数百件ためると、メモリを食う)
        // sendTimeoutMs: 1 件を送るのに、これより長くかかったら (航海日誌改が固まったなど)、切って、つなぎ直す
        public SockJsChannel(string host, int port, string path, int maxQueue = 500, long maxBytes = 64L * 1024 * 1024, int sendTimeoutMs = 30000)
        {
            this.host = host; this.port = port; this.path = path; this.maxQueue = maxQueue; this.maxBytes = maxBytes; this.sendTimeoutMs = sendTimeoutMs;
        }

        static long SizeOf(string text) { return (long)text.Length * 2; }

        // テスト用
        internal int QueueCount { get { lock (gate) return queue.Count; } }
        internal long QueueBytes { get { lock (gate) return queueBytes; } }

        /// <summary>つなぎにいく (送るものが無くても、つながっているか分かるように)。</summary>
        public void Start()
        {
            lock (gate)
            {
                if (thread == null)
                {
                    thread = new Thread(Loop) { IsBackground = true, Name = "EoForward-" + path };
                    thread.Start();
                }
            }
        }

        public void Send(string name, string text, long t0)
        {
            lock (gate)
            {
                queue.AddLast(new Item { Text = text, Name = name, T0 = t0 });
                queueBytes += SizeOf(text);
                // 古いものから捨てる (つながらないまま溜め込まない)。最新の 1 件は、大きくても残す
                while (queue.Count > 1 && (queue.Count > maxQueue || queueBytes > maxBytes))
                {
                    queueBytes -= SizeOf(queue.First.Value.Text);
                    queue.RemoveFirst();
                }
            }
            Start();
            signal.Set();
        }

        /// <summary>受け取る 1 つのメッセージの大きさの上限。航海日誌改が返すのは "o"・"h"・"a[\"ok\"]"・"c[...]" だけで、どれも数十バイト。
        /// (航海日誌改のふりをした別のプロセスが大きな応答を返し続けても、観測儀のメモリーを使い切らせない。セキュリティ監査 2026-12-13)</summary>
        internal const int MaxReceiveBytes = 64 * 1024;
        /// <summary>つなぐときと、最初の "o" を待つ時間の上限。</summary>
        internal const int ConnectTimeoutMs = 10000;

        static string ReceiveText(WebSocket ws)
        {
            return ReceiveText(ws, CancellationToken.None);
        }

        static string ReceiveText(WebSocket ws, CancellationToken cancel)
        {
            var buf = new byte[8192];
            var sb = new StringBuilder();
            int total = 0;
            while (true)
            {
                var r = ws.ReceiveAsync(new ArraySegment<byte>(buf), cancel).Result;
                if (r.MessageType == WebSocketMessageType.Close) return null;
                total += r.Count;
                if (total > MaxReceiveBytes) throw new IOException("too large frame");
                sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
                if (r.EndOfMessage) return sb.ToString();
            }
        }

        void Loop()
        {
            int delay = InitialRetryDelayMs;
            while (true)
            {
                try
                {
                    using (var ws = new ClientWebSocket())
                    {
                        Connect(ws);
                        delay = InitialRetryDelayMs;
                        Log.Write("open " + path);
                        var opened = Opened;
                        if (opened != null) { try { opened(); } catch (Exception) { } }
                        Pump(ws);
                    }
                }
                catch (Exception e)
                {
                    Log.Write("channel " + path + ": " + (e.InnerException ?? e).Message);
                }
                Thread.Sleep(delay);
                delay = Math.Min(delay * 2, MaxRetryDelayMs);
            }
        }

        /// <summary>SockJS の WebSocket の形 (/{server}/{session}/websocket) でつなぎ、最初の "o" を待つ。</summary>
        void Connect(ClientWebSocket ws)
        {
            string server = rnd.Next(1000).ToString("D3");
            string session = Guid.NewGuid().ToString("N").Substring(0, 8);
            var uri = new Uri("ws://" + host + ":" + port + path + "/" + server + "/" + session + "/websocket");
            // つなぐのと最初の "o" を、時間の上限つきで待つ (相手が答えないまま止まっても、つなぎ直しへ戻る)
            using (var cts = new CancellationTokenSource(ConnectTimeoutMs))
            {
                ws.ConnectAsync(uri, cts.Token).Wait();
                if (ReceiveText(ws, cts.Token) != "o") throw new IOException("unexpected first frame");
            }
        }

        /// <summary>つながっている間、送り待ちを先頭から送る。切れたら (または送信が時間切れになったら) 戻る。</summary>
        void Pump(ClientWebSocket ws)
        {
            var link = new Link();
            var reader = new Thread(() =>
            {
                try
                {
                    while (ws.State == WebSocketState.Open)
                    {
                        string s = ReceiveText(ws);
                        if (s == null || s.StartsWith("c")) break;
                    }
                }
                catch (Exception) { }
                link.Dead = true;
                signal.Set();
            }) { IsBackground = true };
            reader.Start();

            while (!link.Dead && ws.State == WebSocketState.Open)
            {
                Item item = null;
                lock (gate) { if (queue.Count > 0) item = queue.First.Value; }
                if (item == null) { signal.WaitOne(5000); continue; }
                var frame = Encoding.UTF8.GetBytes("[" + J.Q(item.Text) + "]");
                var sending = ws.SendAsync(new ArraySegment<byte>(frame), WebSocketMessageType.Text, true, CancellationToken.None);
                if (!sending.Wait(sendTimeoutMs))
                {
                    ws.Abort(); // 止まった送信も、読み取り用のスレッドも、これで終わる
                    throw new IOException("send timeout (" + sendTimeoutMs + " ms): " + item.Name);
                }
                lock (gate)
                {
                    // 送っている間に、上限で捨てられていなければ、取り除く
                    if (queue.Count > 0 && queue.First.Value == item)
                    {
                        queue.RemoveFirst();
                        queueBytes -= SizeOf(item.Text);
                    }
                }
                Log.Write("sent " + item.Name + " " + frame.Length + "B  event->sent " + Clock.ElapsedMs(item.T0).ToString("F1") + "ms");
            }
        }
    }

    /// <summary>
    /// 設定。環境変数があれば環境変数、なければ 74-hook\settings.ini (change-port.bat が書く)、どちらもなければ既定値。
    /// settings.ini は「名前=値」の行 (port=8891、images=0)。; か # で始まる行は読み飛ばす。
    /// </summary>
    static class Settings
    {
        public const int DefaultPort = 8890;
        static Dictionary<string, string> file;

        /// <summary>settings.ini の場所。ログの出力先 (74-hook\core) の 1 つ上。</summary>
        public static string FilePath()
        {
            string dir = (Environment.GetEnvironmentVariable("EO_HOOK_DIR") ?? Path.GetDirectoryName(typeof(Settings).Assembly.Location)).TrimEnd('\\');
            return Path.Combine(Path.GetDirectoryName(dir) ?? dir, "settings.ini");
        }

        public static Dictionary<string, string> Parse(string text)
        {
            var values = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            foreach (string raw in (text ?? "").Split('\n'))
            {
                string line = raw.Trim();
                if (line.Length == 0 || line[0] == ';' || line[0] == '#') continue;
                int eq = line.IndexOf('=');
                if (eq <= 0) continue;
                values[line.Substring(0, eq).Trim()] = line.Substring(eq + 1).Trim();
            }
            return values;
        }

        /// <summary>1〜65535 の整数なら true。</summary>
        public static bool TryParsePort(string text, out int port)
        {
            return int.TryParse((text ?? "").Trim(), out port) && port >= 1 && port <= 65535;
        }

        /// <summary>値と、どこから読んだか (ログ用)。環境変数 → settings.ini の順。どちらにもなければ null。</summary>
        public static string Get(string envName, string key, out string source)
        {
            string env = Environment.GetEnvironmentVariable(envName);
            if (!string.IsNullOrEmpty(env)) { source = envName; return env; }
            if (file == null)
            {
                file = new Dictionary<string, string>();
                try { if (File.Exists(FilePath())) file = Parse(File.ReadAllText(FilePath())); }
                catch (Exception e) { Log.Write("settings.ini: cannot read (" + e.Message + ")"); }
            }
            string value;
            source = "settings.ini";
            return file.TryGetValue(key, out value) ? value : null;
        }

        /// <summary>送り先のポート。おかしな値なら、既定値のまま (ログに書く)。</summary>
        public static int Port()
        {
            string source;
            string text = Get("EO_MESSAGEFLOW_PORT", "port", out source);
            if (text == null) return DefaultPort;
            int port;
            if (TryParsePort(text, out port)) return port;
            Log.Write("invalid port \"" + text + "\" in " + source + " (use " + DefaultPort + ")");
            return DefaultPort;
        }

        /// <summary>画像・json も送るか (images=0 / EO_FORWARD_IMAGES=0 で、送らない)。</summary>
        public static bool Images()
        {
            string source;
            return Get("EO_FORWARD_IMAGES", "images", out source) != "0";
        }
    }

    static class Log
    {
        const long MaxBytes = 5 * 1024 * 1024;
        static readonly object Gate = new object();
        static string path;
        public static void Write(string line)
        {
            try
            {
                lock (Gate)
                {
                    if (path == null) path = Path.Combine(Environment.GetEnvironmentVariable("EO_HOOK_DIR") ?? Path.GetDirectoryName(typeof(Log).Assembly.Location), "forward.log");
                    var info = new FileInfo(path);
                    if (info.Exists && info.Length > MaxBytes)
                    {
                        string old = path + ".1";
                        if (File.Exists(old)) File.Delete(old);
                        File.Move(path, old); // 古いほうは 1 世代だけ残す
                    }
                    File.AppendAllText(path, DateTime.Now.ToString("HH:mm:ss.fff") + " " + line + "\r\n", Encoding.UTF8);
                }
            }
            catch (Exception) { }
        }
    }

    /// <summary>
    /// 画像・json (/kcs2/...) を、観測儀の中のプロキシ (Titanium) の BeforeResponse で、本文を読んで (観測儀が API でやっているのと同じ) 送る。
    /// 対象の画像だけ読む。OnResponseBodyWrite (流れの途中を読む方式) は、購読するだけでブラウザの読み込みが止まったので使わない。
    /// Titanium の型は参照せず、dynamic で扱う。
    /// </summary>
    static class ImageTap
    {
        // 航海日誌改の ImageListener が受け取る場所だけ (Chrome 版・Firefox 版の拡張と同じ)
        static readonly Regex Resource = new Regex(@"/kcs2/(resources/(ship|map|gauge)|img/(common|duty|sally))/");
        static readonly HashSet<string> seen = new HashSet<string>();
        static SockJsChannel image, imageJson;

        /// <summary>送り先 (/image と /imageJson) を作る。つながる (つなぎ直す) たびに、送り済みの一覧を空にする。</summary>
        public static void Init(string host, int port)
        {
            // 画像は base64 の文字列で、すぐ膨らむので、送り待ちを小さめにする (航海日誌改なしで使っても、メモリを食いすぎない)
            image = new SockJsChannel(host, port, "/image", 500, 32L * 1024 * 1024) { Opened = ClearSeen };
            imageJson = new SockJsChannel(host, port, "/imageJson", 500, 16L * 1024 * 1024) { Opened = ClearSeen };
        }

        /// <summary>対象の画像・json だけ、本文を読んで、すぐ送る。e は SessionEventArgs (dynamic で読む)。</summary>
        public static async Task OnBeforeResponseRead(object sender, object e)
        {
            string key = null;
            try
            {
                dynamic ev = e;
                string url = ev.HttpClient.Request.Url;
                int status = ev.HttpClient.Response.StatusCode;
                if (url == null || !Resource.IsMatch(url) || status != 200) return;
                var uri = new Uri(url);
                // 艦これのサーバーの画像・json だけ (観測儀のプロキシを通る、ほかのサイトの /kcs2/ は送らない。拡張機能と同じ決まり)
                if (!uri.Host.EndsWith(".kancolle-server.com", StringComparison.OrdinalIgnoreCase)) return;
                key = uri.AbsolutePath + uri.Query;
                lock (seen)
                {
                    if (seen.Count >= 50000) seen.Clear();
                    if (!seen.Add(key)) { key = null; return; }
                }
                long t0 = Clock.Now();
                byte[] bytes = await ev.GetResponseBody(); // 展開済みの本文
                double read = Clock.ElapsedMs(t0);
                if (bytes == null || bytes.Length == 0) { Forget(key); return; }
                bool isJson = uri.AbsolutePath.EndsWith(".json");
                string text = J.Payload("GET", isJson ? "" : "base64", uri.AbsolutePath, uri.Query, "",
                    isJson ? Encoding.UTF8.GetString(bytes) : Convert.ToBase64String(bytes));
                Log.Write("image " + uri.AbsolutePath + " " + bytes.Length + "B read " + read.ToString("F1") + "ms");
                (isJson ? imageJson : image).Send(uri.AbsolutePath, text, t0);
            }
            catch (Exception ex)
            {
                Log.Write("ImageTap read error: " + ex.Message);
                Forget(key); // 取れなかったので、次に読み込まれたときに、取り直す
            }
        }

        static void Forget(string key)
        {
            if (key == null) return;
            lock (seen) seen.Remove(key);
        }

        /// <summary>
        /// 送り済みの一覧を空にする。画像・json の窓口が、つながる (つなぎ直す) たびに呼ぶ。
        /// 航海日誌改を再起動したときや、つながらない間に送り待ちから捨てた分を、次に読み込まれたときに、送り直すため。
        /// </summary>
        internal static void ClearSeen()
        {
            lock (seen) seen.Clear();
        }

        // テスト用
        internal static int SeenCount { get { lock (seen) return seen.Count; } }
        internal static bool MarkSeen(string key) { lock (seen) return seen.Add(key); }

        /// <summary>proxy.BeforeResponse (AsyncEventHandler&lt;SessionEventArgs&gt;) に、OnBeforeResponseRead を登録する。</summary>
        public static void Subscribe(object proxy)
        {
            var ev = proxy.GetType().GetEvent("BeforeResponse");
            if (ev == null) { Log.Write("BeforeResponse not found (images are not forwarded)"); return; }
            Type handlerType = ev.EventHandlerType;
            var ps = handlerType.GetMethod("Invoke").GetParameters();
            var p0 = Expression.Parameter(ps[0].ParameterType, "sender");
            var p1 = Expression.Parameter(ps[1].ParameterType, "e");
            var call = Expression.Call(typeof(ImageTap).GetMethod("OnBeforeResponseRead"), p0, Expression.Convert(p1, typeof(object)));
            var handler = Expression.Lambda(handlerType, call, p0, p1).Compile();
            ev.AddEventHandler(proxy, handler);
            Log.Write("subscribed: proxy BeforeResponse (read body of images)");
        }
    }

    public class Hook : MarshalByRefObject
    {
        /// <summary>応答を待っているリクエストの本文。応答が来なかったもの (エラーなど) が、あとの応答に混ざらないよう、時刻を持つ。</summary>
        sealed class Pending { public string Post; public long Ticks; }
        static readonly Dictionary<string, Queue<Pending>> pendingRequests = new Dictionary<string, Queue<Pending>>();
        static readonly TimeSpan PendingLifetime = TimeSpan.FromSeconds(60);
        static SockJsChannel api;

        public Hook()
        {
            int port = Settings.Port();
            api = new SockJsChannel("127.0.0.1", port, "/api"); // localhost ではなく番号で (::1 を別のプロセスが先に使っていても、そちらへ送らない)
            ImageTap.Init("127.0.0.1", port);
            Log.Write("hook loaded (" + Environment.Version + "), messageflow port " + port);
            api.Start();
            var t = new Thread(Run) { IsBackground = true, Name = "EoForward" };
            t.Start();
        }

        /// <summary>
        /// 観測儀の窓 (どれか 1 つ) が、画面に出ているか。
        /// EN 版は、起動してすぐ、読み込み中の小さな窓を出すので、これだけでは「起動処理が終わった」とは言えない (予備の条件にだけ使う)。
        /// </summary>
        static bool MainWindowShown()
        {
            using (var p = Process.GetCurrentProcess()) return p.MainWindowHandle != IntPtr.Zero;
        }

        /// <summary>
        /// この観測儀が、内蔵ブラウザ (EOBrowser.exe) を起動したか (この観測儀より、あとに起動した EOBrowser.exe があるか)。
        /// 観測儀は、APIObserver.Instance.Start (プロキシの開始) のあとに、内蔵ブラウザを起動する
        /// (iwakawa 版 FormMain.cs、EN 版 FormMainViewModel.cs。ブラウザは、そのプロキシのポートを使う)。
        /// </summary>
        static bool BrowserStarted(DateTime since)
        {
            foreach (var p in Process.GetProcessesByName("EOBrowser"))
            {
                try { if (p.StartTime >= since) return true; }
                catch (Exception) { }
                finally { p.Dispose(); }
            }
            return false;
        }

        static DateTime SelfStartTime()
        {
            try { using (var p = Process.GetCurrentProcess()) return p.StartTime; }
            catch (Exception) { return DateTime.Now; }
        }

        const int PollMs = 100;
        const int MaxWaitPolls = 6000;         // 最大 10 分待つ (初回は、証明書の「セキュリティ警告」に答えるまで、先へ進まない)
        const int WindowFallbackPolls = 600;   // 内蔵ブラウザが起動しなくても、窓が出てから 60 秒たったら読みにいく

        /// <summary>
        /// APIObserver.Instance は、最初に読んだときに中身 (プロキシ・証明書の確認など) が作られる。フックが先に読むと、
        /// 観測儀の起動処理より前に、フックのスレッドで作ってしまうので、観測儀が自分で作って開始するまで待ってから購読する。
        /// 合図は、内蔵ブラウザの起動。内蔵ブラウザを使わない設定のために、窓が出てから 60 秒たっても、読みにいく。
        /// </summary>
        static void Run()
        {
            try
            {
                DateTime self = SelfStartTime();
                int windowPolls = 0;
                bool everReady = false;
                for (int i = 0; i < MaxWaitPolls; i++)
                {
                    if (MainWindowShown()) windowPolls++;
                    bool browser = BrowserStarted(self);
                    if (browser || windowPolls >= WindowFallbackPolls)
                    {
                        everReady = true;
                        Type type;
                        object instance;
                        if (TryFindObserver(out type, out instance))
                        {
                            Log.Write(browser ? "ready: EOBrowser started" : "ready: 60 s after the window (EOBrowser not found)");
                            SubscribeAll(type, instance);
                            return;
                        }
                    }
                    Thread.Sleep(PollMs);
                }
                Log.Write(everReady ? "APIObserver not found (timeout)" : "observer not ready (timeout)");
            }
            catch (Exception e) { Log.Write("error: " + e); }
        }

        /// <summary>読み込まれたアセンブリから APIObserver の型を探し、Instance を読む。まだ無ければ false。</summary>
        static bool TryFindObserver(out Type type, out object instance)
        {
            type = null;
            instance = null;
            foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
            {
                type = asm.GetType("ElectronicObserver.Observer.APIObserver", false);
                if (type != null) break;
            }
            if (type == null) return false;
            try
            {
                var prop = type.GetProperty("Instance", BindingFlags.Public | BindingFlags.Static);
                instance = prop == null ? null : prop.GetValue(null, null);
            }
            catch (Exception) { instance = null; } // 型の初期化の途中のことがある。もう少し待つ
            return instance != null;
        }

        static void SubscribeAll(Type type, object instance)
        {
            Subscribe(type, instance, "RequestReceived", "OnRequest");
            Subscribe(type, instance, "ResponseReceived", "OnResponse");
            if (Settings.Images()) SubscribeImages(type, instance);
            else Log.Write("images disabled (images=0 / EO_FORWARD_IMAGES=0)");
        }

        static void SubscribeImages(Type type, object instance)
        {
            try
            {
                var prop = type.GetProperty("Proxy", BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance);
                var proxy = prop == null ? null : prop.GetValue(instance, null);
                if (proxy == null) { Log.Write("Proxy not found (images are not forwarded)"); return; }
                ImageTap.Subscribe(proxy);
            }
            catch (Exception e) { Log.Write("SubscribeImages error: " + e); }
        }

        static void Subscribe(Type type, object instance, string eventName, string methodName)
        {
            var ev = type.GetEvent(eventName);
            if (ev == null) { Log.Write("event not found: " + eventName); return; }
            var method = typeof(Hook).GetMethod(methodName, BindingFlags.NonPublic | BindingFlags.Static);
            ev.AddEventHandler(instance, Delegate.CreateDelegate(ev.EventHandlerType, method));
            Log.Write("subscribed: " + eventName);
        }

        static string ToPostData(object data)
        {
            var dict = data as IDictionary<string, string>;
            if (dict == null) return "";
            var sb = new StringBuilder();
            foreach (var kv in dict)
            {
                if (sb.Length > 0) sb.Append('&');
                sb.Append(Uri.EscapeDataString(kv.Key)).Append('=').Append(Uri.EscapeDataString(kv.Value ?? ""));
            }
            return sb.ToString();
        }

        /// <summary>
        /// 観測儀が ResponseReceived に渡す値を、JSON の文字列にする。
        /// ふつうは DynaJson の JsonObject (ToString が JSON になる) だが、api_data が文字列・数値・真偽値だけのときは、
        /// その値そのもの (string / double / bool) が渡るので、ToString では JSON にならない。api_data が無い応答は null。
        /// </summary>
        internal static string ResponseJson(object data)
        {
            if (data == null) return "{}";
            if (data is string) return J.Q((string)data);
            if (data is bool) return (bool)data ? "true" : "false";
            if (data is double) return ((double)data).ToString("R", CultureInfo.InvariantCulture);
            return data.ToString();
        }

        static void OnRequest(string apiname, object data)
        {
            try
            {
                string post = ToPostData(data);
                lock (pendingRequests)
                {
                    Queue<Pending> q;
                    if (!pendingRequests.TryGetValue(apiname, out q)) pendingRequests[apiname] = q = new Queue<Pending>();
                    q.Enqueue(new Pending { Post = post, Ticks = Clock.Now() });
                    while (q.Count > 20) q.Dequeue();
                }
            }
            catch (Exception e) { Log.Write("OnRequest error: " + e.Message); }
        }

        static void OnResponse(string apiname, object data)
        {
            try
            {
                long t0 = Clock.Now();
                string post = "";
                lock (pendingRequests)
                {
                    Queue<Pending> q;
                    if (pendingRequests.TryGetValue(apiname, out q))
                    {
                        // 古すぎるもの (応答が来なかったリクエスト) は捨てて、残りのうち、いちばん古いものを使う
                        long limit = (long)(PendingLifetime.TotalSeconds * Stopwatch.Frequency);
                        while (q.Count > 0 && t0 - q.Peek().Ticks > limit) q.Dequeue();
                        if (q.Count > 0) post = q.Dequeue().Post;
                    }
                }
                string body = ResponseJson(data);
                // ship2 などは、api_data ではなく、全体 (api_result を含む) が渡ってくる
                string svdata = body.StartsWith("{\"api_result\"")
                    ? "svdata=" + body
                    : "svdata={\"api_result\":1,\"api_result_msg\":\"\\u6210\\u529f\",\"api_data\":" + body + "}";
                string text = J.Payload("POST", "", "/kcsapi/" + apiname, "", post, svdata);
                double prep = Clock.ElapsedMs(t0);
                Log.Write("event " + apiname + " build " + prep.ToString("F1") + "ms");
                api.Send(apiname, text, t0);
            }
            catch (Exception e) { Log.Write("OnResponse error: " + e.Message); }
        }
    }
}

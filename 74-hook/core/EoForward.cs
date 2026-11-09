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
        readonly int maxQueue, maxBytes;
        long queueBytes;
        Thread thread;

        /// <summary>読み取り用のスレッドが、切れたことを、送るスレッドへ知らせる合図 (スレッド間で、必ず最新の値を読む)。</summary>
        sealed class Link { public volatile bool Dead; }

        // 件数だけでなく、大きさにも上限をつける (画像は 1 件が数 MB。つながらないまま数百件ためると、メモリを食う)
        public SockJsChannel(string host, int port, string path, int maxQueue = 500, int maxBytes = 64 * 1024 * 1024)
        {
            this.host = host; this.port = port; this.path = path; this.maxQueue = maxQueue; this.maxBytes = maxBytes;
        }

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
                queueBytes += text.Length;
                // 古いものから捨てる (つながらないまま溜め込まない)。最新の 1 件は、大きくても残す
                while (queue.Count > 1 && (queue.Count > maxQueue || queueBytes > maxBytes))
                {
                    queueBytes -= queue.First.Value.Text.Length;
                    queue.RemoveFirst();
                }
            }
            Start();
            signal.Set();
        }

        static string ReceiveText(WebSocket ws)
        {
            var buf = new byte[8192];
            var sb = new StringBuilder();
            while (true)
            {
                var r = ws.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None).Result;
                if (r.MessageType == WebSocketMessageType.Close) return null;
                sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
                if (r.EndOfMessage) return sb.ToString();
            }
        }

        void Loop()
        {
            int delay = 3000;
            while (true)
            {
                try
                {
                    using (var ws = new ClientWebSocket())
                    {
                        string server = rnd.Next(1000).ToString("D3");
                        string session = Guid.NewGuid().ToString("N").Substring(0, 8);
                        var uri = new Uri("ws://" + host + ":" + port + path + "/" + server + "/" + session + "/websocket");
                        ws.ConnectAsync(uri, CancellationToken.None).Wait();
                        if (ReceiveText(ws) != "o") throw new IOException("unexpected first frame");
                        delay = 3000;
                        Log.Write("open " + path);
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
                            ws.SendAsync(new ArraySegment<byte>(frame), WebSocketMessageType.Text, true, CancellationToken.None).Wait();
                            lock (gate)
                            {
                                if (queue.Count > 0 && queue.First.Value == item)
                                {
                                    queue.RemoveFirst();
                                    queueBytes -= item.Text.Length;
                                }
                            }
                            double ms = (Stopwatch.GetTimestamp() - item.T0) * 1000.0 / Stopwatch.Frequency;
                            Log.Write("sent " + item.Name + " " + frame.Length + "B  event->sent " + ms.ToString("F1") + "ms");
                        }
                    }
                }
                catch (Exception e)
                {
                    Log.Write("channel " + path + ": " + (e.InnerException ?? e).Message);
                }
                Thread.Sleep(delay);
                delay = Math.Min(delay * 2, 60000);
            }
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
        public static SockJsChannel Image, ImageJson;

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
                key = uri.AbsolutePath + uri.Query;
                lock (seen)
                {
                    if (seen.Count >= 50000) seen.Clear();
                    if (!seen.Add(key)) { key = null; return; }
                }
                long t0 = Stopwatch.GetTimestamp();
                byte[] bytes = await ev.GetResponseBody(); // 展開済みの本文
                double read = (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency;
                if (bytes == null || bytes.Length == 0) { Forget(key); return; }
                bool isJson = uri.AbsolutePath.EndsWith(".json");
                string text = J.Payload("GET", isJson ? "" : "base64", uri.AbsolutePath, uri.Query, "",
                    isJson ? Encoding.UTF8.GetString(bytes) : Convert.ToBase64String(bytes));
                Log.Write("image " + uri.AbsolutePath + " " + bytes.Length + "B read " + read.ToString("F1") + "ms");
                (isJson ? ImageJson : Image).Send(uri.AbsolutePath, text, t0);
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
            int port = 8890;
            string env = Environment.GetEnvironmentVariable("EO_MESSAGEFLOW_PORT");
            if (!string.IsNullOrEmpty(env)) int.TryParse(env, out port);
            api = new SockJsChannel("localhost", port, "/api");
            ImageTap.Image = new SockJsChannel("localhost", port, "/image");
            ImageTap.ImageJson = new SockJsChannel("localhost", port, "/imageJson");
            Log.Write("hook loaded (" + Environment.Version + "), messageflow port " + port);
            api.Start();
            var t = new Thread(Run) { IsBackground = true, Name = "EoForward" };
            t.Start();
        }

        static void Run()
        {
            try
            {
                for (int i = 0; i < 1200; i++) // 最大 120 秒待つ
                {
                    object instance = null;
                    Type type = null;
                    foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
                    {
                        type = asm.GetType("ElectronicObserver.Observer.APIObserver", false);
                        if (type != null) break;
                    }
                    if (type != null)
                    {
                        try
                        {
                            var prop = type.GetProperty("Instance", BindingFlags.Public | BindingFlags.Static);
                            instance = prop == null ? null : prop.GetValue(null, null);
                        }
                        catch (Exception) { instance = null; } // 型の初期化の途中のことがある。もう少し待つ
                    }
                    if (instance != null)
                    {
                        Subscribe(type, instance, "RequestReceived", "OnRequest");
                        Subscribe(type, instance, "ResponseReceived", "OnResponse");
                        if (Environment.GetEnvironmentVariable("EO_FORWARD_IMAGES") != "0") SubscribeImages(type, instance);
                        else Log.Write("images disabled (EO_FORWARD_IMAGES=0)");
                        return;
                    }
                    Thread.Sleep(100);
                }
                Log.Write("APIObserver not found (timeout)");
            }
            catch (Exception e) { Log.Write("error: " + e); }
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

        static void OnRequest(string apiname, object data)
        {
            try
            {
                string post = ToPostData(data);
                lock (pendingRequests)
                {
                    Queue<Pending> q;
                    if (!pendingRequests.TryGetValue(apiname, out q)) pendingRequests[apiname] = q = new Queue<Pending>();
                    q.Enqueue(new Pending { Post = post, Ticks = Stopwatch.GetTimestamp() });
                    while (q.Count > 20) q.Dequeue();
                }
            }
            catch (Exception e) { Log.Write("OnRequest error: " + e.Message); }
        }

        static void OnResponse(string apiname, object data)
        {
            try
            {
                long t0 = Stopwatch.GetTimestamp();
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
                string body = data == null ? "{}" : data.ToString();
                // ship2 などは、api_data ではなく、全体 (api_result を含む) が渡ってくる
                string svdata = body.StartsWith("{\"api_result\"")
                    ? "svdata=" + body
                    : "svdata={\"api_result\":1,\"api_result_msg\":\"\\u6210\\u529f\",\"api_data\":" + body + "}";
                string text = J.Payload("POST", "", "/kcsapi/" + apiname, "", post, svdata);
                double prep = (Stopwatch.GetTimestamp() - t0) * 1000.0 / Stopwatch.Frequency;
                Log.Write("event " + apiname + " build " + prep.ToString("F1") + "ms");
                api.Send(apiname, text, t0);
            }
            catch (Exception e) { Log.Write("OnResponse error: " + e.Message); }
        }
    }
}

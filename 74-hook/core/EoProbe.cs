// 確認用のフック。七四式電子観測儀 (iwakawa 版・.NET Framework 4.8) の APIObserver の公開イベントを購読して、
// 来たものを probe.log に書くだけ。観測儀のファイルは書き換えない。
using System;
using System.IO;
using System.Reflection;
using System.Text;
using System.Threading;

namespace EoProbe
{
    public class Hook : MarshalByRefObject
    {
        static readonly object Gate = new object();
        static string logPath;

        public Hook()
        {
            logPath = Path.Combine(Path.GetDirectoryName(typeof(Hook).Assembly.Location), "probe.log");
            Log("hook loaded in AppDomain " + AppDomain.CurrentDomain.FriendlyName);
            var t = new Thread(Run) { IsBackground = true, Name = "EoProbe" };
            t.Start();
        }

        static void Log(string line)
        {
            lock (Gate)
            {
                File.AppendAllText(logPath, DateTime.Now.ToString("HH:mm:ss.fff") + " " + line + "\r\n", Encoding.UTF8);
            }
        }

        static void Run()
        {
            try
            {
                for (int i = 0; i < 600; i++) // 最大 60 秒待つ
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
                        var prop = type.GetProperty("Instance", BindingFlags.Public | BindingFlags.Static);
                        instance = prop == null ? null : prop.GetValue(null, null);
                    }
                    if (instance != null)
                    {
                        Subscribe(type, instance, "RequestReceived", "OnRequest");
                        Subscribe(type, instance, "ResponseReceived", "OnResponse");
                        return;
                    }
                    Thread.Sleep(100);
                }
                Log("APIObserver not found (timeout)");
            }
            catch (Exception e)
            {
                Log("error: " + e);
            }
        }

        static void Subscribe(Type type, object instance, string eventName, string methodName)
        {
            var ev = type.GetEvent(eventName);
            if (ev == null) { Log("event not found: " + eventName); return; }
            var method = typeof(Hook).GetMethod(methodName, BindingFlags.NonPublic | BindingFlags.Static);
            var handler = Delegate.CreateDelegate(ev.EventHandlerType, method);
            ev.AddEventHandler(instance, handler);
            Log("subscribed: " + eventName + " (" + ev.EventHandlerType + ")");
        }

        static string Describe(object data)
        {
            if (data == null) return "(null)";
            string s;
            try { s = data.ToString(); } catch (Exception e) { s = "ToString failed: " + e.Message; }
            return data.GetType().FullName + " len=" + s.Length + " " + (s.Length > 120 ? s.Substring(0, 120) + "..." : s);
        }

        static void OnRequest(string apiname, object data) { Log("REQ  " + apiname + " " + Describe(data)); }
        static void OnResponse(string apiname, object data) { Log("RESP " + apiname + " " + Describe(data)); }
    }
}

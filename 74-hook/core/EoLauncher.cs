// 観測儀 (iwakawa 版 = .NET Framework 4.8) を、別の AppDomain の中で起動して、同じ AppDomain にフックの DLL を読み込ませる起動プログラム。
// 観測儀のフォルダーには、何も置かない・書き換えない。
// 使い方: EoLauncher.exe <ElectronicObserver.exe のあるフォルダー> [フック名。既定 EoForward (EoForward.dll の EoForward.Hook)。EoProbe も可]
// ウィンドウのないアプリなので、エラーは、メッセージ ボックスで知らせる。
using System;
using System.Diagnostics;
using System.IO;
using System.Windows.Forms;

static class Program
{
    const string TempPrefix = "eohook-";

    [STAThread]
    static int Main(string[] args)
    {
        try
        {
            return Run(args);
        }
        catch (Exception e)
        {
            return Fail("起動に失敗しました。\n\n" + e);
        }
    }

    static int Run(string[] args)
    {
        if (args.Length < 1)
        {
            return Fail("使い方: EoLauncher.exe <ElectronicObserver.exe のあるフォルダー> [フック名]");
        }
        string eoDir = Path.GetFullPath(args[0]);
        string eoExe = Path.Combine(eoDir, "ElectronicObserver.exe");
        string hookName = args.Length > 1 ? args[1] : "EoForward";
        string baseDir = AppDomain.CurrentDomain.BaseDirectory;
        string sourceDll = Path.Combine(baseDir, hookName + ".dll");
        if (!File.Exists(eoExe)) return Fail("見つかりません: " + eoExe);
        if (!File.Exists(sourceDll)) return Fail("見つかりません: " + sourceDll + "\n(build.bat を実行しましたか)");

        // フックの DLL は、一時フォルダーにコピーして読み込む (起動中でも、ビルドで上書きできるように)
        CleanOldTempFolders();
        string tmp = Path.Combine(Path.GetTempPath(), TempPrefix + Process.GetCurrentProcess().Id);
        Directory.CreateDirectory(tmp);
        foreach (string f in Directory.GetFiles(baseDir, "*.dll")) File.Copy(f, Path.Combine(tmp, Path.GetFileName(f)), true);
        Environment.SetEnvironmentVariable("EO_HOOK_DIR", baseDir); // ログの出力先

        Environment.CurrentDirectory = eoDir; // 観測儀は、相対パス (Settings など) を使う
        var setup = new AppDomainSetup
        {
            ApplicationBase = eoDir,
            ConfigurationFile = eoExe + ".config",
        };
        AppDomain domain = AppDomain.CreateDomain("EO", null, setup);
        domain.CreateInstanceFrom(Path.Combine(tmp, hookName + ".dll"), hookName + ".Hook");
        return domain.ExecuteAssembly(eoExe);
    }

    /// <summary>前回までの起動で残った一時フォルダー (1 日より古いもの) を消す。消せなければ (使用中など)、そのまま残す。</summary>
    static void CleanOldTempFolders()
    {
        try
        {
            foreach (string dir in Directory.GetDirectories(Path.GetTempPath(), TempPrefix + "*"))
            {
                try
                {
                    if (DateTime.UtcNow - Directory.GetLastWriteTimeUtc(dir) > TimeSpan.FromDays(1)) Directory.Delete(dir, true);
                }
                catch (Exception) { }
            }
        }
        catch (Exception) { }
    }

    static int Fail(string message)
    {
        MessageBox.Show(message, "EoLauncher", MessageBoxButtons.OK, MessageBoxIcon.Error);
        return 2;
    }
}

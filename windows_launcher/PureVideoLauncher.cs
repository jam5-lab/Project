using System;
using System.Diagnostics;
using System.IO;
using System.Linq;

internal static class PureVideoLauncher
{
    private static int Main()
    {
        string root = AppDomain.CurrentDomain.BaseDirectory;
        string script = Path.Combine(root, "colab", "purevideo_colab.py");
        string python = Environment.GetEnvironmentVariable("PUREVIDEO_PYTHON");

        if (String.IsNullOrWhiteSpace(python) || !File.Exists(python))
        {
            string[] candidates = {
                Path.Combine(root, ".venv", "Scripts", "python.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                    "Desktop", "PureVideo", ".venv", "Scripts", "python.exe")
            };
            python = candidates.FirstOrDefault(File.Exists);
        }
        if (String.IsNullOrWhiteSpace(python)) python = "python";

        if (!File.Exists(script))
            return Fail("لم أجد colab\\purevideo_colab.py. فكّي ضغط الحزمة كاملة ولا تنقلي PureVideo.exe وحده.");

        string pythonDir = Path.GetDirectoryName(python);
        string oldPath = Environment.GetEnvironmentVariable("PATH") ?? "";
        if (!String.IsNullOrEmpty(pythonDir))
            Environment.SetEnvironmentVariable("PATH", pythonDir + Path.PathSeparator + oldPath);

        string check = "import fastapi, uvicorn, multipart, demucs, torch, torchaudio, numpy";
        if (!RunCheck(python, "-c \"" + check + "\""))
            return Fail("مكتبات Python المطلوبة غير مكتملة. المطلوب: FastAPI وUvicorn وpython-multipart وDemucs وPyTorch وtorchaudio وNumPy.\nPython: " + python);

        if (!EnsureFfmpegPath())
            return Fail("لم أجد ffmpeg.exe وffprobe.exe. بحثت في PATH ومجلد WinGet المعتاد؛ تحققي من تثبيت FFmpeg.");



        Console.WriteLine("PureVideo Windows — تشغيل محلي");
        Console.WriteLine("Python: " + python);
        Console.WriteLine("سيُستخدم FFmpeg وDemucs المثبتان على اللابتوب.");
        if (!CommandExists("yt-dlp"))
            Console.WriteLine("تنبيه: yt-dlp غير موجود؛ معالجة الملفات المحلية متاحة، لكن الروابط لن تعمل.");
        if (!CommandExists("deno"))
            Console.WriteLine("تنبيه: Deno غير موجود؛ قد لا تعمل بعض مواقع الفيديو.");

        var start = new ProcessStartInfo();
        start.FileName = python;
        start.Arguments = Quote(script);
        start.WorkingDirectory = root;
        start.UseShellExecute = false;
        start.CreateNoWindow = false;
        start.EnvironmentVariables["PATH"] = Environment.GetEnvironmentVariable("PATH");

        try
        {
            using (Process process = Process.Start(start))
            {
                if (process == null) return Fail("تعذر بدء خادم PureVideo.");
                process.WaitForExit();
                return process.ExitCode;
            }
        }
        catch (Exception ex) { return Fail("تعذر تشغيل PureVideo: " + ex.Message); }
    }

    private static bool RunCheck(string file, string args)
    {
        try
        {
            var p = new Process();
            p.StartInfo = new ProcessStartInfo {
                FileName = file, Arguments = args, UseShellExecute = false,
                CreateNoWindow = true, RedirectStandardError = true,
                RedirectStandardOutput = true
            };
            p.Start();
            if (!p.WaitForExit(45000)) { p.Kill(); return false; }
            return p.ExitCode == 0;
        }
        catch { return false; }
    }

    private static bool EnsureFfmpegPath()
    {
        if (CommandExists("ffmpeg") && CommandExists("ffprobe")) return true;
        try
        {
            string packages = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Microsoft", "WinGet", "Packages");
            if (!Directory.Exists(packages)) return false;
            foreach (string ffmpeg in Directory.GetFiles(packages, "ffmpeg.exe", SearchOption.AllDirectories))
            {
                string dir = Path.GetDirectoryName(ffmpeg);
                if (File.Exists(Path.Combine(dir, "ffprobe.exe")))
                {
                    string path = Environment.GetEnvironmentVariable("PATH") ?? "";
                    Environment.SetEnvironmentVariable("PATH", dir + Path.PathSeparator + path);
                    return true;
                }
            }
        }
        catch { }
        return false;
    }

    private static bool CommandExists(string name)
    {
        try
        {
            var p = new Process();
            p.StartInfo = new ProcessStartInfo {
                FileName = "where.exe", Arguments = name, UseShellExecute = false,
                CreateNoWindow = true, RedirectStandardError = true,
                RedirectStandardOutput = true
            };
            p.Start();
            if (!p.WaitForExit(10000)) { p.Kill(); return false; }
            return p.ExitCode == 0;
        }
        catch { return false; }
    }

    private static string Quote(string value) { return "\"" + value.Replace("\"", "\\\"") + "\""; }

    private static int Fail(string message)
    {
        Console.Error.WriteLine();
        Console.Error.WriteLine("[PureVideo] " + message);
        Console.Error.WriteLine();
        Console.Error.WriteLine("اضغطي أي مفتاح للإغلاق.");
        Console.ReadKey();
        return 1;
    }
}
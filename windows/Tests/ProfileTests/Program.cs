using System.Diagnostics;
using System.Text.Json.Nodes;

// PhoneProfiles keeps static state, so every scenario runs in its own process with its own settings folder.
// "dotnet run" = run all; "dotnet run -- <scenario>" = one scenario in this process (used by the driver).
namespace PhoneCast
{
    // stand-ins for the app classes PhoneProfiles touches
    static class Ui { public static void Post(Action a) { } }
    static class App { public static void Log(string s) { } }
    static class L10n { public static string tr(string s) => s; }
    sealed class FakeLink { public string PairCode() => null; public void Quit() { } }
    static class Store { public static readonly Store_ Shared = new(); }
    sealed class Store_ { public FakeLink Link; }
    static class Settings { public static void Set(string k, string v) { } public static void Set(string k, bool v) { } }

    static class Tests
    {
        static int Main(string[] args)
        {
            if (args.Length > 0 && args[0] != "--switch-wait") return Scenario(args);
            int bad = 0;
            foreach (var s in new[] { "migrate", "damaged", "relaunch-cleanup" })
            {
                var dir = Path.Combine(Path.GetTempPath(), "phonecast-profiletest-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(dir);
                try
                {
                    Prepare(s, dir);
                    var exe = Environment.ProcessPath;
                    var psi = new ProcessStartInfo { UseShellExecute = false, RedirectStandardOutput = true };
                    if (Path.GetFileNameWithoutExtension(exe) == "dotnet") { psi.FileName = exe; psi.ArgumentList.Add(Environment.GetCommandLineArgs()[0]); }
                    else psi.FileName = exe;
                    psi.ArgumentList.Add(s);
                    if (s == "relaunch-cleanup") { psi.ArgumentList.Add("--switch-wait"); psi.ArgumentList.Add("999999"); }
                    psi.Environment["PHONECAST_SETTINGS_DIR"] = dir;
                    using var p = Process.Start(psi);
                    var o = p.StandardOutput.ReadToEnd(); p.WaitForExit();
                    Console.WriteLine((p.ExitCode == 0 ? "ok   " : "FAIL ") + s + (p.ExitCode == 0 ? "" : ": " + o.Trim()));
                    if (p.ExitCode != 0) bad++;
                }
                finally { try { Directory.Delete(dir, true); } catch { } }
            }
            return bad;
        }

        static void Prepare(string s, string dir)
        {
            if (s == "migrate" || s == "damaged") Directory.CreateDirectory(Path.Combine(dir, "phones", "aaaa1111"));
            if (s == "migrate") File.WriteAllText(Path.Combine(dir, "settings.json"), "{\"phoneKey\":\"FP1\",\"pin\":\"1234\",\"winW\":800}");
            if (s == "damaged") { File.WriteAllText(Path.Combine(dir, "profiles.json"), "{ not json"); File.WriteAllText(Path.Combine(dir, "phones", "aaaa1111", "settings.json"), "{\"phoneKey\":\"KEEP\"}"); }
            if (s == "relaunch-cleanup")
            {
                Directory.CreateDirectory(Path.Combine(dir, "phones", "aaaa1111")); Directory.CreateDirectory(Path.Combine(dir, "phones", "bbbb2222"));
                File.WriteAllText(Path.Combine(dir, "phones", "aaaa1111", "settings.json"), "{\"phoneKey\":\"OLD\"}");
                File.WriteAllText(Path.Combine(dir, "profiles.json"),
                    "{\"migrated\":true,\"active\":\"bbbb2222\",\"profiles\":[{\"id\":\"bbbb2222\",\"name\":\"B\",\"first\":true}],\"purge\":[\"aaaa1111\"]}");
            }
        }

        static void Check(bool ok, string what) { if (!ok) { Console.WriteLine(what); Environment.Exit(1); } }

        static int Scenario(string[] args)
        {
            var dir = Environment.GetEnvironmentVariable("PHONECAST_SETTINGS_DIR");
            switch (args[0])
            {
                case "migrate":
                {
                    var id = PhoneProfiles.ActiveId;
                    Check(PhoneProfiles.Active.first && PhoneProfiles.All.Count == 1, "one first profile");
                    var copy = JsonNode.Parse(File.ReadAllText(Path.Combine(dir, "phones", id, "settings.json")));
                    Check((string)copy["phoneKey"] == "FP1" && (string)copy["pin"] == "1234", "pairing copied into the phone's file");
                    Check(File.Exists(Path.Combine(dir, "settings.json")), "old settings.json stays for older versions");
                    Check(PhoneProfiles.DownloadsSub == "", "first phone keeps the plain Downloads folder");
                    break;
                }
                case "damaged":
                    PhoneProfiles.ActiveId.ToString();
                    Check(File.Exists(Path.Combine(dir, "profiles.json.bad")), "damaged list is kept as .bad");
                    Check(File.ReadAllText(Path.Combine(dir, "phones", "aaaa1111", "settings.json")).Contains("KEEP"), "other phones' files untouched");
                    break;
                case "relaunch-cleanup":
                {
                    // a relaunched PhoneCast leaves the forgotten phone's folder alone until the old process is gone
                    PhoneProfiles.ActiveId.ToString();
                    Check(Directory.Exists(Path.Combine(dir, "phones", "aaaa1111")), "not deleted at start of a relaunch");
                    PhoneProfiles.WaitForPredecessor(new[] { "--switch-wait", "999999" });
                    Check(!Directory.Exists(Path.Combine(dir, "phones", "aaaa1111")), "deleted once the predecessor is gone");
                    Check(PhoneProfiles.ActiveId == "bbbb2222", "active phone unchanged");
                    break;
                }
            }
            return 0;
        }
    }
}

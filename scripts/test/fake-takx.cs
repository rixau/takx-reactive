// A stand-in for TAKX.exe, for scripts/test/windows-smoke.test.ps1 (#107). Never a real TAKX: it only does what
// scripts/windows-smoke.ps1 relies on, on the paths it is given, per FAKE_TAKX_SCENARIO:
//   pass          results with passing checks (plus one skip); starts a child process, as a launcher might
//   fail          one failing check
//   hang          creates its project and never writes results (the cap)
//   exit-early    exits before it shows a ProjectData (a start failure)
//   exit-late     creates its project, then exits without results (results missing)
//   partial-fail  writes <id>.json.partial with a failing check, then exits
//   invalid       writes two JSON documents into <id>.json
//   ignore-j      ignores -J-Dprojectdata.dir (as a launcher without -J support would): logs the owner's ProjectData
//                 from the .vmoptions files and writes into it: its preference file and a project, both in place before
//                 the script can see anything (#208)
//   handoff       starts another TAKX.exe through cmd.exe (not its child) and exits, as a launcher handing over
//   touch-owner   runs on the throw-away ProjectData, passes, and also writes a file into the owner's ProjectData
// Each check it reports is something it saw: the jars in plugins\, the session environment, the throw-away ProjectData
// and its auto-start entry.
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

static class FakeTakx
{
    static string home;

    static void Log(string line)
    {
        File.AppendAllText(Path.Combine(home, "takx.log"), DateTime.UtcNow.ToString("yyyy-MM-dd HH:mm:ss,fff") + " UTC  INFO [main] (Fake) - " + line + "\r\n");
    }

    static string Json(string s)
    {
        var b = new StringBuilder("\"");
        foreach (var c in s ?? "")
        {
            if (c == '"' || c == '\\') b.Append('\\').Append(c);
            else if (c < 0x20) b.AppendFormat("\\u{0:x4}", (int)c);
            else b.Append(c);
        }
        return b.Append('"').ToString();
    }

    static void WriteAtomically(string dir, string name, string text)
    {
        Directory.CreateDirectory(dir);
        var tmp = Path.Combine(dir, "." + name + ".tmp");
        File.WriteAllText(tmp, text, new UTF8Encoding(false));
        var dst = Path.Combine(dir, name);
        if (File.Exists(dst)) File.Delete(dst);
        File.Move(tmp, dst);
    }

    static string Results(List<string[]> checks)
    {
        var sb = new StringBuilder("{\n  \"plugin\": \"takx-reactive-example\",\n  \"version\": \"0.1.0\",\n  \"takxVersion\": \"5.8.0\",\n  \"checks\": [");
        for (int i = 0; i < checks.Count; i++)
        {
            sb.Append(i == 0 ? "\n" : ",\n").Append("    { \"id\": ").Append(Json(checks[i][0])).Append(", \"status\": ")
              .Append(Json(checks[i][1])).Append(", \"detail\": ").Append(Json(checks[i][2])).Append(", \"ms\": 1 }");
        }
        return sb.Append("\n  ]\n}\n").ToString();
    }

    static string OwnerParent()
    {
        string found = null;
        foreach (var f in new[] { "common.vmoptions", "TAKX.vmoptions" })
        {
            var p = Path.Combine(home, f);
            if (!File.Exists(p)) continue;
            foreach (var l in File.ReadAllLines(p))
                if (l.Trim().StartsWith("-Dprojectdata.dir=")) found = l.Trim().Substring("-Dprojectdata.dir=".Length);
        }
        return found;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool MoveFileEx(string from, string to, int flags);
    const int MOVEFILE_REPLACE_EXISTING = 1;

    // ignore-j: the script kills this process the moment it sees it on the owner's ProjectData, either from the
    // "ProjectData directory" log line or from its poll of the owner's ProjectData (length and last write time of every
    // entry). So that what the test checks (the preference file put back, the project listed) never depends on where
    // that kill lands (#208), both changes are in place before either can be seen: the preference file is swapped in by
    // one rename for a file of the same length and last write time (the poll can't see it; the hash the script
    // restores by can), then the project appears by one rename, and only then the log line is written.
    static void ChangeOwnerAtOnce(string pd, string project)
    {
        var stage = Path.Combine(home, "fake-stage");  // the same volume as the owner's ProjectData, outside it
        Directory.CreateDirectory(stage);
        var prefs = Path.Combine(pd, "ProgramProperties.xml");
        var orig = File.ReadAllBytes(prefs);
        var changed = new byte[orig.Length];
        for (int i = 0; i < orig.Length; i++) changed[i] = orig[i] == (byte)'x' ? (byte)'y' : (byte)'x';
        var tmp = Path.Combine(stage, "ProgramProperties.xml");
        File.WriteAllBytes(tmp, changed);
        File.SetLastWriteTimeUtc(tmp, File.GetLastWriteTimeUtc(prefs));
        if (!MoveFileEx(tmp, prefs, MOVEFILE_REPLACE_EXISTING)) throw new Win32Exception(Marshal.GetLastWin32Error());
        // Longer than the script's poll interval (1 s), so the test also proves the poll can't see the swap: if it
        // could, the script would kill this process here and the project would never be listed.
        Thread.Sleep(2500);
        var staged = Path.Combine(stage, Path.GetFileName(project));
        Directory.CreateDirectory(staged);
        File.WriteAllText(Path.Combine(staged, "takx.log"), "fake project log\r\n");
        Directory.Move(staged, project);
    }

    static int Main(string[] args)
    {
        home = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');
        // A real TAKX.exe is a GUI program and gets no Ctrl-C from the console the script runs in; neither does this.
        Console.CancelKeyPress += (s, e) => { e.Cancel = true; };
        if (args.Length > 0 && args[0] == "--idle") { Thread.Sleep(Timeout.Infinite); return 0; }
        if (args.Length > 0 && args[0] == "--child") { Thread.Sleep(Timeout.Infinite); return 0; }
        var scenario = Environment.GetEnvironmentVariable("FAKE_TAKX_SCENARIO") ?? "pass";
        string pdParent = null;
        foreach (var a in args) if (a.StartsWith("-J-Dprojectdata.dir=")) pdParent = a.Substring("-J-Dprojectdata.dir=".Length);
        if (scenario == "ignore-j") pdParent = OwnerParent();
        if (scenario == "exit-early") { Thread.Sleep(500); return 1; }
        if (scenario == "handoff")
        {
            // Hands over to a TAKX.exe whose parent (cmd.exe) is gone at once, then exits: the script can't identify it.
            Process.Start(new ProcessStartInfo("cmd.exe", "/c start \"\" /b \"" + Path.Combine(home, "TAKX.exe") + "\" --idle") { UseShellExecute = false, CreateNoWindow = true });
            Thread.Sleep(1500);
            return 0;
        }
        Thread.Sleep(1000);
        var pd = Path.Combine(pdParent, "ProjectData");
        var project = Path.Combine(pd, "Projects", "2026_11_30_12_00_00");
        if (scenario == "ignore-j") ChangeOwnerAtOnce(pd, project);
        Log("ProjectData directory: " + pd);
        if (scenario != "ignore-j")
        {
            Directory.CreateDirectory(project);
            File.WriteAllText(Path.Combine(project, "takx.log"), "fake project log\r\n");
        }
        if (scenario == "touch-owner") File.WriteAllText(Path.Combine(OwnerParent(), "ProjectData", "touched-by-fake.txt"), "x");

        // Hold the example jar open, as a JVM holds a plugin jar, so the restore must wait for the process to end.
        var plugins = Path.Combine(home, "plugins");
        var ex = Directory.GetFiles(plugins, "plugin.takx-reactive-example-*.jar").FirstOrDefault();
        FileStream held = ex == null ? null : new FileStream(ex, FileMode.Open, FileAccess.Read, FileShare.Read);
        if (scenario == "pass")
            Process.Start(new ProcessStartInfo(Path.Combine(home, "TAKX.exe"), "--child") { UseShellExecute = false, CreateNoWindow = true });

        if (scenario == "exit-late") { Thread.Sleep(1000); return 2; }
        if (scenario == "hang") { Thread.Sleep(Timeout.Infinite); }

        var dir = Environment.GetEnvironmentVariable("TAKX_REACTIVE_RESULTS_DIR");
        var checks = new List<string[]>();
        var names = Directory.GetFiles(plugins).Select(Path.GetFileName).ToArray();
        // takx-reactive 0.3 (#298, #310): the JavaFX host and the example, and no shared runtime beside them.
        var hosts = names.Where(n => n.StartsWith("plugin.takx-reactive-javafx-")).ToArray();
        var rts = names.Where(n => n.StartsWith("plugin.takx-reactive-runtime-")).ToArray();
        var exs = names.Where(n => n.StartsWith("plugin.takx-reactive-example-")).ToArray();
        checks.Add(new[] { "jars-installed", hosts.Length == 1 && exs.Length == 1 && rts.Length == 0 ? "pass" : "fail", string.Join(", ", hosts.Concat(exs).Concat(rts)) });
        var set = Environment.GetEnvironmentVariable("TAKX_REACTIVE_CHECKS");
        long deadline;
        var envOk = set == "test-page" && Environment.GetEnvironmentVariable("TAKX_REACTIVE_RUN") == "1"
            && long.TryParse(Environment.GetEnvironmentVariable("TAKX_SESSION_DEADLINE"), out deadline)
            && Directory.Exists(Environment.GetEnvironmentVariable("TAKX_SESSION_DIR") ?? "");
        checks.Add(new[] { "session-env", envOk ? "pass" : "fail", "checks=" + set });
        var prefs = Path.Combine(pd, "ProgramProperties.xml");
        var autostart = File.Exists(prefs) && File.ReadAllText(prefs).Contains("key=\"dev.atakreactive.takx.example/takx-reactive Example\" value=\"start\"");
        checks.Add(new[] { "autostart-entry", autostart ? "pass" : "fail", prefs });
        checks.Add(new[] { "test-page:needs-a-real-takx", "skip", "fake TAKX" });
        if (scenario == "fail") checks.Add(new[] { "test-page:markers", "fail", "made to fail" });

        if (scenario == "partial-fail") { WriteAtomically(dir, "takx-reactive-example.json.partial", Results(checks.Concat(new[] { new[] { "test-page:half", "fail", "stopped halfway" } }).ToList())); return 3; }
        if (scenario == "invalid") { WriteAtomically(dir, "takx-reactive-example.json", Results(checks) + Results(checks)); }
        else WriteAtomically(dir, "takx-reactive-example.json", Results(checks));
        Log("[example] results written");
        Thread.Sleep(Timeout.Infinite);
        GC.KeepAlive(held);
        return 0;
    }
}

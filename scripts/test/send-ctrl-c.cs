// Sends Ctrl-C to the console of a process, as pressing Ctrl-C in its window would. For
// scripts/test/windows-smoke.test.ps1 (review round 1 on PR #132): windows-smoke.ps1 must end with exit 130 and an
// INTERRUPTED summary. Usage: send-ctrl-c <pid>. Exit 0 when sent.
using System;
using System.Runtime.InteropServices;
using System.Threading;

static class SendCtrlC
{
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool FreeConsole();
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool AttachConsole(uint pid);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool GenerateConsoleCtrlEvent(uint ctrlEvent, uint group);

    static int Main(string[] args)
    {
        FreeConsole();
        if (!AttachConsole(uint.Parse(args[0]))) return 2;
        SetConsoleCtrlHandler(IntPtr.Zero, true); // this helper ignores the Ctrl-C it sends
        if (!GenerateConsoleCtrlEvent(0, 0)) return 3;
        Thread.Sleep(1000);
        FreeConsole();
        return 0;
    }
}

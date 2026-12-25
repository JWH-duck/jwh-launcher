param([string]$Jar, [string]$JavaExe, [string]$JfrOut, [int]$Delay = 15, [int]$Dur = 15)

Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EWJ{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
 [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x,int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint x,uint y,int d,IntPtr e);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FW=0, FH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FW*FH){FW=w;FH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FW=0;FH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

Get-Process java, javaw -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 800
Remove-Item -LiteralPath $JfrOut -ErrorAction SilentlyContinue

$args2 = @("-XX:StartFlightRecording=delay=${Delay}s,duration=${Dur}s,filename=$JfrOut", '-jar', $Jar)
$p = Start-Process -FilePath $JavaExe -ArgumentList $args2 -PassThru

$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出 exit=$($p.ExitCode)"; exit 1 }
    $h = [EWJ]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EWJ]::FW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到窗口"; $p.Kill(); exit 1 }

[void][EWJ]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400
[void][EWJ]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
Start-Sleep -Milliseconds 2500

$r = New-Object EWJ+RECT
[void][EWJ]::GetWindowRect($h, [ref]$r)
function CLK([int]$x, [int]$y) {
    [void][EWJ]::SetCursorPos(($r.L + $x), ($r.T + $y))
    Start-Sleep -Milliseconds 160
    [EWJ]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 60
    [EWJ]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 450
}
CLK 900 300
Start-Sleep -Milliseconds 250
CLK 50 668
Start-Sleep -Milliseconds 1000
CLK 762 498
"已导航到鸣谢页，等 JFR 录制结束"
Start-Sleep -Seconds ($Delay + $Dur + 8)

$p | Stop-Process -Force -ErrorAction SilentlyContinue
if (Test-Path -LiteralPath $JfrOut) {
    "jfr ok: " + [math]::Round((Get-Item -LiteralPath $JfrOut).Length / 1KB, 1) + " KB"
} else {
    "jfr missing"
}

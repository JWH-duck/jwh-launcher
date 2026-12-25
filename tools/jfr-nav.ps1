param([string]$Jar, [string]$JavaExe, [string]$Jfr)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW11{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x,int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint x,uint y,int d,IntPtr e);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FoundW=0; public static int FoundH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FoundW*FoundH){FoundW=w;FoundH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FoundW=0;FoundH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

function Click-Rel([IntPtr]$h, [int]$x, [int]$y) {
    $r = New-Object EW11+RECT
    [void][EW11]::GetWindowRect($h, [ref]$r)
    [void][EW11]::SetCursorPos($r.L + $x, $r.T + $y)
    Start-Sleep -Milliseconds 140
    [EW11]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 50
    [EW11]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
}
function Move-Rel([IntPtr]$h, [int]$x, [int]$y) {
    $r = New-Object EW11+RECT
    [void][EW11]::GetWindowRect($h, [ref]$r)
    [void][EW11]::SetCursorPos($r.L + $x, $r.T + $y)
}

Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 600

$args = @(
  '-XX:StartFlightRecording=filename=' + $Jfr + ',settings=profile,dumponexit=true',
  '-jar', $Jar
)
$p = Start-Process -FilePath $JavaExe -ArgumentList $args -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 140; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出"; exit 1 }
    $h = [EW11]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW11]::FoundW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

[void][EW11]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400
[void][EW11]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
[void][EW11]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 2500

Click-Rel $h 900 300 | Out-Null
Start-Sleep -Milliseconds 300
Click-Rel $h 50 668 | Out-Null
Start-Sleep -Milliseconds 900
Click-Rel $h 762 498 | Out-Null
Start-Sleep -Milliseconds 1800

"采样开始：悬停扫导航 + 滚动 + 切页"
$navY = @(115, 227, 339, 451, 563, 675)
for ($round = 0; $round -lt 4; $round++) {
    foreach ($y in $navY) {
        Move-Rel $h 60 $y; Start-Sleep -Milliseconds 90
        Move-Rel $h 80 ($y + 5); Start-Sleep -Milliseconds 90
    }
}
# 滚动正文
Move-Rel $h 700 500
for ($i = 0; $i -lt 14; $i++) { [EW11]::mouse_event(0x0800, 0, 0, -120, [IntPtr]::Zero); Start-Sleep -Milliseconds 90 }
for ($i = 0; $i -lt 14; $i++) { [EW11]::mouse_event(0x0800, 0, 0, 120, [IntPtr]::Zero); Start-Sleep -Milliseconds 90 }
# 切页来回
Click-Rel $h 50 115 | Out-Null
Start-Sleep -Milliseconds 700
Click-Rel $h 50 668 | Out-Null
Start-Sleep -Milliseconds 700
Click-Rel $h 762 498 | Out-Null
Start-Sleep -Milliseconds 1500

$p.CloseMainWindow() | Out-Null
Start-Sleep -Seconds 3
if (-not $p.HasExited) { $p.Kill(); Start-Sleep -Seconds 2 }
"JFR: $Jfr " + (Get-Item -LiteralPath $Jfr).Length + " B"

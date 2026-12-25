param([string]$Jar, [string]$JavaExe, [string]$OutPrefix)

Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW2{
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
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FW=0, FH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FW*FH){FW=w;FH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FW=0;FH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

Get-Process java, javaw -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 800
$perf = Join-Path $env:TEMP 'jwh-tile-perf.log'
Remove-Item -LiteralPath $perf -ErrorAction SilentlyContinue

$p = Start-Process -FilePath $JavaExe -ArgumentList @('-jar', $Jar) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程退出 $($p.ExitCode)"; exit 1 }
    $h = [EW2]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW2]::FW -ge 1000) { break }
}
[void][EW2]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400

function CLK([int]$x, [int]$y) {
    $r = New-Object EW2+RECT
    [void][EW2]::GetWindowRect($h, [ref]$r)
    [void][EW2]::SetCursorPos(($r.L + $x), ($r.T + $y))
    Start-Sleep -Milliseconds 160
    [EW2]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 60
    [EW2]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 450
}

function Sample([string]$label, [int]$x, [int]$y, [int]$w, [int]$ht) {
    [void][EW2]::SetWindowPos($h, [IntPtr]::Zero, $x, $y, $w, $ht, 0x0040)
    Start-Sleep -Milliseconds 400
    [void][EW2]::SetForegroundWindow($h)
    Start-Sleep -Seconds 6
    Remove-Item -LiteralPath $perf -ErrorAction SilentlyContinue
    $c0 = (Get-Process -Id $p.Id).CPU
    Start-Sleep -Seconds 10
    $c1 = (Get-Process -Id $p.Id).CPU
    $one = ($c1 - $c0) / 10.0 * 100.0
    $gap = if (Test-Path -LiteralPath $perf) { (Get-Content -LiteralPath $perf -Raw).Trim() } else { 'no perf' }
    "=== $label ==="
    "  单核占用: {0:N1}%" -f $one
    "  帧日志  : $gap"
}

# 先摆副屏，导航到鸣谢页
[void][EW2]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
Start-Sleep -Milliseconds 2500
CLK 900 300
Start-Sleep -Milliseconds 250
CLK 50 668
Start-Sleep -Milliseconds 1000
CLK 762 498
Start-Sleep -Seconds 3

Sample "副屏 (333,-910)" 333 -910 1136 739
Sample "副屏 复测" 333 -910 1136 739
Sample "主屏 (200,120)" 200 120 1136 739
Sample "主屏 复测" 200 120 1136 739
Sample "副屏 回到" 333 -910 1136 739

$p | Stop-Process -Force -ErrorAction SilentlyContinue
"done"

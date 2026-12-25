param([string]$Jar, [string]$JavaExe, [string]$OutCredits, [int]$WaitNav = 3, [string[]]$JvmExtra = @(), [switch]$MoreOnly)

Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW9{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
 [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr dc, uint flags);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x,int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint x,uint y,int d,IntPtr e);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FW=0, FH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FW*FH){FW=w;FH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FW=0;FH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

function Click-Rel([IntPtr]$h, [int]$x, [int]$y) {
    $r = New-Object EW9+RECT
    [void][EW9]::GetWindowRect($h, [ref]$r)
    [void][EW9]::SetCursorPos(($r.L + $x), ($r.T + $y))
    Start-Sleep -Milliseconds 160
    [EW9]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 60
    [EW9]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 450
}

function Shot([IntPtr]$h, [string]$path) {
    $r = New-Object EW9+RECT
    [void][EW9]::GetWindowRect($h, [ref]$r)
    $bmp = New-Object System.Drawing.Bitmap ($r.R - $r.L), ($r.B - $r.T)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $hdc = $g.GetHdc()
    [void][EW9]::PrintWindow($h, $hdc, 2)
    $g.ReleaseHdc($hdc); $g.Dispose()
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}

Get-Process java, javaw -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 800

$perf = Join-Path $env:TEMP 'jwh-tile-perf.log'
Remove-Item -LiteralPath $perf -ErrorAction SilentlyContinue

$p = Start-Process -FilePath $JavaExe -ArgumentList (@($JvmExtra) + @('-jar', $Jar)) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出 exit=$($p.ExitCode)"; exit 1 }
    $h = [EW9]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW9]::FW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

[void][EW9]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400
[void][EW9]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
Start-Sleep -Milliseconds 2600

# 导航到 更多 -> 团队鸣谢
Click-Rel $h 900 300
Start-Sleep -Milliseconds 250
Click-Rel $h 50 668
if (-not $MoreOnly) {
    Start-Sleep -Milliseconds 1000
    Click-Rel $h 762 498
}
Start-Sleep -Seconds $WaitNav

[void][EW9]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 600
$cores = [Environment]::ProcessorCount
$t0 = (Get-Process -Id $p.Id).CPU
Start-Sleep -Seconds 10
$t1 = (Get-Process -Id $p.Id).CPU
$one = ($t1 - $t0) / 10.0 * 100.0
"PERF(鸣谢页): 单核口径={0:N1}%  全机={1:N2}%  ({2} 核)" -f $one, ($one / $cores), $cores
"MEM: {0:N0} MB" -f ((Get-Process -Id $p.Id).WorkingSet64 / 1MB)
"FRAME: " + $(if (Test-Path -LiteralPath $perf) { (Get-Content -LiteralPath $perf -Raw).Trim() } else { "no perf log" })

Shot $h $OutCredits
"shot $OutCredits"
$p | Stop-Process -Force -ErrorAction SilentlyContinue
"done"

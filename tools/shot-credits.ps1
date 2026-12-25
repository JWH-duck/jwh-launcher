param([string]$Jar, [string]$JavaExe, [string]$Out)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW6{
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
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FoundW=0; public static int FoundH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FoundW*FoundH){FoundW=w;FoundH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FoundW=0;FoundH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

function Click-Rel([IntPtr]$h, [int]$x, [int]$y) {
    $r = New-Object EW6+RECT
    [void][EW6]::GetWindowRect($h, [ref]$r)
    $sx = $r.L + $x; $sy = $r.T + $y
    [void][EW6]::SetCursorPos($sx, $sy)
    Start-Sleep -Milliseconds 160
    [EW6]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 60
    [EW6]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 420
    "  click rel($x,$y) -> screen($sx,$sy)"
}

# 单实例锁：先清掉所有 java
Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 600

$p = Start-Process -FilePath $JavaExe -ArgumentList @('-jar', $Jar) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出（exit=$($p.ExitCode)）"; exit 1 }
    $h = [EW6]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW6]::FoundW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

[void][EW6]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 500
# 副屏可用区
[void][EW6]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
[void][EW6]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 2200

# 预热一次鼠标，避免首个点击被鼠标追踪吞掉
Click-Rel $h 900 300 | Out-Null
Start-Sleep -Milliseconds 300
Click-Rel $h 50 668 | Out-Null      # 更多
Start-Sleep -Milliseconds 900
Click-Rel $h 762 498 | Out-Null     # 团队鸣谢
Start-Sleep -Milliseconds 2000

$r = New-Object EW6+RECT
[void][EW6]::GetWindowRect($h, [ref]$r)
$cw = $r.R - $r.L; $ch = $r.B - $r.T
$bmp = New-Object System.Drawing.Bitmap $cw, $ch
$g = [System.Drawing.Graphics]::FromImage($bmp)
$hdc = $g.GetHdc()
$ok = [EW6]::PrintWindow($h, $hdc, 2)
$g.ReleaseHdc($hdc); $g.Dispose()
$bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
$bmp.Dispose()
"saved $Out ($((Get-Item -LiteralPath $Out).Length) B) ${cw}x${ch}"

$p.CloseMainWindow() | Out-Null
Start-Sleep -Seconds 2
if (-not $p.HasExited) { $p.Kill() }
"已关闭实例"

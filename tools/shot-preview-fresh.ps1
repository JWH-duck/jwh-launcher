param([string]$Jar, [string]$JavaExe, [string]$Out)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Text;using System.Collections.Generic;using System.Runtime.InteropServices;
public static class EW5{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr dc, uint flags);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static uint Target; public static IntPtr Found=IntPtr.Zero; public static int FoundW=0; public static int FoundH=0;
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);int w=r.R-r.L,ht=r.B-r.T;if(w*ht>FoundW*FoundH){FoundW=w;FoundH=ht;Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;FoundW=0;FoundH=0;EnumWindows(CB,IntPtr.Zero);return Found;}
}
"@

$p = Start-Process -FilePath $JavaExe -ArgumentList @('-jar', $Jar) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出（exit=$($p.ExitCode)）"; exit 1 }
    $h = [EW5]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW5]::FoundW -ge 1000) { "第 $([math]::Round($i*0.5,1))s 出现主窗口 $([EW5]::FoundW)x$([EW5]::FoundH)"; break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

# 立刻摆正并截图：轮播此时还停在第 1 张（这版改了什么）
[void][EW5]::SetWindowPos($h, [IntPtr]::Zero, 20, 20, 1136, 739, 0x0040)
[void][EW5]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 2500

$r = New-Object EW5+RECT
[void][EW5]::GetWindowRect($h, [ref]$r)
$cw = $r.R - $r.L; $ch = $r.B - $r.T
$bmp = New-Object System.Drawing.Bitmap $cw, $ch
$g = [System.Drawing.Graphics]::FromImage($bmp)
$hdc = $g.GetHdc()
$ok = [EW5]::PrintWindow($h, $hdc, 2)
$g.ReleaseHdc($hdc); $g.Dispose()
$bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
$bmp.Dispose()
"saved $Out ($((Get-Item -LiteralPath $Out).Length) B) ${cw}x${ch}"

$p.CloseMainWindow() | Out-Null
Start-Sleep -Seconds 2
if (-not $p.HasExited) { $p.Kill() }
"已关闭实例"

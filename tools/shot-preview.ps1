param([int]$ProcId, [string]$Out)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Text;using System.Collections.Generic;using System.Runtime.InteropServices;
public static class EW4{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr dc, uint flags);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f, uint dx, uint dy, uint d, IntPtr extra);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static uint Target; public static List<IntPtr> Hs=new List<IntPtr>(); public static List<string> Info=new List<string>();
 public static bool CB(IntPtr h,IntPtr l){uint q;GetWindowThreadProcessId(h,out q);if(q==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);Info.Add((r.R-r.L)+"x"+(r.B-r.T));Hs.Add(h);}return true;}
 public static List<string> Scan(uint pid){Target=pid;Info.Clear();Hs.Clear();EnumWindows(CB,IntPtr.Zero);return Info;}
 public static void Click(int x,int y){SetCursorPos(x,y);System.Threading.Thread.Sleep(100);mouse_event(0x0002,0,0,0,IntPtr.Zero);System.Threading.Thread.Sleep(50);mouse_event(0x0004,0,0,0,IntPtr.Zero);}
}
"@

$wins = [EW4]::Scan([uint32]$ProcId)
$best = -1; $bestArea = 0
for ($k = 0; $k -lt $wins.Count; $k++) {
    $m = [regex]::Match($wins[$k], '(\d+)x(\d+)')
    $area = [int]$m.Groups[1].Value * [int]$m.Groups[2].Value
    if ($area -gt $bestArea) { $bestArea = $area; $best = $k }
}
if ($best -lt 0) { "NO WINDOW"; exit 1 }
$h = [EW4]::Hs[$best]

[void][EW4]::SetWindowPos($h, [IntPtr]::Zero, 20, 20, 1136, 739, 0x0040)
[void][EW4]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 1000

$r = New-Object EW4+RECT
[void][EW4]::GetWindowRect($h, [ref]$r)
$cw = $r.R - $r.L; $ch = $r.B - $r.T
"窗口：$($r.L),$($r.T) ${cw}x${ch}"

function Grab {
    $bmp = New-Object System.Drawing.Bitmap $cw, $ch
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $hdc = $g.GetHdc()
    $ok = [EW4]::PrintWindow($h, $hdc, 2)
    $g.ReleaseHdc($hdc); $g.Dispose()
    if (-not $ok) { throw "PrintWindow 失败" }
    return $bmp
}

# 轮播小圆点：活跃的那个是白色，其余是暗紫。找出活跃下标，等到下标 0（这版改了什么）
$dotX = @(296, 322, 348, 372, 396)
$dotY = 582
for ($try = 1; $try -le 10; $try++) {
    $bmp = Grab
    $vals = @()
    foreach ($x in $dotX) {
        $sum = 0; $n = 0
        for ($dx = -2; $dx -le 2; $dx++) { for ($dy = -2; $dy -le 2; $dy++) {
            $px = $bmp.GetPixel($x + $dx, $dotY + $dy); $sum += ($px.R + $px.G + $px.B); $n++ } }
        $vals += [int]($sum / $n)
    }
    $active = 0
    for ($i = 1; $i -lt $vals.Count; $i++) { if ($vals[$i] -gt $vals[$active]) { $active = $i } }
    "第 $try 次：亮度=$($vals -join ',') 活跃下标=$active"
    if ($active -eq 0) {
        $bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose()
        "saved $Out ($((Get-Item -LiteralPath $Out).Length) B)"
        exit 0
    }
    $bmp.Dispose()
    [EW4]::Click(($r.L + $dotX[0]), ($r.T + $dotY))
    Start-Sleep -Milliseconds 700
}
"未取到第 1 张轮播"
exit 1

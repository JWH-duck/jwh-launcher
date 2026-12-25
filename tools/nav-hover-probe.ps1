param([string]$Jar, [string]$JavaExe, [string]$OutLog)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW10{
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
    $r = New-Object EW10+RECT
    [void][EW10]::GetWindowRect($h, [ref]$r)
    [void][EW10]::SetCursorPos($r.L + $x, $r.T + $y)
    Start-Sleep -Milliseconds 140
    [EW10]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 50
    [EW10]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
}

function Move-Rel([IntPtr]$h, [int]$x, [int]$y) {
    $r = New-Object EW10+RECT
    [void][EW10]::GetWindowRect($h, [ref]$r)
    [void][EW10]::SetCursorPos($r.L + $x, $r.T + $y)
}

Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 600

$p = Start-Process -FilePath $JavaExe -ArgumentList @('-jar', $Jar) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出"; exit 1 }
    $h = [EW10]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW10]::FoundW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

[void][EW10]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400
[void][EW10]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
[void][EW10]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 2200

Click-Rel $h 900 300 | Out-Null
Start-Sleep -Milliseconds 300
Click-Rel $h 50 668 | Out-Null
Start-Sleep -Milliseconds 900
Click-Rel $h 762 498 | Out-Null
Start-Sleep -Milliseconds 1600

$log = Join-Path $env:TEMP "jwh-tile-fx.log"
$samples = New-Object System.Collections.Generic.List[string]
function Sample([string]$tag) {
    for ($k = 0; $k -lt 8; $k++) {
        if (Test-Path -LiteralPath $log) {
            try {
                $s = [IO.File]::ReadAllText($log)
                if ($s) { $samples.Add("$tag | $s"); }
            } catch {}
        }
        Start-Sleep -Milliseconds 120
    }
}

# 1) 悬停扫过导航栏（只 hover，不点击）
Sample "idle"
$navY = @(115, 227, 339, 451, 563, 675)
for ($round = 0; $round -lt 3; $round++) {
    foreach ($y in $navY) {
        Move-Rel $h 60 $y
        Start-Sleep -Milliseconds 70
        Move-Rel $h 78 ($y + 4)
        Start-Sleep -Milliseconds 70
    }
}
Sample "hover"

# 2) 真实点击导航离开再回来
Click-Rel $h 50 115 | Out-Null     # 主页
Start-Sleep -Milliseconds 900
Click-Rel $h 50 668 | Out-Null     # 更多
Start-Sleep -Milliseconds 800
Click-Rel $h 762 498 | Out-Null    # 团队鸣谢
Sample "switch"

$samples | Out-File -LiteralPath $OutLog -Encoding utf8
"samples=" + $samples.Count

$p.CloseMainWindow() | Out-Null
Start-Sleep -Seconds 2
if (-not $p.HasExited) { $p.Kill() }
"已关闭实例"

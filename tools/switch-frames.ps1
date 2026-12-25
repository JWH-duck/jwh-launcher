param([string]$Jar, [string]$JavaExe, [string]$OutDir, [int]$IntervalMs = 45, [int]$Count = 14)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;
public static class EW7{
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
    $r = New-Object EW7+RECT
    [void][EW7]::GetWindowRect($h, [ref]$r)
    [void][EW7]::SetCursorPos($r.L + $x, $r.T + $y)
    Start-Sleep -Milliseconds 150
    [EW7]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 50
    [EW7]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
}

function Shot([IntPtr]$h, [string]$path) {
    $r = New-Object EW7+RECT
    [void][EW7]::GetWindowRect($h, [ref]$r)
    $cw = $r.R - $r.L; $ch = $r.B - $r.T
    $bmp = New-Object System.Drawing.Bitmap $cw, $ch
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $hdc = $g.GetHdc()
    [void][EW7]::PrintWindow($h, $hdc, 2)
    $g.ReleaseHdc($hdc); $g.Dispose()
    $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}

function Burst([IntPtr]$h, [string]$tag) {
    for ($i = 0; $i -lt $Count; $i++) {
        $p = Join-Path $OutDir ("{0}-{1:d2}.png" -f $tag, $i)
        Shot $h $p
        Start-Sleep -Milliseconds $IntervalMs
    }
    "  burst $tag done"
}

if (-not (Test-Path -LiteralPath $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }

Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 600

$p = Start-Process -FilePath $JavaExe -ArgumentList @('-jar', $Jar) -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $p.Refresh()
    if ($p.HasExited) { "进程提前退出（exit=$($p.ExitCode)）"; exit 1 }
    $h = [EW7]::Find([uint32]$p.Id)
    if ($h -ne [IntPtr]::Zero -and [EW7]::FoundW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "等不到主窗口"; $p.Kill(); exit 1 }

[void][EW7]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 500
[void][EW7]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
[void][EW7]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 2200

Click-Rel $h 900 300 | Out-Null
Start-Sleep -Milliseconds 300
Click-Rel $h 50 668 | Out-Null      # 更多
Start-Sleep -Milliseconds 1000

Click-Rel $h 762 498 | Out-Null     # 团队鸣谢
Burst $h "in"                        # 进入页面瞬间
Start-Sleep -Milliseconds 1500
Burst $h "idle"                      # 稳定态
Click-Rel $h 50 668 | Out-Null      # 切回「更多」
Burst $h "out"                       # 切出瞬间
Start-Sleep -Milliseconds 1200
Click-Rel $h 762 498 | Out-Null     # 再进
Burst $h "re"
Start-Sleep -Milliseconds 1200

$p.CloseMainWindow() | Out-Null
Start-Sleep -Seconds 2
if (-not $p.HasExited) { $p.Kill() }
"已关闭实例"

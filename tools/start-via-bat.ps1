param([string]$Out = "$env:TEMP\launcher-bat.png")

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;using System.Runtime.InteropServices;using System.Collections.Generic;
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
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int L,T,R,B;}
 public static List<uint> Pids = new List<uint>();
 public static IntPtr Found=IntPtr.Zero; public static int FW=0, FH=0;
 public static bool CB(IntPtr h,IntPtr l){
   uint q; GetWindowThreadProcessId(h,out q);
   if(!Pids.Contains(q)) return true;
   if(!IsWindowVisible(h)) return true;
   RECT r; GetWindowRect(h,out r); int w=r.R-r.L,ht=r.B-r.T;
   if(w<900||ht<600) return true;
   if(w*ht>FW*FH){FW=w;FH=ht;Found=h;}
   return true;
 }
 public static IntPtr Find(uint[] ids){
   Pids.Clear(); Pids.AddRange(ids);
   Found=IntPtr.Zero; FW=0; FH=0;
   EnumWindows(CB,IntPtr.Zero);
   return Found;
 }
}
"@

Get-Process java, javaw -ErrorAction SilentlyContinue | ForEach-Object { try { $_.Kill() } catch {} }
Start-Sleep -Milliseconds 700

$bat = "C:\Users\33095\Doubao\chats\2026-10-21\new-chat\启动测试.bat"
Start-Process -FilePath "cmd.exe" -ArgumentList "/c", "`"$bat`"" -WindowStyle Hidden

$h = [IntPtr]::Zero
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep -Milliseconds 500
    $pids = @(Get-Process java, javaw -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Id)
    if ($pids.Count -eq 0) { continue }
    $h = [EW7]::Find([uint32[]]$pids)
    if ($h -ne [IntPtr]::Zero -and [EW7]::FW -ge 1000) { break }
}
if ($h -eq [IntPtr]::Zero) { "没能找到启动器窗口"; exit 1 }

[void][EW7]::ShowWindow($h, 9)
Start-Sleep -Milliseconds 400
[void][EW7]::SetWindowPos($h, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040)
Start-Sleep -Milliseconds 4500

$r = New-Object EW7+RECT
[void][EW7]::GetWindowRect($h, [ref]$r)
$cw = $r.R - $r.L; $ch = $r.B - $r.T
$bmp = New-Object System.Drawing.Bitmap $cw, $ch
$g = [System.Drawing.Graphics]::FromImage($bmp)
$hdc = $g.GetHdc()
[void][EW7]::PrintWindow($h, $hdc, 2)
$g.ReleaseHdc($hdc); $g.Dispose()
$bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
$bmp.Dispose()
"saved $Out ($((Get-Item -LiteralPath $Out).Length) B) ${cw}x${ch}"
"启动器保持运行，窗口已放到副屏"

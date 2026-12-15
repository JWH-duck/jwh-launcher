param([int]$ProcId, [int]$RelX, [int]$RelY)

Add-Type @"
using System;using System.Runtime.InteropServices;
public static class ClickW{
 [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc f,IntPtr l);
 public delegate bool EnumWindowsProc(IntPtr h,IntPtr l);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint p);
 [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
 [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h,out RECT r);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x,int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint dx,uint dy,uint d,IntPtr e);
 [StructLayout(LayoutKind.Sequential)] public struct RECT{public int Left,Top,Right,Bottom;}
 public static IntPtr Found=IntPtr.Zero; public static uint Target;
 public static bool CB(IntPtr h,IntPtr l){uint p;GetWindowThreadProcessId(h,out p);if(p==Target&&IsWindowVisible(h)){RECT r;GetWindowRect(h,out r);if((r.Right-r.Left)>100&&(r.Bottom-r.Top)>100){Found=h;}}return true;}
 public static IntPtr Find(uint pid){Target=pid;Found=IntPtr.Zero;EnumWindows(CB,IntPtr.Zero);return Found;}
 public static string Click(int x,int y){SetCursorPos(x,y);return "pos";}
}
"@

$h = [ClickW]::Find([uint32]$ProcId)
if ($h -eq [IntPtr]::Zero) { Write-Output 'NO WINDOW'; exit 1 }
[void][ClickW]::SetForegroundWindow($h)
Start-Sleep -Milliseconds 600
$r = New-Object ClickW+RECT
[void][ClickW]::GetWindowRect($h, [ref]$r)
$sx = $r.Left + $RelX
$sy = $r.Top + $RelY
[void][ClickW]::SetCursorPos($sx, $sy)
Start-Sleep -Milliseconds 400
[ClickW]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
Start-Sleep -Milliseconds 150
[ClickW]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
Write-Output ("CLICK=" + $sx + "," + $sy + " RECT=" + $r.Left + "," + $r.Top)

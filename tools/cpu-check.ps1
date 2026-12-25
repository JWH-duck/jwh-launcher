$ErrorActionPreference = 'Stop'
$jar = "C:\Users\33095\Doubao\chats\2026-10-21\new-chat\jwh-launcher\target\JWH-Launcher.jar"
$java = "C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\java.exe"

Get-Process javaw, java -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -like '*JWH*' } | Stop-Process -Force -ErrorAction SilentlyContinue

$p = Start-Process -FilePath $java -ArgumentList '-jar', "`"$jar`"" -PassThru -WindowStyle Minimized
Start-Sleep -Seconds 14

# 摆到副屏
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class W {
  [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
}
"@
$proc = Get-Process -Id $p.Id
for ($i = 0; $i -lt 20; $i++) {
    $proc.Refresh()
    if ($proc.MainWindowHandle -ne [IntPtr]::Zero) { break }
    Start-Sleep -Milliseconds 500
}
[W]::ShowWindow($proc.MainWindowHandle, 9) | Out-Null
[W]::SetWindowPos($proc.MainWindowHandle, [IntPtr]::Zero, 333, -910, 1136, 739, 0x0040) | Out-Null
Start-Sleep -Seconds 6

$cores = [Environment]::ProcessorCount
$t0 = (Get-Process -Id $p.Id).CPU
Start-Sleep -Seconds 6
$t1 = (Get-Process -Id $p.Id).CPU
$used = ($t1 - $t0) / 6.0 * 100.0 / $cores
$line = "cores=$cores cpu_total={0:N2}%  (单核口径 {1:N1}%)  mem={2:N0}MB" -f $used, ($used * $cores), ((Get-Process -Id $p.Id).WorkingSet64 / 1MB)
$line | Out-File -FilePath "$env:TEMP\jwh-cpu.txt" -Encoding utf8
$p | Stop-Process -Force -ErrorAction SilentlyContinue
$line

$ErrorActionPreference = 'Stop'
$raw = [IO.File]::ReadAllText("$env:TEMP\nf-chain.cmd", [Text.Encoding]::UTF8)
$parts = $raw -split "`0"
$firstLine = ($parts[0] -split "`n")[0]
$workdir = ($firstLine -replace '^WORKDIR=', '').Trim()
$wd = (Resolve-Path -LiteralPath $workdir).Path

$args2 = @()
for ($i = 1; $i -lt $parts.Count; $i++) {
    $t = $parts[$i]
    if ($i -eq 1) { $t = ($parts[1] -split "`n")[-1] }
    if ($t) { $args2 += $t }
}

$quoted = ($args2 | ForEach-Object { '"' + $_ + '"' }) -join ' '
$bat = '@echo off' + "`r`n" + 'cd /d "' + $wd + '"' + "`r`n" +
       '"C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\java.exe" ' + $quoted +
       ' > "' + $env:TEMP + '\nf-bat.out.log" 2>&1' + "`r`n"
[IO.File]::WriteAllText("$env:TEMP\nf-run.bat", $bat, (New-Object System.Text.UTF8Encoding($false)))

Write-Output ("BATLEN=" + $bat.Length + " ARGC=" + $args2.Count)

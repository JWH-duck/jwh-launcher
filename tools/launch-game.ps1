param(
    [string]$CmdFile = "$env:TEMP\nf-chain.cmd"
)

$ErrorActionPreference = 'Stop'

$raw = [IO.File]::ReadAllText($CmdFile, [Text.Encoding]::UTF8)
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

# java @argfile: 反斜杠在引号内是转义符，统一换成正斜杠，Windows 版 Java 可直接识别
$sb = New-Object System.Text.StringBuilder
foreach ($a in $args2) {
    $norm = $a.Replace('\', '/')
    [void]$sb.AppendLine('"' + $norm + '"')
}
$argFile = "$env:TEMP\nf-args.txt"
[IO.File]::WriteAllText($argFile, $sb.ToString(), (New-Object System.Text.UTF8Encoding($false)))

$java = 'C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\java.exe'
$proc = Start-Process -FilePath $java -ArgumentList ('@' + $argFile) -WorkingDirectory $wd -PassThru `
    -RedirectStandardOutput "$env:TEMP\nf-game.out.log" -RedirectStandardError "$env:TEMP\nf-game.err.log"

Write-Output ("PID=" + $proc.Id + " WD=" + $wd + " ARGC=" + $args2.Count)

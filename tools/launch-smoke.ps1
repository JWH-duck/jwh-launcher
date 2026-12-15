param(
    [Parameter(Mandatory = $true)][string]$CmdFile
)

$ErrorActionPreference = 'Stop'

$raw = [IO.File]::ReadAllText($CmdFile, [Text.Encoding]::UTF8)
$parts = $raw -split "`0"
$firstLine = ($parts[0] -split "`n")[0]
$workdir = ($firstLine -replace '^WORKDIR=', '').Trim()

$args2 = @()
for ($i = 1; $i -lt $parts.Count; $i++) {
    $t = $parts[$i]
    if ($i -eq 1) { $t = ($parts[1] -split "`n")[-1] }
    if ($t) { $args2 += $t }
}

$wd = (Resolve-Path -LiteralPath $workdir).Path
$argFile = Join-Path $env:TEMP 'nf-args.txt'
$sb = New-Object System.Text.StringBuilder
foreach ($a in $args2) {
    $escaped = $a.Replace('\', '\\').Replace('"', '\"')
    [void]$sb.AppendLine('"' + $escaped + '"')
}
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText($argFile, $sb.ToString(), $utf8NoBom)

$java = 'C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\java.exe'
$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $java
$psi.Arguments = '@' + $argFile
$psi.WorkingDirectory = $wd
$psi.UseShellExecute = $false
$psi.CreateNoWindow = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$psi.StandardOutputEncoding = [Text.Encoding]::UTF8
$psi.StandardErrorEncoding = [Text.Encoding]::UTF8

$proc = [System.Diagnostics.Process]::Start($psi)
$outPath = Join-Path $env:TEMP 'nf-game.out.log'
$errPath = Join-Path $env:TEMP 'nf-game.err.log'
$outWriter = New-Object IO.StreamWriter($outPath, $false, $utf8NoBom)
$errWriter = New-Object IO.StreamWriter($errPath, $false, $utf8NoBom)
$outTask = $proc.StandardOutput.ReadToEndAsync()
$errTask = $proc.StandardError.ReadToEndAsync()
$proc.WaitForExit()
$outWriter.Write($outTask.Result)
$errWriter.Write($errTask.Result)
$outWriter.Dispose()
$errWriter.Dispose()

"PID=$($proc.Id) EXIT=$($proc.ExitCode)"

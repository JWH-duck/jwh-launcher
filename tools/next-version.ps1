<#
.SYNOPSIS
  JWH-Launcher 版本号推进器（规则：a.b.c，c 0-99 满百进 b，b 0-9 满十进 a）。

.DESCRIPTION
  读取 pom.xml 的项目版本，按规则算出下一版：
    1.1.9  -> 1.1.10
    1.1.99 -> 1.2.0
    1.9.99 -> 2.0.0
  默认只打印下一版；加 -Apply 才写回 pom.xml（同时校验旧版本号本身合法）。

.EXAMPLE
  .\tools\next-version.ps1
  .\tools\next-version.ps1 -Apply
#>
param(
    [switch]$Apply
)

$ErrorActionPreference = 'Stop'
$projDir = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$pom = Join-Path $projDir 'pom.xml'
if (-not (Test-Path -LiteralPath $pom)) { throw "找不到 pom.xml：$pom" }

$text = [IO.File]::ReadAllText($pom)
$m = [regex]::Match($text, '<groupId>com\.jwh</groupId>\s*<artifactId>jwh-launcher</artifactId>\s*<version>\s*([^<\s]+)\s*</version>')
if (-not $m.Success) { throw '无法从 pom.xml 解析项目版本号' }
$cur = $m.Groups[1].Value.Trim()

$vm = [regex]::Match($cur, '^(\d+)\.(\d+)\.(\d+)$')
if (-not $vm.Success) { throw "版本号格式必须是 a.b.c（全数字）：$cur" }
$a = [int]$vm.Groups[1].Value
$b = [int]$vm.Groups[2].Value
$c = [int]$vm.Groups[3].Value
if ($b -gt 9 -or $c -gt 99) { throw "现有版本号 $cur 已越界（b 0-9，c 0-99），请先人工修正再递增" }

$c++
if ($c -gt 99) { $c = 0; $b++ }
if ($b -gt 9) { $b = 0; $a++ }
$next = "$a.$b.$c"

if (-not $Apply) {
    Write-Output "current=$cur next=$next"
    return
}

$old = "<artifactId>jwh-launcher</artifactId>`r`n    <version>$cur</version>"
if (-not $text.Contains($old)) {
    $old = $old -replace "`r`n", "`n"
    if (-not $text.Contains($old)) { throw "在 pom.xml 中定位不到 <version>$cur</version>，未改写" }
}
$text = $text.Replace($old, ($old -replace [regex]::Escape("<version>$cur</version>"), "<version>$next</version>"))
[IO.File]::WriteAllText($pom, $text, [Text.UTF8Encoding]::new($false))
Write-Output "current=$cur next=$next applied"

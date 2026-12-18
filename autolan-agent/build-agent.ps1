# 重新构建内置联机 agent（jwh-autolan.jar）。
#
# 必须用 --release 8：agent 被注入到玩家自己的 JVM 里，实例可能是 Java 8 / 17 / 21。
# 用 21 编译（class 65）会让 Java 17 实例在进游戏前直接 UnsupportedClassVersionError。
#
# 用法：powershell -ExecutionPolicy Bypass -File autolan-agent\build-agent.ps1 [-JavaHome <jdk>]
param(
    [string]$JavaHome = "C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot"
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$javac = Join-Path $JavaHome "bin\javac.exe"
$jarTool = Join-Path $JavaHome "bin\jar.exe"
if (!(Test-Path -LiteralPath $javac)) { throw "找不到 javac：$javac（用 -JavaHome 指定 JDK）" }

$classes = Join-Path $root "build\classes8"
if (Test-Path -LiteralPath $classes) { Remove-Item -LiteralPath $classes -Recurse -Force }
New-Item -ItemType Directory -Force -Path $classes | Out-Null

$files = Get-ChildItem -LiteralPath (Join-Path $root "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& $javac --release 8 -nowarn -encoding UTF-8 -d $classes @files
if ($LASTEXITCODE -ne 0) { throw "javac 失败（exit $LASTEXITCODE）" }

$outJar = Join-Path $root "build\jwh-autolan.jar"
if (Test-Path -LiteralPath $outJar) { Remove-Item -LiteralPath $outJar -Force }
& $jarTool cfm $outJar (Join-Path $root "MANIFEST.MF") -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar 打包失败（exit $LASTEXITCODE）" }

# 校验字节码版本：52 = Java 8，必须落在 52
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($outJar)
try {
    $e = $zip.Entries | Where-Object { $_.FullName -eq "com/jwh/autolan/AutoLanAgent.class" }
    $ms = New-Object IO.MemoryStream
    $s = $e.Open(); $s.CopyTo($ms); $b = $ms.ToArray()
    $major = ($b[6] -shl 8) -bor $b[7]
    if ($major -ne 52) { throw "class 版本不对：$major（应为 52 / Java 8）" }
    Write-Output ("OK jar={0} bytes={1} AutoLanAgent.class={2} classMajor={3}" -f $outJar, (Get-Item -LiteralPath $outJar).Length, $b.Length, $major)
} finally { $zip.Dispose() }

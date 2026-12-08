param(
    [string]$Version = "1.21.11",
    [string]$SaveName = "1",
    [int]$TimeoutSec = 170,
    [string]$AgentJar = ""
)

# 真机验证：用指定版本（原版 / Fabric / Forge / NeoForge）客户端 + -javaagent 启动，
# quickPlay 直接进存档，检查 agent 是否把局域网开起来。
# 全部在临时 gameDir 里跑，不碰用户自己的 .minecraft\saves。

$ErrorActionPreference = "Stop"
$mc = Join-Path $env:APPDATA ".minecraft"
$testRoot = Join-Path $env:TEMP "jwh-lan-test"
$logOut = Join-Path $testRoot "game.out.txt"
$logErr = Join-Path $testRoot "game.err.txt"
$agentOut = Join-Path $testRoot "agent.log"
$natives = Join-Path $testRoot "natives"

if (-not $AgentJar) {
    $AgentJar = Join-Path $PSScriptRoot "build\jwh-autolan.jar"
}
if (-not (Test-Path -LiteralPath $AgentJar)) { throw "agent jar not found: $AgentJar" }

if (Test-Path -LiteralPath $testRoot) { Remove-Item -LiteralPath $testRoot -Recurse -Force }
New-Item -ItemType Directory -Path $testRoot -Force | Out-Null
New-Item -ItemType Directory -Path $natives -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $testRoot "saves") -Force | Out-Null

# 不写这份 options.txt 的话，客户端首次启动会停在 "Welcome to Minecraft!" 的
# Narrator 提示页，quickPlay 永远等不到，测试就一直是「没进世界」。
$optLines = @(
    "onboardAccessibility:false",
    "narrator:0",
    "narratorHotkey:false",
    "skipMultiplayerWarning:true",
    "pauseOnLostFocus:false",
    "tutorialStep:none"
)
[IO.File]::WriteAllLines((Join-Path $testRoot "options.txt"), $optLines, (New-Object Text.UTF8Encoding $false))

# 只复制存档副本，避免动到用户的世界
$srcSave = Join-Path $mc ("saves\" + $SaveName)
if (-not (Test-Path -LiteralPath $srcSave)) { throw "save not found: $srcSave" }
Copy-Item -LiteralPath $srcSave -Destination (Join-Path $testRoot ("saves\" + $SaveName)) -Recurse -Force

function Read-Raw($ver) {
    $p = Join-Path $mc ("versions\" + $ver + "\" + $ver + ".json")
    if (-not (Test-Path -LiteralPath $p)) { throw "version json not found: $p" }
    return (Get-Content -LiteralPath $p -Raw | ConvertFrom-Json)
}

# 递归展开 inheritsFrom，父版本在前、子版本在后
function Resolve-Version($ver) {
    $j = Read-Raw $ver
    $libs = New-Object System.Collections.Generic.List[object]
    $jvm = New-Object System.Collections.Generic.List[string]
    $game = New-Object System.Collections.Generic.List[string]
    if ($j.inheritsFrom) {
        $p = Resolve-Version $j.inheritsFrom
        foreach ($l in $p.libraries) { $libs.Add($l) }
        foreach ($a in $p.jvmArgs) { $jvm.Add($a) }
        foreach ($a in $p.gameArgs) { $game.Add($a) }
        $main = $(if ($j.mainClass) { $j.mainClass } else { $p.mainClass })
        $ai = $(if ($j.assetIndex) { $j.assetIndex } else { $p.assetIndex })
        $as = $(if ($j.assets) { $j.assets } else { $p.assets })
    } else {
        $main = $j.mainClass
        $ai = $j.assetIndex
        $as = $j.assets
    }
    if ($j.libraries) { foreach ($l in $j.libraries) { $libs.Add($l) } }
    if ($j.arguments -and $j.arguments.jvm) {
        foreach ($a in $j.arguments.jvm) { if ($a -is [string]) { $jvm.Add($a) } }
    }
    if ($j.arguments -and $j.arguments.game) {
        foreach ($a in $j.arguments.game) { if ($a -is [string]) { $game.Add($a) } }
    }
    return [pscustomobject]@{
        mainClass  = $main
        assetIndex = $ai
        assets     = $as
        libraries  = $libs
        jvmArgs    = $jvm
        gameArgs   = $game
    }
}

function Test-Allowed($lib) {
    if (-not $lib.rules) { return $true }
    $allow = $false
    foreach ($r in $lib.rules) {
        $os = $r.os
        if ($r.action -eq "allow") {
            if (-not $os -or $os.name -eq "windows") { $allow = $true }
        } elseif ($r.action -eq "disallow") {
            if ($os -and $os.name -eq "windows") { $allow = $false }
        }
    }
    return $allow
}

# 没有 downloads 字段时，按 maven 坐标推路径
function Get-LibPath($lib) {
    if ($lib.downloads -and $lib.downloads.artifact -and $lib.downloads.artifact.path) {
        return $lib.downloads.artifact.path
    }
    $n = $lib.name
    if (-not $n) { return $null }
    $parts = $n.Split(":")
    if ($parts.Length -lt 3) { return $null }
    $g = $parts[0].Replace(".", "/")
    $a = $parts[1]
    $v = $parts[2]
    $file = "$a-$v.jar"
    if ($parts.Length -ge 4 -and $parts[3]) { $file = "$a-$v-$($parts[3]).jar" }
    return "$g/$a/$v/$file"
}

$res = Resolve-Version $Version

$cp = New-Object System.Collections.Generic.List[string]
# 加载器版本目录里通常没有 jar，游戏本体在加载器 inheritsFrom 指向的版本里
$vjar = $null
$cur = $Version
for ($i = 0; $i -lt 6 -and $cur; $i++) {
    $cand = Join-Path $mc ("versions\" + $cur + "\" + $cur + ".jar")
    if (Test-Path -LiteralPath $cand) { $vjar = $cand; break }
    $jj = Read-Raw $cur
    $cur = $jj.inheritsFrom
}
if ($vjar) { $cp.Add($vjar) } else { throw "version jar not found for $Version" }
$nativesJars = New-Object System.Collections.Generic.List[string]

foreach ($lib in $res.libraries) {
    if (-not (Test-Allowed $lib)) { continue }
    $path = Get-LibPath $lib
    if (-not $path) { continue }
    $full = Join-Path $mc ("libraries\" + ($path -replace "/", "\"))
    if (-not (Test-Path -LiteralPath $full)) {
        Write-Host ("missing lib: " + $full)
        continue
    }
    $isNative = $false
    if ($lib.name -and $lib.name -match "natives-windows") { $isNative = $true }
    if ($lib.natives -and $lib.natives.windows) { $isNative = $true }
    if ($isNative) { $nativesJars.Add($full) }
    $cp.Add($full)
}

foreach ($nj in $nativesJars) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($nj)
    try {
        foreach ($e in $zip.Entries) {
            if ($e.Name -eq "") { continue }
            $dest = Join-Path $natives $e.Name
            [IO.Compression.ZipFileExtensions]::ExtractToFile($e, $dest, $true)
        }
    } finally { $zip.Dispose() }
}

$assets = Join-Path $mc "assets"
$assetIndex = $res.assetIndex.id
$java = "C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\java.exe"
if (-not (Test-Path -LiteralPath $java)) { throw "java not found" }

$cpStr = ($cp -join ";")

function Subst($s) {
    if (-not $s) { return "" }
    $s = $s.Replace('${library_directory}', (Join-Path $mc "libraries"))
    $s = $s.Replace('${classpath_separator}', ';')
    $s = $s.Replace('${version_name}', $Version)
    $s = $s.Replace('${natives_directory}', $natives)
    $s = $s.Replace('${game_directory}', $testRoot)
    $s = $s.Replace('${assets_root}', (Join-Path $mc "assets"))
    $s = $s.Replace('${assets_index_name}', $assetIndex)
    $s = $s.Replace('${classpath}', $cpStr)
    $s = $s.Replace('${launcher_name}', 'jwh-test')
    $s = $s.Replace('${launcher_version}', '1.0')
    $s = $s.Replace('${auth_player_name}', 'LanTest')
    $s = $s.Replace('${auth_uuid}', '00000000000000000000000000000001')
    $s = $s.Replace('${auth_access_token}', '0')
    $s = $s.Replace('${auth_session}', '0')
    $s = $s.Replace('${user_type}', 'legacy')
    $s = $s.Replace('${version_type}', 'release')
    $s = $s.Replace('${clientid}', '')
    $s = $s.Replace('${auth_xuid}', '')
    return $s
}

# JVM 参数：做占位符替换；-cp/--class-path 成对跳过（classpath 由我们自己拼）
$jvmExtra = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $res.jvmArgs.Count; $i++) {
    $a1 = $res.jvmArgs[$i]
    if (-not $a1) { continue }
    if ($a1 -eq "-cp" -or $a1 -eq "-classpath" -or $a1 -eq "--class-path") { $i++; continue }
    $a1 = Subst $a1
    if ($a1 -match '\$\{') { continue }
    # Fabric 的 -DFabricMcEmu= net.minecraft... 带前导空格，直接传给 JVM 会被拆成两个参数
    if ($a1 -match '^-DFabricMcEmu=') { $a1 = "-DFabricMcEmu=" + ($a1 -replace '^-DFabricMcEmu=\s*', '').Trim() }
    $jvmExtra.Add($a1)
}

# 加载器自己的 game 参数（Forge 的 --launchTarget 等），跳过我们手工管理的账号/目录类参数
$managed = @('--username', '--version', '--gameDir', '--assetsDir', '--assetIndex', '--uuid',
    '--accessToken', '--clientId', '--xuid', '--userType', '--versionType',
    '--quickPlaySingleplayer', '--demo', '--width', '--height', '--fullscreen')
$gameExtra = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $res.gameArgs.Count; $i++) {
    $g = $res.gameArgs[$i]
    if (-not $g) { continue }
    if ($managed -contains $g) { $i++; continue }
    $g = Subst $g
    if ($g -match '\$\{') { continue }
    if ($g -eq "") { continue }
    $gameExtra.Add($g)
}

$a = @()
$a += "-Xmx2G"
$a += "-javaagent:$AgentJar=out=$agentOut"
$a += "-Djava.library.path=$natives"
$a += "-Dorg.lwjgl.librarypath=$natives"
$a += "-Dminecraft.launcher.brand=jwh-test"
$a += "-Dminecraft.launcher.version=1.0"
foreach ($x in $jvmExtra) { $a += $x }
if ($res.mainClass -like "*fabricmc*") { $a += "-Dfabric.gameJarPath=$vjar" }
$a += "-cp"
$a += "`"$cpStr`""
$a += $res.mainClass
foreach ($x in $gameExtra) { $a += $x }
$a += "--username"; $a += "LanTest"
$a += "--version"; $a += $Version
$a += "--gameDir"; $a += "`"$testRoot`""
$a += "--assetsDir"; $a += "`"$assets`""
$a += "--assetIndex"; $a += $assetIndex
$a += "--uuid"; $a += "00000000000000000000000000000001"
$a += "--accessToken"; $a += "0"
$a += "--userType"; $a += "legacy"
$a += "--versionType"; $a += "release"
$a += "--quickPlaySingleplayer"; $a += $SaveName

Write-Host ("mainClass=" + $res.mainClass)
Write-Host ("cp entries=" + $cp.Count + " jvmExtra=" + ($jvmExtra -join " "))
[IO.File]::WriteAllText((Join-Path $testRoot "launch.txt"), (($a -join "`r`n") + "`r`n---`r`nCPCOUNT=" + $cp.Count + "`r`nRESLIB=" + $res.libraries.Count + "`r`nCPLEN=" + $cpStr.Length))

$sw = [Diagnostics.Stopwatch]::StartNew()
$p = Start-Process -FilePath $java -ArgumentList $a -PassThru -RedirectStandardOutput $logOut -RedirectStandardError $logErr -WindowStyle Minimized
Write-Host ("launched pid=" + $p.Id)

$ready = $false
$port = 0
while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
    Start-Sleep -Milliseconds 1000
    if (Test-Path -LiteralPath $agentOut) {
        $txt = Get-Content -LiteralPath $agentOut -Raw -ErrorAction SilentlyContinue
        if ($txt -match "READY port=(\d+)") {
            $port = [int]$Matches[1]
            $ready = $true
            break
        }
    }
    if ($p.HasExited -and $sw.Elapsed.TotalSeconds -gt 8) {
        Write-Host "game exited early"
        break
    }
}

$listening = $false
if ($ready) {
    $conn = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue
    $listening = ($null -ne $conn)
    Write-Host ("READY port=" + $port + " listening=" + $listening)
} else {
    Write-Host "NOT READY within timeout"
}

try { if (-not $p.HasExited) { $p.Kill() } } catch { }

$result = @()
$result += "VERSION=" + $Version
$result += "MAIN=" + $res.mainClass
$result += "READY=" + $ready
$result += "PORT=" + $port
$result += "LISTENING=" + $listening
$result += "ELAPSED=" + [int]$sw.Elapsed.TotalSeconds
$result += "AGENT_LOG=" + $agentOut
[IO.File]::WriteAllText((Join-Path $testRoot "result.txt"), ($result -join "`r`n"))
Write-Host ($result -join " | ")

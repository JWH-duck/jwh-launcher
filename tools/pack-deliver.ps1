<#
.SYNOPSIS
  JWH-Launcher 交付打包：离线构建 jar -> jpackage app-image -> 外置资源 -> 应用全量 zip + 源码 zip。

.DESCRIPTION
  版本号单一来源为工程根 pom.xml 的 <version>，本脚本自动解析，不再手动填写。
  产出（输出目录默认为工程根的上级）：
    JWH-Launcher-v<版本>.zip      应用全量包（exe + app jar + 外置资源 + licenses）
    JWH-Launcher-src-v<版本>.zip  完整源码包（含工程、配套房间服务/Cloudflare 目录，若存在）

.PARAMETER SkipBuild
  跳过 mvnw 离线构建，复用 target\JWH-Launcher.jar。默认先执行离线 package。

.PARAMETER OutDir
  产物输出目录。默认工程根的上级（交付目录）。

.PARAMETER Jpackage
  jpackage.exe 路径。默认 JDK 21 安装目录下的 jpackage。

.PARAMETER RoomService
  配套房间服务目录。默认交付目录下 jwh-room-service；不存在则跳过打包进源码包。

.PARAMETER RoomCloudflare
  配套 Cloudflare 目录。默认交付目录下 jwh-room-cloudflare；不存在则跳过。

.PARAMETER RoomSkin
  房间换肤头像 Worker 目录。默认交付目录下 jwh-room-skin；不存在则跳过。

.EXAMPLE
  .\tools\pack-deliver.ps1
  .\tools\pack-deliver.ps1 -SkipBuild
#>

param(
    [switch]$SkipBuild,
    [string]$OutDir,
    [string]$Jpackage,
    [string]$Jlink,
    [string]$RoomService,
    [string]$RoomCloudflare,
    [string]$RoomSkin
)

$ErrorActionPreference = "Stop"
# 补回 System32（部分运行环境 PATH 中 %SystemRoot% 未展开，导致 robocopy 等系统命令找不到）
$env:Path = "C:\Windows\System32;" + $env:Path
Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.IO.Compression

# ---------- 路径推导 ----------
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projDir   = Split-Path -Parent $scriptDir
if (-not $OutDir)          { $OutDir = Split-Path -Parent $projDir }
if (-not $RoomService)     { $RoomService     = Join-Path $OutDir "jwh-room-service" }
if (-not $RoomCloudflare)  { $RoomCloudflare  = Join-Path $OutDir "jwh-room-cloudflare" }
if (-not $RoomSkin)        { $RoomSkin        = Join-Path $OutDir "jwh-room-skin" }
if (-not $Jpackage)        { $Jpackage = "C:\Program Files\Microsoft\jdk-21.0.10.7-hotspot\bin\jpackage.exe" }
if (-not $Jlink)           { $Jlink    = Join-Path (Split-Path -Parent $Jpackage) "jlink.exe" }

# ---------- 版本号：单一来源 pom.xml ----------
function Read-PomVersion([string]$projRoot) {
    $pom = Join-Path $projRoot 'pom.xml'
    if (-not (Test-Path -LiteralPath $pom)) { throw "找不到 pom.xml：$pom" }
    $text = [IO.File]::ReadAllText($pom)
    $m = [regex]::Match($text, '<groupId>com\.jwh</groupId>\s*<artifactId>jwh-launcher</artifactId>\s*<version>\s*([^<\s]+)\s*</version>')
    if (-not $m.Success) { throw "无法从 pom.xml 解析项目版本号" }
    return $m.Groups[1].Value.Trim()
}
$ver = Read-PomVersion $projDir
Write-Output "==> 交付版本 v$ver（来自 pom.xml）"

$jar      = Join-Path $projDir "target\JWH-Launcher.jar"
$icon     = Join-Path $projDir "src\main\resources\icon.ico"
$resSrc   = Join-Path $projDir "src\main\resources"
if (-not (Test-Path -LiteralPath $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
$appZip   = Join-Path $OutDir "JWH-Launcher-v$ver.zip"
$srcZip   = Join-Path $OutDir "JWH-Launcher-src-v$ver.zip"
$dist     = Join-Path $env:TEMP "jwh-pack-dist"
$inputDir = Join-Path $env:TEMP "jwh-pack-input"
$srcStage = Join-Path $env:TEMP "JWH-Launcher-src"

# ---------- STEP1 离线构建 ----------
if (-not $SkipBuild) {
    Write-Output "STEP1 mvnw offline package"
    $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $Jpackage)
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    Push-Location $projDir
    try {
        & .\mvnw.cmd -o -q package -DskipTests
        if ($LASTEXITCODE -ne 0) { throw "mvnw 构建失败，EXIT=$LASTEXITCODE" }
    } finally { Pop-Location }
}
if (-not (Test-Path -LiteralPath $jar)) { throw "target jar 缺失：$jar" }
Write-Output ("JAR=" + (Get-Item -LiteralPath $jar).Length + " mtime=" + (Get-Item -LiteralPath $jar).LastWriteTime)

# ---------- STEP2 准备输入目录 ----------
Write-Output "STEP2 prepare input dir"
foreach ($d in @($inputDir, $srcStage)) {
    if (Test-Path -LiteralPath $d) { Remove-Item -LiteralPath $d -Recurse -Force }
    New-Item -ItemType Directory -Path $d | Out-Null
}
if (Test-Path -LiteralPath $dist) { Remove-Item -LiteralPath $dist -Recurse -Force }
New-Item -ItemType Directory -Path $dist | Out-Null
Copy-Item -LiteralPath $jar  -Destination $inputDir
Copy-Item -LiteralPath $icon -Destination $inputDir

# ---------- STEP2b 精简运行时（jlink 裁剪） ----------
# jpackage 不带 --runtime-image 时会把整套 JDK（约 150 MB，modules 单文件 114 MB）原样打进 app-image。
# 启动器只用得上 JavaFX + HTTP + TLS + zip 这几块，这里用 jlink 按白名单裁一遍（约 50 MB），
# 再用 --runtime-image 交给 jpackage，安装体积省约 100 MB。
# 模块清单来源：jdeps --print-module-deps 的结果 + 反射/服务加载补齐项 + 启动游戏侧常用模块
#   jdk.crypto.ec / jdk.crypto.cryptoki   TLS 的 ECDHE 套件与密钥库（缺了所有 https 握手失败）
#   jdk.charsets                           GBK/GB18030 文本（老配置、整合包清单里有）
#   jdk.zipfs                              jar/zip 文件系统
#   jdk.localedata                         中文/英文区域数据（--include-locales 只保留这两类）
#   java.xml / java.sql / java.naming / java.scripting / java.prefs / java.rmi / java.security.*
#                                          Minecraft 与常见 mod 运行时会用到的模块，成本合计不到 2 MB
# 不打包的重模块：jdk.jshell / jdk.javadoc / jdk.jlink / jdk.jdeps / jdk.jartool / jdk.hotspot.agent
#   等工具链与诊断模块（启动器与游戏都用不到），这一刀就是 100 MB 的来源。
Write-Output "STEP2b jlink slim runtime"
$rtSlim = Join-Path $projDir "build\runtime-slim"
if (Test-Path -LiteralPath $rtSlim) { Remove-Item -LiteralPath $rtSlim -Recurse -Force }
New-Item -ItemType Directory -Path (Split-Path -Parent $rtSlim) -Force | Out-Null
$slimMods = @(
    "java.base", "java.compiler", "java.datatransfer", "java.desktop", "java.instrument",
    "java.logging", "java.management", "java.management.rmi", "java.naming", "java.net.http",
    "java.prefs", "java.rmi", "java.scripting", "java.security.jgss", "java.security.sasl",
    "java.sql", "java.sql.rowset", "java.transaction.xa", "java.xml", "java.xml.crypto",
    "jdk.charsets", "jdk.crypto.ec", "jdk.crypto.cryptoki", "jdk.dynalink", "jdk.httpserver",
    "jdk.jfr", "jdk.management", "jdk.management.agent", "jdk.net", "jdk.nio.mapmode",
    "jdk.unsupported", "jdk.zipfs", "jdk.localedata"
) -join ","
$jlinkOut = Join-Path $env:TEMP "jwh-jlink-out.txt"
$jlinkErr = Join-Path $env:TEMP "jwh-jlink-err.txt"
$jlProc = Start-Process -FilePath $Jlink -NoNewWindow -Wait -PassThru `
    -ArgumentList @("--add-modules", $slimMods, "--strip-debug", "--no-header-files", "--no-man-pages",
        "--compress=2", "--include-locales=zh-CN,zh-Hans,en-US,en", "--output", $rtSlim) `
    -RedirectStandardOutput $jlinkOut -RedirectStandardError $jlinkErr
if ($jlProc.ExitCode -ne 0) {
    Write-Output ("JLINK-FAILED=" + $jlProc.ExitCode)
    if (Test-Path -LiteralPath $jlinkErr) { Write-Output ([IO.File]::ReadAllText($jlinkErr)) }
    exit 1
}
$rtSlimBytes = (Get-ChildItem -LiteralPath $rtSlim -Recurse -File | Measure-Object -Property Length -Sum).Sum
Write-Output ("RUNTIME-SLIM=" + [math]::Round($rtSlimBytes / 1MB, 1) + " MB")
if ($rtSlimBytes -gt 80MB) { Write-Output "CHECK-FAIL slim runtime still larger than 80 MB"; exit 1 }

# ---------- STEP3 jpackage app-image ----------
Write-Output "STEP3 jpackage app-image"
$exe = Join-Path $dist "JWH-Launcher\JWH-Launcher.exe"
& $Jpackage --type app-image --input $inputDir --main-jar "JWH-Launcher.jar" --main-class "com.jwh.launcher.Main" `
    --runtime-image $rtSlim `
    --dest $dist --app-version $ver --name "JWH-Launcher" --icon $icon --java-options "-Dfile.encoding=UTF-8"
if ($LASTEXITCODE -ne 0) { Write-Output "JPACKAGE-FAILED=$LASTEXITCODE"; exit 1 }
$appRoot = Join-Path $dist "JWH-Launcher"
if (-not (Test-Path -LiteralPath $exe)) { Write-Output "EXE-MISSING"; exit 1 }
Write-Output ("EXE=" + (Get-Item -LiteralPath $exe).Length)

# ---------- STEP3.5 回填 java.exe / javaw.exe ----------
# jpackage 生成 app-image 时会用 jlink --strip-native-commands，把 runtime\bin\java.exe、
# javaw.exe 剥掉，只剩 launcher 用的 java.dll / server\jvm.dll。后果是启动器 JavaFinder
# 扫描 java.home\bin\java.exe 找不到，内置的 JDK 21 无法被识别，新玩家被迫去装 Java。
# 这里从打包用的 JDK 回填这两个 50 KB 的启动器入口，让内置 21 可直接跑游戏。
Write-Output "STEP3.5 restore java.exe / javaw.exe into bundled runtime"
$jdkHome = Split-Path -Parent (Split-Path -Parent $Jpackage)
$rtBin   = Join-Path $appRoot "runtime\bin"
if (-not (Test-Path -LiteralPath $rtBin)) { Write-Output "RUNTIME-BIN-MISSING"; exit 1 }
foreach ($n in @("java.exe", "javaw.exe")) {
    $src = Join-Path $jdkHome "bin\$n"
    if (-not (Test-Path -LiteralPath $src)) { Write-Output ("STUB-MISSING=" + $n); exit 1 }
    Copy-Item -LiteralPath $src -Destination (Join-Path $rtBin $n) -Force
    Write-Output ("RESTORED=" + $n + " " + (Get-Item -LiteralPath (Join-Path $rtBin $n)).Length)
}
# 断言：回填后的 java.exe 必须能自报 21（重定向到文件读，避免 -version 写 stderr 被 Stop 策略中断）
$probeOut = Join-Path $env:TEMP "jwh-rt-probe-out.txt"
$probeErr = Join-Path $env:TEMP "jwh-rt-probe-err.txt"
$rtJava = Join-Path $rtBin "java.exe"
$probeProc = Start-Process -FilePath $rtJava -ArgumentList "-version" -NoNewWindow -Wait -PassThru `
    -RedirectStandardOutput $probeOut -RedirectStandardError $probeErr
$probe = ""
if (Test-Path -LiteralPath $probeErr) { $probe += [IO.File]::ReadAllText($probeErr) }
if (Test-Path -LiteralPath $probeOut) { $probe += [IO.File]::ReadAllText($probeOut) }
if ($probe -notmatch "21\.0\.10") { Write-Output ("RUNTIME-PROBE-FAILED: " + $probe.Trim()); exit 1 }
Write-Output "RUNTIME-PROBE-OK"

# 断言：打包后的 runtime 仍是裁剪版（modules 单文件 < 80 MB），且关键模块在位
$rtModules = Join-Path $appRoot "runtime\lib\modules"
if (Test-Path -LiteralPath $rtModules) {
    $modMB = [math]::Round((Get-Item -LiteralPath $rtModules).Length / 1MB, 1)
    Write-Output ("RUNTIME-MODULES=" + $modMB + " MB")
    if ($modMB -gt 80) { Write-Output "CHECK-FAIL bundled runtime is not slim (modules > 80 MB)"; exit 1 }
}
$listOut = Join-Path $env:TEMP "jwh-rt-modules.txt"
if (Test-Path -LiteralPath $listOut) { Remove-Item -LiteralPath $listOut -Force }
Start-Process -FilePath (Join-Path $rtBin "java.exe") -ArgumentList "--list-modules" -NoNewWindow -Wait `
    -RedirectStandardOutput $listOut -RedirectStandardError (Join-Path $env:TEMP "jwh-rt-modules-err.txt") | Out-Null
$modList = if (Test-Path -LiteralPath $listOut) { [IO.File]::ReadAllText($listOut) } else { "" }
foreach ($need in @("java.desktop", "jdk.crypto.ec", "jdk.charsets", "jdk.zipfs", "jdk.localedata")) {
    if ($modList -notmatch [regex]::Escape($need)) { Write-Output ("CHECK-FAIL runtime module missing: " + $need); exit 1 }
}
Write-Output "RUNTIME-MODULES-OK"

# ---------- STEP4 licenses ----------
$appJar = Join-Path $appRoot "app\JWH-Launcher.jar"
if (-not (Test-Path -LiteralPath $appJar)) { Write-Output "APPJAR-MISSING"; exit 1 }
Copy-Item -LiteralPath (Join-Path $resSrc "THIRD_PARTY_NOTICES.txt") -Destination (Join-Path $appRoot "THIRD_PARTY_NOTICES.txt")
New-Item -ItemType Directory -Path (Join-Path $appRoot "licenses") -Force | Out-Null
Copy-Item -LiteralPath (Join-Path $resSrc "licenses\Terracotta-AGPL-3.0.txt") -Destination (Join-Path $appRoot "licenses\Terracotta-AGPL-3.0.txt")

# ---------- STEP4b 外置资源 ----------
Write-Output "STEP4b external resources"
$resRoot = Join-Path $appRoot "resources"
New-Item -ItemType Directory -Path $resRoot -Force | Out-Null
foreach ($dir in @("relay", "terracotta", "music")) {
    Copy-Item -LiteralPath (Join-Path $resSrc $dir) -Destination (Join-Path $resRoot $dir) -Recurse -Force
}
foreach ($f in @(Get-ChildItem -LiteralPath $resSrc -Filter "neoform-*.jar")) { Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $resRoot $f.Name) -Force }
foreach ($f in @(Get-ChildItem -LiteralPath $resSrc -Filter "neoforge-*.jar")) { Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $resRoot $f.Name) -Force }
Copy-Item -LiteralPath (Join-Path $resSrc "authlib-injector.jar") -Destination (Join-Path $resRoot "authlib-injector.jar") -Force

# 私密外置凭据（不进源码仓 / 源码包）：存在则注入到 jar 旁，供正版登录运行时读取
$authJson = Join-Path $projDir ".secret\microsoft-auth.json"
if (Test-Path -LiteralPath $authJson) {
    Copy-Item -LiteralPath $authJson -Destination (Join-Path $appRoot "app\microsoft-auth.json") -Force
    Write-Output "AUTH-JSON injected to app dir"
} else {
    Write-Output "AUTH-JSON missing (bundle built-in client id absent)"
}

# CurseForge 开发者 Key（不进源码仓 / 源码包）：存在则注入到 jar 旁，供整合包内容下载
$cfKeyJson = Join-Path $projDir ".secret\curseforge-key.json"
if (Test-Path -LiteralPath $cfKeyJson) {
    Copy-Item -LiteralPath $cfKeyJson -Destination (Join-Path $appRoot "app\curseforge-key.json") -Force
    Write-Output "CF-KEY injected to app dir"
} else {
    Write-Output "CF-KEY missing (CurseForge pack content download unavailable)"
}

$relayN = @(Get-ChildItem (Join-Path $resRoot "relay") -File).Count
$teraN  = @(Get-ChildItem (Join-Path $resRoot "terracotta") -File).Count
$musicN = @(Get-ChildItem (Join-Path $resRoot "music") -File).Count
$neoN   = @(Get-ChildItem $resRoot -Filter "neoform-*.jar").Count
$nfN    = @(Get-ChildItem $resRoot -Filter "neoforge-*.jar").Count
$agentN = @(Test-Path (Join-Path $resRoot "authlib-injector.jar"))
Write-Output ("EXT relay=$relayN terracotta=$teraN music=$musicN neoform=$neoN neoforge=$nfN agent=$agentN")
if ($relayN -lt 4 -or $teraN -lt 2 -or $musicN -lt 13 -or $neoN -lt 4 -or $nfN -lt 3 -or -not $agentN) { Write-Output "CHECK-FAIL external resources incomplete"; exit 1 }

# ---------- STEP5 打应用 zip ----------
Write-Output "STEP5 zip app"
if (Test-Path -LiteralPath $appZip) { Remove-Item -LiteralPath $appZip -Force }
$sw = [Diagnostics.Stopwatch]::StartNew()
[IO.Compression.ZipFile]::CreateFromDirectory($appRoot, $appZip, [IO.Compression.CompressionLevel]::Optimal, $true)
$sw.Stop()
Write-Output ("APPZIP=" + (Get-Item -LiteralPath $appZip).Length + " in " + [int]$sw.Elapsed.TotalSeconds + "s")

# ---------- STEP5b 校验应用 zip ----------
Write-Output "STEP5b verify app zip"
$za = [IO.Compression.ZipFile]::OpenRead($appZip)
$names = $za.Entries | ForEach-Object { $_.FullName }
Write-Output ("APPZIP-ENTRIES=" + $names.Count)
$leak = $names | Where-Object { $_ -match "F:\\jj" -or $_ -match "33095" }
Write-Output ("LEAK-COUNT=" + @($leak).Count)
$jarEntry = $za.Entries | Where-Object { ($_.FullName -replace "\\", "/") -like "*app/JWH-Launcher.jar" } | Select-Object -First 1
if ($null -eq $jarEntry) { Write-Output "INNER-JAR-NOT-FOUND"; $za.Dispose(); exit 1 }
$tmpJar = Join-Path $env:TEMP "jwh-pack-inner.jar"
[IO.Compression.ZipFileExtensions]::ExtractToFile($jarEntry, $tmpJar, $true)
$za.Dispose()

$zj = [IO.Compression.ZipFile]::OpenRead($tmpJar)
$inner = $zj.Entries | ForEach-Object { $_.FullName }
$relay  = @($inner | Where-Object { $_ -like "relay/*" })
$tera   = @($inner | Where-Object { $_ -like "terracotta/*" })
$music  = @($inner | Where-Object { $_ -like "music/*" })
$neo    = @($inner | Where-Object { $_ -like "neoform-*.jar" })
$nfJar  = @($inner | Where-Object { $_ -like "neoforge-*.jar" })
$auth   = @($inner | Where-Object { $_ -eq "authlib-injector.jar" })
$webkit = @($inner | Where-Object { $_ -like "*jfxwebkit*" -or $_ -like "*javafx/web*" })
$lic    = @($inner | Where-Object { $_ -like "licenses/*" })
$notice = @($inner | Where-Object { $_ -eq "THIRD_PARTY_NOTICES.txt" })
$nfTxt  = @($inner | Where-Object { $_ -eq "neoforge-21.1.264-lcp.txt" -or $_ -eq "neoforge-21.1.264-natives.txt" })
$updCls = @($inner | Where-Object { ($_ -replace "\\", "/") -eq "com/jwh/launcher/update/Updater.class" })
$verCls = @($inner | Where-Object { ($_ -replace "\\", "/") -eq "com/jwh/launcher/Versions.class" })
$resCls = @($inner | Where-Object { ($_ -replace "\\", "/") -eq "com/jwh/launcher/util/Resources.class" })
$mediaCls = @($inner | Where-Object { $_ -like "javafx/scene/media/*" })
$verProps = @($inner | Where-Object { $_ -eq "version.properties" })
Write-Output ("JAR relay=$($relay.Count) terracotta=$($tera.Count) music=$($music.Count) neoform=$($neo.Count) neoforgeJar=$($nfJar.Count) authlib=$($auth.Count) webkit=$($webkit.Count)")
Write-Output ("JAR licenses=$($lic.Count) notice=$($notice.Count) nfTxt=$($nfTxt.Count) updater=$($updCls.Count) versions=$($verCls.Count) resources=$($resCls.Count) media=$($mediaCls.Count) verProps=$($verProps.Count)")
if ($relay.Count -gt 0 -or $tera.Count -gt 0 -or $music.Count -gt 0 -or $neo.Count -gt 0 -or $nfJar.Count -gt 0 -or $auth.Count -gt 0) { Write-Output "CHECK-FAIL big assets still inside fat jar"; $zj.Dispose(); exit 1 }
if ($webkit.Count -gt 0) { Write-Output "CHECK-FAIL jfxwebkit still packaged"; $zj.Dispose(); exit 1 }
if ($lic.Count -lt 1 -or $notice.Count -lt 1) { Write-Output "CHECK-FAIL license files missing"; $zj.Dispose(); exit 1 }
if ($nfTxt.Count -lt 2) { Write-Output "CHECK-FAIL neoforge txt lists missing"; $zj.Dispose(); exit 1 }
if ($updCls.Count -lt 1 -or $verCls.Count -lt 1 -or $resCls.Count -lt 1) { Write-Output "CHECK-FAIL Updater/Versions/Resources class missing"; $zj.Dispose(); exit 1 }
if ($mediaCls.Count -lt 1) { Write-Output "CHECK-FAIL javafx media classes missing"; $zj.Dispose(); exit 1 }
if ($verProps.Count -lt 1) { Write-Output "CHECK-FAIL version.properties missing in fat jar"; $zj.Dispose(); exit 1 }
$zj.Dispose()

# ---------- STEP6 打源码 zip ----------
Write-Output "STEP6 zip source"
# 工程根 resources/ 是 build-multiplatform 抽层脚本留下的副产物（与 src\main\resources 重复的上百 MB 二进制），
# 不属于源码，必须排除，否则源码包会凭空大一倍。
robocopy $projDir $srcStage /E /NFL /NDL /NJH /NJS /NP /XD target dist build-multiplatform .minecraft logs .creative-design .git CustomSkinLoader music ui-preview .secret .mixin.out .jwh-update config (Join-Path $projDir "com") (Join-Path $projDir "net-debug") (Join-Path $projDir "resources") /XF *.log *.class *.bak *.bak_* *.bak-* .dev.vars imgui.ini setup-jwh.iss | Out-Null
Get-ChildItem -LiteralPath $srcStage -Filter "*.png" -File | Remove-Item -Force
if (Test-Path -LiteralPath $RoomService) {
    robocopy $RoomService (Join-Path $srcStage "jwh-room-service") /E /NFL /NDL /NJH /NJS /NP /XD node_modules __pycache__ | Out-Null
}
if (Test-Path -LiteralPath $RoomCloudflare) {
    robocopy $RoomCloudflare (Join-Path $srcStage "jwh-room-cloudflare") /E /NFL /NDL /NJH /NJS /NP /XD node_modules .wrangler .dev.vars | Out-Null
}
if (Test-Path -LiteralPath $RoomSkin) {
    robocopy $RoomSkin (Join-Path $srcStage "jwh-room-skin") /E /NFL /NDL /NJH /NJS /NP /XD node_modules .wrangler .dev.vars | Out-Null
}
# 兜底：源码包不带房间服务口令
foreach ($w in @("jwh-room-skin", "jwh-room-cloudflare")) {
    $wt = Join-Path $srcStage "$w\wrangler.toml"
    if (Test-Path -LiteralPath $wt) {
        $t = [IO.File]::ReadAllText($wt) -replace '(?m)^\s*(JWH_ROOM_TOKEN|token)\s*=.*$', ''
        [IO.File]::WriteAllText($wt, $t, (New-Object Text.UTF8Encoding($false)))
    }
}
# 兜底：源码包绝不允许带出真实密钥文件
foreach ($leak in @(Get-ChildItem -LiteralPath $srcStage -Recurse -Force -Filter ".dev.vars" -File)) { Remove-Item -LiteralPath $leak.FullName -Force }
if (Test-Path -LiteralPath $srcZip) { Remove-Item -LiteralPath $srcZip -Force }
$sw2 = [Diagnostics.Stopwatch]::StartNew()
[IO.Compression.ZipFile]::CreateFromDirectory($srcStage, $srcZip, [IO.Compression.CompressionLevel]::Optimal, $true)
$sw2.Stop()
Write-Output ("SRCZIP=" + (Get-Item -LiteralPath $srcZip).Length + " in " + [int]$sw2.Elapsed.TotalSeconds + "s")

# ---------- STEP6b 校验源码 zip ----------
Write-Output "STEP6b verify source zip"
$zs = [IO.Compression.ZipFile]::OpenRead($srcZip)
$sn = $zs.Entries | ForEach-Object { $_.FullName -replace "\\", "/" }
foreach ($k in @(
    "java/com/jwh/launcher/Versions.java",
    "java/com/jwh/launcher/update/Updater.java",
    "java/com/jwh/launcher/util/Resources.java",
    "java/com/jwh/launcher/util/AutoLanInject.java",
    "autolan-agent/src/com/jwh/autolan/AutoLanAgent.java",
    "autolan-agent/src/com/jwh/autolan/Discovery.java",
    "autolan-agent/src/com/jwh/autolan/Io.java",
    "autolan-agent/build-agent.ps1",
    "resources/autolan/jwh-autolan.jar",
    "java/com/jwh/launcher/ui/MusicBar.java",
    "java/com/jwh/launcher/net/RelayService.java",
    "java/com/jwh/launcher/net/Terracotta.java",
    "java/com/jwh/launcher/game/GameLauncher.java",
    "java/com/jwh/launcher/game/GameInstaller.java",
    "resources/version.properties",
    "resources/relay/easytier-core.exe",
    "resources/authlib-injector.jar",
    "tools/release-upload.ps1",
    "tools/pack-deliver.ps1",
    "jwh-room-skin/wrangler.toml",
    "jwh-room-skin/src/index.js",
    "jwh-room-skin/src/store.js",
    "RELEASE.md")) {
    $hit = @($sn | Where-Object { $_.EndsWith($k) }).Count
    Write-Output ("  SRC " + $k + " = " + $hit)
    if ($hit -lt 1) { Write-Output ("CHECK-FAIL missing " + $k) }
}
$zs.Dispose()

Write-Output "DONE"
Write-Output ("APPZIP-FINAL=" + (Get-Item -LiteralPath $appZip).Length)
Write-Output ("SRCZIP-FINAL=" + (Get-Item -LiteralPath $srcZip).Length)
exit 0

<#
.SYNOPSIS
  JWH-Launcher 更新分发：读取已打包产物 -> 生成 manifest.json -> 上传 Gitee Release(latest)。

.DESCRIPTION
  配套打包流程使用：先用打包脚本产出增量 jar / 六层资源 zip / 全量 zip / 全量分卷到 -OutDir，
  本脚本负责：
    1. 逐项校验产物存在、计算 size 与 SHA-256；
    2. 生成双源 urls 的 manifest.json（urls[0] 主源占位、urls[1] Gitee 兜底直链）；
    3. 上传 manifest 与全部更新包到 Gitee Release 标签 latest；
    4. 输出每个附件的下载直链清单。

  源码双推（gitee / github）不在本脚本内，见 RELEASE.md「双推源码」一节。

.PARAMETER Version
  本次发布版本号，例如 1.0.1。缺省时自动从工程根 pom.xml 的 <version> 解析（版本号单一来源），
  一般无需手动传入；手动传入的值会被校验与 pom 一致，不一致即中止。

.PARAMETER OutDir
  产物所在目录（打包脚本输出目录）。默认取本脚本上级目录的上级（即工程根的同级交付目录）。

.PARAMETER GiteeOwner
  Gitee 命名空间/所有者，默认 JWH-Minecraft。

.PARAMETER GiteeRepo
  Gitee 仓库名，默认 jwh-launcher。

.PARAMETER GiteeToken
  Gitee 私人令牌（需 projects 权限）。缺省读环境变量 GITEE_TOKEN。上传阶段必填。

.PARAMETER PrimaryBase
  主源静态直链前缀，缺省为占位 https://你的更新源/。主源接入后替换；不影响 Gitee 兜底。

.PARAMETER Notes
  更新说明（写入 manifest 的 notes 字段）。缺省为版本模板文案。

.PARAMETER SkipUpload
  只在本地生成 manifest.json 并校验产物，不调用 Gitee 上传接口。

.PARAMETER LimitRate
  上传限速（curl --limit-rate 语法，如 1.5M / 800K），缺省 1.5M，传 0 表示不限速。
  发版要往 Gitee 推约 320 MB（jar + 六层 + 分卷），不限速会把本机上行打满；
  如果这台机器同时是联机房主，房客会先卡顿、随后全部连接超时（玩家反馈的「发版时丢联机」）。

.EXAMPLE
  # 仅本地生成 manifest 并校验
  .\tools\release-upload.ps1 -Version 1.0.0 -SkipUpload

.EXAMPLE
  # 生成 manifest 并上传到 Gitee Release latest
  $env:GITEE_TOKEN='xxxxxxxx'
  .\tools\release-upload.ps1 -Version 1.0.0
#>

param(
    [string]$Version,
    [string]$OutDir,
    [string]$GiteeOwner = 'JWH-Minecraft',
    [string]$GiteeRepo  = 'jwh-launcher',
    [string]$GiteeToken = $env:GITEE_TOKEN,
    [string]$PrimaryBase = '',
    [string]$Notes,
    [string]$LimitRate = '1.5M',
    [switch]$SkipUpload
)

$ErrorActionPreference = 'Stop'
# 补回 System32（部分运行环境 PATH 中 %SystemRoot% 未展开，导致 curl.exe 等系统命令找不到）
$env:Path = "C:\Windows\System32;" + $env:Path

# ---------- 路径推导 ----------
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projDir   = Split-Path -Parent $scriptDir
if (-not $OutDir) { $OutDir = Split-Path -Parent $projDir }

# ---------- 版本号：单一来源 pom.xml ----------
function Read-PomVersion([string]$projRoot) {
    $pom = Join-Path $projRoot 'pom.xml'
    if (-not (Test-Path -LiteralPath $pom)) { throw "找不到 pom.xml：$pom" }
    $text = [IO.File]::ReadAllText($pom)
    $m = [regex]::Match($text, '<groupId>com\.jwh</groupId>\s*<artifactId>jwh-launcher</artifactId>\s*<version>\s*([^<\s]+)\s*</version>')
    if (-not $m.Success) { throw "无法从 pom.xml 解析项目版本号" }
    return $m.Groups[1].Value.Trim()
}

$pomVersion = Read-PomVersion $projDir
if (-not $Version) {
    $Version = $pomVersion
} elseif ($Version.Trim() -ne $pomVersion) {
    throw "版本号不一致：传入 -Version $Version，但 pom.xml 为 $pomVersion。请以 pom.xml 为准，不要手动覆盖。"
}

# 版本号规则（a.b.c）：c 在同档内 0-99 递增，满 100 进 b；b 0-9，满 10 进 a。
# 例：1.1.99 -> 1.2.0；1.9.99 -> 2.0.0。任何一段越界即中止，避免发出 1.1.100 / 1.10.0 这类号。
$vm = [regex]::Match($Version, '^(\d+)\.(\d+)\.(\d+)$')
if (-not $vm.Success) { throw "版本号格式必须是 a.b.c（全数字）：$Version" }
$vA = [int]$vm.Groups[1].Value; $vB = [int]$vm.Groups[2].Value; $vC = [int]$vm.Groups[3].Value
if ($vB -gt 9 -or $vC -gt 99) {
    throw "版本号超出规则：$Version（b 只能 0-9，c 只能 0-99；1.1.99 的下一版是 1.2.0，1.9.99 的下一版是 2.0.0）"
}
Write-Output "==> 发布版本 v$Version（来自 pom.xml）"

if (-not $Notes) { $Notes = "JWH-Launcher v$Version 更新清单" }

$giteeBase = "https://gitee.com/$GiteeOwner/$GiteeRepo/releases/download/latest/"

# 主源前缀统一补尾斜杠：脚本内直接拼文件名，少一个斜杠就会拼出
# https://host/dlJWH-Launcher-1.0.45.jar 这种坏链（客户端拿不到主源、只能回落 Gitee）。
if ($PrimaryBase -and -not $PrimaryBase.EndsWith('/')) { $PrimaryBase = $PrimaryBase + '/' }

# 下载地址列表：仅在真正配置了主源时才把主源排在首位，否则直接给 Gitee 直链，
# 避免把占位域名写进线上 manifest（客户端会先请求一个不存在的域名再回落）。
function Get-UrlList([string]$fn) {
    $list = @()
    if ($PrimaryBase) { $list += ($PrimaryBase + $fn) }
    $list += ($giteeBase + $fn)
    return ,$list
}

function Get-FileSha256([string]$path) {
    return (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLower()
}

function Assert-Artifact([string]$file) {
    if (-not (Test-Path -LiteralPath $file)) {
        throw "缺少产物文件：$file"
    }
}

# ---------- 1. 定位并校验产物 ----------
$incJar   = Join-Path $OutDir "JWH-Launcher-${Version}.jar"
$appZip   = Join-Path $OutDir "JWH-Launcher-v${Version}.zip"
Assert-Artifact $incJar
Assert-Artifact $appZip

$layerDefs = @('relay', 'terracotta', 'music', 'neoform', 'neoforge', 'agent')
$layerFiles = @{}
foreach ($name in $layerDefs) {
    $f = Join-Path $OutDir "JWH-Launcher-$Version-$name.zip"
    Assert-Artifact $f
    $layerFiles[$name] = $f
}

# 分卷清单由全量包按 80MiB 切出；这里按磁盘上已存在的 .partN 收集并校验
$partFiles = Get-ChildItem -LiteralPath $OutDir -Filter "JWH-Launcher-v${Version}.zip.part*" |
    Sort-Object { [int]($_.Name -replace '.*\.part(\d+)$', '$1') }
if ($partFiles.Count -lt 1) { throw "缺少全量分卷（.partN）产物" }

Write-Output "==> 校验产物大小与哈希"
$incSize = (Get-Item -LiteralPath $incJar).Length
$incHash = Get-FileSha256 $incJar
$appSize = (Get-Item -LiteralPath $appZip).Length
$appHash = Get-FileSha256 $appZip
Write-Output ("  jar   size={0} sha256={1}" -f $incSize, $incHash)
Write-Output ("  full  size={0} sha256={1}" -f $appSize, $appHash)

$layerResults = @()
foreach ($name in $layerDefs) {
    $f = $layerFiles[$name]
    $layerResults += [PSCustomObject]@{
        name  = $name
        size  = (Get-Item -LiteralPath $f).Length
        sha256 = (Get-FileSha256 $f)
        file  = $f
    }
    Write-Output ("  layer {0,-11} size={1}" -f $name, (Get-Item -LiteralPath $f).Length)
}

$partResults = @()
$idx = 1
foreach ($p in $partFiles) {
    $partResults += [PSCustomObject]@{
        index = $idx
        name  = $p.Name
        size  = $p.Length
        sha256 = (Get-FileSha256 $p.FullName)
        file  = $p.FullName
    }
    Write-Output ("  part  {0} size={1}" -f $p.Name, $p.Length)
    $idx++
}

# ---------- 2. 生成 manifest.json ----------
$layersJson = @()
foreach ($lr in $layerResults) {
    $fn = Split-Path -Leaf $lr.file
    $layersJson += [ordered]@{
        name    = $lr.name
        version = $Version
        urls    = (Get-UrlList $fn)
        size    = $lr.size
        sha256  = $lr.sha256
    }
}
$partsJson = @()
foreach ($pr in $partResults) {
    $partsJson += [ordered]@{
        index = $pr.index
        name  = $pr.name
        urls  = (Get-UrlList $pr.name)
        size  = $pr.size
        sha256 = $pr.sha256
    }
}

$manifest = [ordered]@{
    version = $Version
    notes   = $Notes
    jar     = [ordered]@{
        urls    = (Get-UrlList (Split-Path -Leaf $incJar))
        size    = $incSize
        sha256  = $incHash
    }
    layers  = $layersJson
    size    = $appSize
    sha256  = $appHash
    parts   = $partsJson
}

$manifestPath = Join-Path $OutDir 'manifest.json'
$json = $manifest | ConvertTo-Json -Depth 8
[IO.File]::WriteAllText($manifestPath, $json, (New-Object Text.UTF8Encoding($false)))
# 回读校验 JSON 合法
$null = $json | ConvertFrom-Json
Write-Output "==> manifest.json 已生成：$manifestPath"

if ($SkipUpload) {
    Write-Output "==> -SkipUpload 指定，跳过 Gitee 上传。"
    return
}

# ---------- 3. 上传到 Gitee Release latest ----------
if (-not $GiteeToken) { throw "未提供 Gitee 令牌：请传 -GiteeToken 或设置环境变量 GITEE_TOKEN。" }

$apiBase = "https://gitee.com/api/v5/repos/$GiteeOwner/$GiteeRepo"

# 取已存在的 latest Release；没有则创建
$releaseId = $null
try {
    $latest = Invoke-RestMethod -Uri "$apiBase/releases/latest?access_token=$GiteeToken" -TimeoutSec 15
    $releaseId = $latest.id
    Write-Output "==> 复用已有 Release：id=$releaseId tag=$($latest.tag_name)"
} catch {
    $body = @{
        access_token      = $GiteeToken
        tag_name          = 'latest'
        name              = "v$Version"
        body              = "JWH-Launcher v$Version 更新分发"
        target_commitish  = 'main'
    } | ConvertTo-Json
    $created = Invoke-RestMethod -Uri "$apiBase/releases" -Method Post -ContentType 'application/json' -Body $body -TimeoutSec 15
    $releaseId = $created.id
    Write-Output "==> 已创建 Release：id=$releaseId tag=$($created.tag_name)"
}

function Upload-Attachment([string]$file) {
    # 限速参数：默认 1.5M。上传 320 MB 时若打满本机上行，同机联机的房客会先卡后超时。
    $rateArgs = @()
    if ($LimitRate -and $LimitRate -ne '0') { $rateArgs = @('--limit-rate', $LimitRate) }
    $resp = & curl.exe -s --max-time 1800 @rateArgs -X POST "$apiBase/releases/$releaseId/attach_files" `
        -F "access_token=$GiteeToken" -F "release_id=$releaseId" -F "file=@$file"
    $obj = $resp | ConvertFrom-Json
    if (-not $obj.browser_download_url) { throw "上传失败：$file -> $resp" }
    return $obj.browser_download_url
}

# 上传前先清掉同名旧 manifest：Gitee 的 releases/download/<tag>/<file> 在同一个 Release
# 存在多个同名附件时会固定指向其中一个（实测指向最早上传的那个）。不删旧清单的话，
# 客户端读到的永远是上一版的 version，与本机版本相同就判定「已是最新」，更新窗永远不弹。
try {
    $existing = Invoke-RestMethod -Uri "$apiBase/releases/$releaseId/attach_files?access_token=$GiteeToken&per_page=100" -TimeoutSec 60
    foreach ($f in @($existing)) {
        if ($f -and $f.name -eq 'manifest.json') {
            Invoke-RestMethod -Uri "$apiBase/releases/$releaseId/attach_files/$($f.id)?access_token=$GiteeToken" -Method Delete -TimeoutSec 60 | Out-Null
            Write-Output "  prune old manifest attachment id=$($f.id)"
        }
    }
} catch {
    Write-Output "  WARN 清理旧 manifest 失败（不影响本次上传）：$($_.Exception.Message)"
}

Write-Output "==> 上传附件到 Release latest"
if ($LimitRate -and $LimitRate -ne '0') {
    Write-Output "    上传限速 $LimitRate（避免打满本机上行；本机正在当联机房主时请先断开联机再发版）"
}
$uploaded = @()

# 先传更新包、最后传 manifest：manifest 一旦可读就指向本版全部文件，
# 反过来先传清单会在几十秒里让客户端读到「清单已有、包还没有」的 404 窗口。
$uploaded += [PSCustomObject]@{ file = (Split-Path -Leaf $incJar); url = (Upload-Attachment $incJar) }
Write-Output "  OK $(Split-Path -Leaf $incJar)"

foreach ($lr in $layerResults) {
    $uploaded += [PSCustomObject]@{ file = (Split-Path -Leaf $lr.file); url = (Upload-Attachment $lr.file) }
    Write-Output "  OK $(Split-Path -Leaf $lr.file)"
}
foreach ($pr in $partResults) {
    $uploaded += [PSCustomObject]@{ file = $pr.name; url = (Upload-Attachment $pr.file) }
    Write-Output "  OK $($pr.name)"
}

$manifestUrl = Upload-Attachment $manifestPath
$uploaded += [PSCustomObject]@{ file = 'manifest.json'; url = $manifestUrl }
Write-Output "  OK manifest.json"

Write-Output ""
Write-Output "==> 上传完成，附件直链："
foreach ($u in $uploaded) { Write-Output ("  {0}  {1}" -f $u.file, $u.url) }

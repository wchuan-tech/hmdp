<#
.SYNOPSIS
    把 com.xiangli 从「扁平分层」重构为「模块化分层」。

.DESCRIPTION
    只调整目录与包名，不改任何一行业务逻辑。
    映射表在 $MANIFEST 里，一行一个目标包：包名: 类名,类名,...

    执行前务必先备份 src（见 _backup-restructure-* 目录）。

.EXAMPLE
    pwsh -File tools/restructure-packages.ps1 -WhatIf
    pwsh -File tools/restructure-packages.ps1
#>
param(
    [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
$javaRoot = Join-Path $PSScriptRoot '..\xiangli\src\main\java'
$javaRoot = (Resolve-Path $javaRoot).Path

$MANIFEST = @'
com.xiangli.common.result: Result, ScrollResult
com.xiangli.common.exception: WebExceptionAdvice
com.xiangli.common.constant: RedisConstants, SystemConstants, RegexPatterns
com.xiangli.common.context: UserHolder
com.xiangli.common.util: RegexUtils, PasswordEncoder
com.xiangli.common.lock: ILock, SimpleRedisLock
com.xiangli.common.cache: CacheClient, RedisData
com.xiangli.common.id: RedisIdWorker
com.xiangli.common.interceptor: LoginInterceptor, RefreshTokenInterceptor
com.xiangli.config: MvcConfig, RedisConfig, MybatisConfig, CacheExecutorConfig, SeckillExecutorConfig, SeckillProperties, FeedPushConfig
com.xiangli.infrastructure.amap: AmapApiException, AmapPlaceClient, AmapPlaceParser, AmapPoi, AmapProperties, AmapShopMapper, ShopImageDownloader
com.xiangli.infrastructure.mq: VoucherOrderConsumer
com.xiangli.infrastructure.task: AsyncTaskHandler, AsyncTaskWorker, CancelOrderHandler, RefundOrderHandler, AsyncTask, IAsyncTaskService, AsyncTaskServiceImpl
com.xiangli.infrastructure.task.mapper: AsyncTaskMapper
com.xiangli.modules.ai: AiClient, AiException, AiProperties
com.xiangli.modules.ai.dto: BlogDraft, BlogDraftRequest, ChatLink, ChatMessage, ChatReply, ChatRequest, ShopAiSummary
com.xiangli.modules.ai.service: IAiService
com.xiangli.modules.ai.service.impl: AiServiceImpl
com.xiangli.modules.ai.controller: AiController
com.xiangli.modules.user.entity: User, UserInfo
com.xiangli.modules.user.dto: LoginFormDTO, UserDTO
com.xiangli.modules.user.mapper: UserMapper, UserInfoMapper
com.xiangli.modules.user.service: IUserService, IUserInfoService
com.xiangli.modules.user.service.impl: UserServiceImpl, UserInfoServiceImpl
com.xiangli.modules.user.controller: UserController
com.xiangli.modules.shop.entity: Shop, ShopType
com.xiangli.modules.shop.dto: ShopSyncRequest, ShopSyncResult
com.xiangli.modules.shop.mapper: ShopMapper, ShopTypeMapper
com.xiangli.modules.shop.service: IShopService, IShopTypeService, IShopSyncService
com.xiangli.modules.shop.service.impl: ShopServiceImpl, ShopTypeServiceImpl, ShopSyncServiceImpl
com.xiangli.modules.shop.controller: ShopController, ShopTypeController, ShopSyncController, UploadController
com.xiangli.modules.content.entity: Blog, BlogComments, BlogCommentLike
com.xiangli.modules.content.dto: CommentDTO, CommentForm, ShopCommentForm
com.xiangli.modules.content.mapper: BlogMapper, BlogCommentsMapper, BlogCommentLikeMapper
com.xiangli.modules.content.service: IBlogService, IBlogCommentsService
com.xiangli.modules.content.service.impl: BlogServiceImpl, BlogCommentsServiceImpl
com.xiangli.modules.content.controller: BlogController, BlogCommentsController, ShopCommentController
com.xiangli.modules.social.entity: Follow
com.xiangli.modules.social.mapper: FollowMapper
com.xiangli.modules.social.service: IFollowService
com.xiangli.modules.social.service.impl: FollowServiceImpl
com.xiangli.modules.social.controller: FollowController
com.xiangli.modules.order.entity: Voucher, SeckillVoucher, VoucherOrder
com.xiangli.modules.order.dto: OrderVO
com.xiangli.modules.order.enums: SeckillKeyEnum
com.xiangli.modules.order.mapper: VoucherMapper, SeckillVoucherMapper, VoucherOrderMapper
com.xiangli.modules.order.service: IVoucherService, ISeckillVoucherService, IVoucherOrderService, OrderCanceler, OrderRefunder
com.xiangli.modules.order.service.impl: VoucherServiceImpl, SeckillVoucherServiceImpl, VoucherOrderServiceImpl
com.xiangli.modules.order.controller: VoucherController, VoucherOrderController
'@

# 类名 -> 目标包
$target = @{}
foreach ($line in ($MANIFEST -split "`n")) {
    $text = $line.Trim()
    if (-not $text) { continue }
    $parts = $text -split ':', 2
    $pkg = $parts[0].Trim()
    foreach ($cls in ($parts[1] -split ',')) {
        $name = $cls.Trim()
        if ($name) { $target[$name] = $pkg }
    }
}

# 扫描现有文件，建立 类名 -> 旧全限定名 / 旧路径
$files = Get-ChildItem $javaRoot -Recurse -Filter *.java
$oldFqn = @{}
$fileByClass = @{}
foreach ($file in $files) {
    $first = Select-String -LiteralPath $file.FullName -Pattern '^package\s+([\w.]+);' | Select-Object -First 1
    $oldPkg = $first.Matches.Groups[1].Value
    $cls = $file.BaseName
    $oldFqn[$cls] = "$oldPkg.$cls"
    $fileByClass[$cls] = $file
}

# 一致性检查：清单与磁盘必须一一对应
$missing = $target.Keys | Where-Object { -not $fileByClass.ContainsKey($_) }
$extra = $fileByClass.Keys | Where-Object { -not $target.ContainsKey($_) } |
    Where-Object { $_ -ne 'XiangliApplication' }
if ($missing) { throw "清单里的类找不到对应文件: $($missing -join ', ')" }
if ($extra) { throw "磁盘上有文件没写进清单: $($extra -join ', ')" }

# 类名 -> 新全限定名
$newFqn = @{}
foreach ($cls in $target.Keys) { $newFqn[$cls] = "$($target[$cls]).$cls" }

$fqnMap = @{}
foreach ($cls in $target.Keys) { $fqnMap[$oldFqn[$cls]] = $newFqn[$cls] }

# 按旧全限定名长度倒序，替换时先长后短，避免前缀互相影响
$sortedOld = $fqnMap.Keys | Sort-Object Length -Descending

function Convert-Fqn([string]$text) {
    foreach ($old in $sortedOld) {
        if ($text.Contains($old)) {
            $text = $text.Replace($old, $fqnMap[$old])
        }
    }
    return $text
}

# 1) 移动文件
$moved = 0
foreach ($cls in $target.Keys) {
    $file = $fileByClass[$cls]
    $newDir = Join-Path $javaRoot ($target[$cls] -replace '\.', '\')
    $newPath = Join-Path $newDir "$cls.java"
    if ($file.FullName -ne $newPath) {
        if (-not $WhatIf) {
            New-Item -ItemType Directory -Path $newDir -Force | Out-Null
            Move-Item -LiteralPath $file.FullName -Destination $newPath -Force
        }
        $moved++
    }
}
"移动文件: $moved"

# 2) 重写所有 java 文件的包名与引用
$rewritten = 0
foreach ($file in (Get-ChildItem $javaRoot -Recurse -Filter *.java)) {
    $content = Get-Content -LiteralPath $file.FullName -Raw
    $cls = $file.BaseName
    $newPkg = if ($cls -eq 'XiangliApplication') { 'com.xiangli' } else { $target[$cls] }

    $updated = [regex]::Replace($content, '^package\s+[\w.]+;', "package $newPkg;")
    $updated = [regex]::Replace($updated, 'com\.xiangli\.[\w.]+', {
            param($m)
            $value = $m.Value
            $candidate = $value
            while ($candidate.Contains('.')) {
                if ($fqnMap.ContainsKey($candidate)) {
                    return $fqnMap[$candidate] + $value.Substring($candidate.Length)
                }
                $candidate = $candidate.Substring(0, $candidate.LastIndexOf('.'))
            }
            return $value
        })

    if ($updated -ne $content) {
        if (-not $WhatIf) {
            Set-Content -LiteralPath $file.FullName -Value $updated -NoNewline -Encoding utf8
        }
        $rewritten++
    }
}
"重写引用: $rewritten"

# 3) 清理移动后留下的空目录
if (-not $WhatIf) {
    Get-ChildItem $javaRoot -Recurse -Directory |
        Sort-Object FullName -Descending |
        Where-Object { -not (Get-ChildItem $_.FullName -Recurse -File) } |
        ForEach-Object { Remove-Item $_.FullName -Force -Recurse }
}

"完成。"

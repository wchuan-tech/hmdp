<#
.SYNOPSIS
    恒定并发阶梯压测：测某个接口在 N 并发下的真实吞吐。

.DESCRIPTION
    和「500 个请求同一瞬间发出」的尖峰测试不同，这里是 N 个线程持续循环打，
    跑满 DURATION 秒，用 JTL 里的时间窗算真实 QPS：

        QPS = 样本数 / (最后一个样本结束时刻 - 第一个样本开始时刻)

.EXAMPLE
    pwsh -File jmeter/qps-ladder.ps1 -Threads 100 -Duration 20 -Path '/shop/1'
#>
param(
    [int]$Threads = 100,
    [int]$Duration = 20,
    [int]$Warmup = 10,
    [string]$Path = '/shop/1',
    [string]$Host_ = '127.0.0.1',
    [int]$Port = 8082,
    [string]$Method = 'GET',
    [string]$Body = '',
    [string]$Token = '',
    [string]$Jmeter = 'D:\apache-jmeter-5.6.3\bin\jmeter.bat'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$work = Join-Path $root 'jmeter\report'
New-Item -ItemType Directory -Force $work | Out-Null

$tag = ('{0}-t{1}' -f (Get-Date -Format 'HHmmss'), $Threads)
$jmx = Join-Path $work "qps-$tag.jmx"
$jtl = Join-Path $work "qps-$tag.jtl"
$log = Join-Path $work "qps-$tag.log"

$bodyXml = ''
if ($Body) {
    $escaped = [System.Security.SecurityElement]::Escape($Body)
    $bodyXml = @"
          <boolProp name="HTTPSampler.postBodyRaw">true</boolProp>
          <elementProp name="HTTPsampler.Arguments" elementType="Arguments">
            <collectionProp name="Arguments.arguments">
              <elementProp name="" elementType="HTTPArgument">
                <boolProp name="HTTPArgument.always_encode">false</boolProp>
                <stringProp name="Argument.value">$escaped</stringProp>
                <stringProp name="Argument.metadata">=</stringProp>
              </elementProp>
            </collectionProp>
          </elementProp>
"@
}

$headerXml = ''
if ($Token) {
    $headerXml = @"
        <HeaderManager guiclass="HeaderPanel" testclass="HeaderManager" testname="headers">
          <collectionProp name="HeaderManager.headers">
            <elementProp name="" elementType="Header">
              <stringProp name="Header.name">authorization</stringProp>
              <stringProp name="Header.value">$Token</stringProp>
            </elementProp>
            <elementProp name="" elementType="Header">
              <stringProp name="Header.name">Content-Type</stringProp>
              <stringProp name="Header.value">application/json</stringProp>
            </elementProp>
          </collectionProp>
        </HeaderManager>
        <hashTree/>
"@
}

$plan = @"
<?xml version="1.0" encoding="UTF-8"?>
<jmeterTestPlan version="1.2" properties="5.0" jmeter="5.6.3">
  <hashTree>
    <TestPlan guiclass="TestPlanGui" testclass="TestPlan" testname="qps-ladder">
      <boolProp name="TestPlan.functional_mode">false</boolProp>
      <boolProp name="TestPlan.serialize_threadgroups">false</boolProp>
      <elementProp name="TestPlan.user_defined_variables" elementType="Arguments" guiclass="ArgumentsPanel" testclass="Arguments">
        <collectionProp name="Arguments.arguments"/>
      </elementProp>
    </TestPlan>
    <hashTree>
      <ThreadGroup guiclass="ThreadGroupGui" testclass="ThreadGroup" testname="load">
        <stringProp name="ThreadGroup.on_sample_error">continue</stringProp>
        <elementProp name="ThreadGroup.main_controller" elementType="LoopController" guiclass="LoopControlPanel" testclass="LoopController">
          <boolProp name="LoopController.continue_forever">true</boolProp>
          <stringProp name="LoopController.loops">-1</stringProp>
        </elementProp>
        <stringProp name="ThreadGroup.num_threads">$Threads</stringProp>
        <stringProp name="ThreadGroup.ramp_time">2</stringProp>
        <boolProp name="ThreadGroup.scheduler">true</boolProp>
        <stringProp name="ThreadGroup.duration">$Duration</stringProp>
        <stringProp name="ThreadGroup.delay">0</stringProp>
      </ThreadGroup>
      <hashTree>
        <HTTPSamplerProxy guiclass="HttpTestSampleGui" testclass="HTTPSamplerProxy" testname="$Path">
          <stringProp name="HTTPSampler.domain">$Host_</stringProp>
          <stringProp name="HTTPSampler.port">$Port</stringProp>
          <stringProp name="HTTPSampler.protocol">http</stringProp>
          <stringProp name="HTTPSampler.path">$Path</stringProp>
          <stringProp name="HTTPSampler.method">$Method</stringProp>
          <boolProp name="HTTPSampler.use_keepalive">true</boolProp>
          <boolProp name="HTTPSampler.follow_redirects">true</boolProp>
          <boolProp name="HTTPSampler.auto_redirects">false</boolProp>
          <boolProp name="HTTPSampler.use_compression">false</boolProp>
          <boolProp name="HTTPSampler.DO_MULTIPART_POST">false</boolProp>
$bodyXml
        </HTTPSamplerProxy>
        <hashTree>
$headerXml
        </hashTree>
      </hashTree>
    </hashTree>
  </hashTree>
</jmeterTestPlan>
"@

Set-Content -LiteralPath $jmx -Value $plan -Encoding utf8

& $Jmeter -n -t $jmx -l $jtl -j $log -Jjmeter.save.saveservice.output_format=csv 2>&1 | Out-Null

if (-not (Test-Path $jtl)) { throw "JMeter 没有产出 JTL，看日志：$log" }

$rows = @(Import-Csv -LiteralPath $jtl -Header timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect |
        Where-Object { $_.timeStamp -match '^\d+$' })
if ($rows.Count -eq 0) { throw 'JTL 为空' }

$start = [long]($rows | Measure-Object -Property timeStamp -Minimum).Minimum
$end = [long](($rows | ForEach-Object { [long]$_.timeStamp + [long]$_.elapsed } | Measure-Object -Maximum).Maximum)

# 只统计预热之后的稳态窗口：JVM 启动、线程创建、JIT 都会拉低前几秒的吞吐
$steadyStart = $start + ($Warmup * 1000)
$steady = @($rows | Where-Object { [long]$_.timeStamp -ge $steadyStart })
if ($steady.Count -eq 0) { $steady = $rows; $steadyStart = $start }

$windowS = ($end - $steadyStart) / 1000.0
$qps = [math]::Round($steady.Count / $windowS, 1)

$el = $steady | ForEach-Object { [int]$_.elapsed } | Sort-Object
$avg = [math]::Round(($el | Measure-Object -Average).Average, 1)
$p95 = $el[[math]::Min($el.Count - 1, [int]($el.Count * 0.95))]
$p99 = $el[[math]::Min($el.Count - 1, [int]($el.Count * 0.99))]
$err = @($steady | Where-Object { $_.success -ne 'true' }).Count
$errPct = [math]::Round(100.0 * $err / $steady.Count, 2)

"并发={0,-4} 稳态样本={1,-6} 窗口={2,-6:N1}s  真实QPS={3,-8}  avg={4,-7}ms  p95={5,-6}ms  p99={6,-6}ms  错误={7}%" -f `
    $Threads, $steady.Count, $windowS, $qps, $avg, $p95, $p99, $errPct

Remove-Item $jmx -Force -ErrorAction SilentlyContinue

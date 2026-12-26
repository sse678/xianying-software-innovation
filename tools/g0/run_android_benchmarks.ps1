param(
    [string]$AdbPath,
    [string]$Serial,
    [string]$DeviceSlot,
    [string]$BuildSha,
    [string]$ModelSha,
    [string]$CorpusSha,
    [string]$ConfigSha,
    [string]$CorpusDir,
    [string]$FixtureDir,
    [string]$FixtureSha,
    [string]$OutputDirectory,
    [int]$MinColdSamples = 1,
    [int]$MinHotSamplesPerMode = 200,
    [int]$MinImageSamples = 100,
    [int]$MinReplacementSamples = 10,
    [int]$MinPhotoSamples = 10
)

$ErrorActionPreference = "Stop"
$SHA256_PATTERN = '^[0-9a-f]{64}$'
$INSTRUMENTATION = "com.xianying.beta.test/androidx.test.runner.AndroidJUnitRunner"
$REMOTE_EVIDENCE = "/sdcard/Android/data/com.xianying.beta/files/evidence"

function Test-HashArgument {
    param([string]$Value, [string]$Name)
    if ($Value -cnotmatch $SHA256_PATTERN) {
        throw "$Name must be 64 lowercase hexadecimal characters"
    }
}

function Parse-InstrumentOutput {
    param(
        [string]$Output,
        [int]$MinimumTestMethods = 1,
        [string]$TestClass
    )
    $text = [string]$Output
    if ($text -match 'FAILURES!!!' -or $text -match '(?m)^Test run failed:') {
        throw "instrumentation reported failures for $TestClass"
    }
    if ($text -match '(?i)(Skipped|Ignored):\s*[1-9]') {
        throw "instrumentation reported skipped tests for $TestClass"
    }
    $match = [regex]::Match($text, '(?m)^OK \((\d+) tests?\)\s*$')
    if (-not $match.Success) {
        throw "instrumentation did not report OK for $TestClass"
    }
    $methods = [int]$match.Groups[1].Value
    if ($methods -lt $MinimumTestMethods) {
        throw "instrumentation ran $methods test methods for $TestClass, expected at least $MinimumTestMethods"
    }
    return [pscustomobject]@{
        testClass = $TestClass
        testMethods = $methods
        ok = $true
    }
}

function Measure-EvidenceSamples {
    param(
        [string]$EvidenceDirectory,
        [string]$Mode,
        [hashtable]$ExpectedHashes,
        [string]$ExpectedRunId,
        [int]$MinimumColdSamples = 1,
        [int]$MinimumHotSamplesPerMode = 200,
        [int]$MinimumImageSamples = 100,
        [int]$MinimumReplacementSamples = 10,
        [int]$MinimumPhotoSamples = 10
    )
    if ($Mode -eq "mixedRun") {
        $mixedOutput = Join-Path (Join-Path $EvidenceDirectory "g0-06") "mixed-output.mp4"
        if (-not (Test-Path -LiteralPath $mixedOutput) -or (Get-Item -LiteralPath $mixedOutput).Length -le 0) {
            throw "mixedRun produced no g0-06/mixed-output.mp4"
        }
        return [pscustomobject]@{
            mode = $Mode
            total = 0
            success = 0
            failure = 0
            caseCounts = @{}
            runIds = @($ExpectedRunId)
            mixedOutputBytes = (Get-Item -LiteralPath $mixedOutput).Length
        }
    }
    if (-not (Test-Path -LiteralPath $EvidenceDirectory)) {
        throw "evidence directory missing for ${Mode}: $EvidenceDirectory"
    }
    $files = @(Get-ChildItem -LiteralPath $EvidenceDirectory -Recurse -File -Filter "*.jsonl")
    $total = 0
    $success = 0
    $failure = 0
    $caseCounts = @{}
    $runIds = New-Object System.Collections.Generic.HashSet[string]
    foreach ($file in $files) {
        foreach ($line in [System.IO.File]::ReadAllLines($file.FullName)) {
            if ([string]::IsNullOrWhiteSpace($line)) { continue }
            try {
                $record = $line | ConvertFrom-Json
            } catch {
                throw "invalid JSON evidence in $($file.Name)"
            }
            $total++
            if ($record.success -eq $true) { $success++ } else { $failure++ }
            [void]$runIds.Add([string]$record.runId)
            if ($ExpectedRunId) {
                $recordRunId = [string]$record.runId
                $runIdMatches = ($recordRunId -eq $ExpectedRunId)
                if (-not $runIdMatches -and $Mode -eq "replacementRun") {
                    $runIdMatches = $recordRunId.StartsWith($ExpectedRunId)
                }
                if (-not $runIdMatches) {
                    throw "evidence runId '$recordRunId' does not match expected runId '$ExpectedRunId'"
                }
            }
            $prefix = ([string]$record.caseId).Split('-')[0]
            if (-not $caseCounts.ContainsKey($prefix)) { $caseCounts[$prefix] = 0 }
            $caseCounts[$prefix]++
            foreach ($key in @("buildSha", "modelSha", "corpusSha", "configSha", "fixtureSha")) {
                if ($ExpectedHashes.ContainsKey($key) -and $null -ne $record.$key) {
                    if ([string]$record.$key -ne $ExpectedHashes[$key]) {
                        throw "evidence $key mismatch in $($file.Name)"
                    }
                }
            }
        }
    }
    if ($failure -gt 0) {
        throw "evidence for $Mode contains $failure failed samples"
    }
    switch ($Mode) {
        "coldRun" {
            if ($total -lt $MinimumColdSamples) {
                throw "coldRun evidence has $total samples, expected at least $MinimumColdSamples"
            }
        }
        "hotRun" {
            $dynamic = if ($caseCounts.ContainsKey("dynamic")) { $caseCounts["dynamic"] } else { 0 }
            $cached = if ($caseCounts.ContainsKey("cached")) { $caseCounts["cached"] } else { 0 }
            if ($dynamic -lt $MinimumHotSamplesPerMode -or $cached -lt $MinimumHotSamplesPerMode) {
                throw "hotRun evidence samples insufficient: dynamic=$dynamic cached=$cached minimum=$MinimumHotSamplesPerMode each"
            }
        }
        "imageRun" {
            $images = if ($caseCounts.ContainsKey("image")) { $caseCounts["image"] } else { 0 }
            if ($images -lt $MinimumImageSamples) {
                throw "imageRun evidence has $images samples, expected at least $MinimumImageSamples"
            }
        }
        "replacementRun" {
            $replacements = if ($caseCounts.ContainsKey("replacement")) { $caseCounts["replacement"] } else { 0 }
            if ($replacements -lt $MinimumReplacementSamples) {
                throw "replacementRun evidence has $replacements samples, expected at least $MinimumReplacementSamples"
            }
        }
        "photoRun" {
            $photos = if ($caseCounts.ContainsKey("render")) { $caseCounts["render"] } else { 0 }
            if ($photos -lt $MinimumPhotoSamples) {
                throw "photoRun evidence has $photos samples, expected at least $MinimumPhotoSamples"
            }
            $films = @(Get-ChildItem -LiteralPath $EvidenceDirectory -Recurse -File -Filter "film-*.mp4")
            if ($films.Count -lt $MinimumPhotoSamples) {
                throw "photoRun produced $($films.Count) films, expected at least $MinimumPhotoSamples"
            }
        }
        default {
            throw "unknown evidence mode: $Mode"
        }
    }
    return [pscustomobject]@{
        mode = $Mode
        total = $total
        success = $success
        failure = $failure
        caseCounts = $caseCounts
        runIds = @($runIds | Sort-Object)
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    foreach ($required in @(
        @{ Name = 'AdbPath'; Value = $AdbPath },
        @{ Name = 'DeviceSlot'; Value = $DeviceSlot },
        @{ Name = 'BuildSha'; Value = $BuildSha },
        @{ Name = 'ModelSha'; Value = $ModelSha },
        @{ Name = 'CorpusSha'; Value = $CorpusSha },
        @{ Name = 'ConfigSha'; Value = $ConfigSha },
        @{ Name = 'CorpusDir'; Value = $CorpusDir },
        @{ Name = 'FixtureDir'; Value = $FixtureDir },
        @{ Name = 'FixtureSha'; Value = $FixtureSha },
        @{ Name = 'OutputDirectory'; Value = $OutputDirectory }
    )) {
        if ([string]::IsNullOrWhiteSpace($required.Value)) {
            throw "missing required parameter: $($required.Name)"
        }
    }
    if ($DeviceSlot -notin @('D1', 'D2')) {
        throw "DeviceSlot must be D1 or D2"
    }
    foreach ($hash in @(
        @{ Name = 'BuildSha'; Value = $BuildSha },
        @{ Name = 'ModelSha'; Value = $ModelSha },
        @{ Name = 'CorpusSha'; Value = $CorpusSha },
        @{ Name = 'ConfigSha'; Value = $ConfigSha },
        @{ Name = 'FixtureSha'; Value = $FixtureSha }
    )) {
        Test-HashArgument -Value $hash.Value -Name $hash.Name
    }

    $adbPrefix = @()
    if ($Serial) {
        $adbPrefix = @("-s", $Serial)
    }

    function Invoke-Adb {
        param([string[]]$Arguments)
        $previous = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            $lines = & $AdbPath @adbPrefix @Arguments 2>&1 | ForEach-Object { $_.ToString() }
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $previous
        }
        if ($code -ne 0) {
            throw "adb command failed ($code): $($Arguments -join ' ')"
        }
        return ($lines -join "`n")
    }

    $suffix = [guid]::NewGuid().ToString("N").Substring(0, 6)
    $runId = "g0-$DeviceSlot-$((Get-Date).ToString('yyyyMMddHHmmss'))-$suffix"
    $runDir = Join-Path $OutputDirectory (Join-Path $DeviceSlot $runId)
    New-Item -ItemType Directory -Force -Path $runDir | Out-Null

    $expectedHashes = @{
        buildSha = $BuildSha
        modelSha = $ModelSha
        corpusSha = $CorpusSha
        configSha = $ConfigSha
        fixtureSha = $FixtureSha
    }

    function Invoke-Benchmark {
        param(
            [string]$TestClass,
            [string]$Mode
        )
        Invoke-Adb @("shell", "am", "force-stop", "com.xianying.beta") | Out-Null
        Invoke-Adb @("shell", "rm", "-rf", $REMOTE_EVIDENCE) | Out-Null
        $instrumentArgs = @(
            "shell", "am", "instrument", "-w",
            "-e", "class", $TestClass,
            "-e", $Mode, "true",
            "-e", "runId", $runId,
            "-e", "deviceSlot", $DeviceSlot,
            "-e", "buildSha", $BuildSha,
            "-e", "modelSha", $ModelSha,
            "-e", "corpusSha", $CorpusSha,
            "-e", "configSha", $ConfigSha,
            "-e", "corpusDir", $CorpusDir,
            "-e", "fixtureDir", $FixtureDir,
            "-e", "fixtureSha", $FixtureSha,
            $INSTRUMENTATION
        )
        $output = Invoke-Adb -Arguments $instrumentArgs
        $parsed = Parse-InstrumentOutput -Output $output -MinimumTestMethods 1 -TestClass $TestClass
        $localEvidence = Join-Path $runDir ($Mode + "-evidence")
        Invoke-Adb @("pull", $REMOTE_EVIDENCE, $localEvidence) | Out-Null
        $stats = Measure-EvidenceSamples `
            -EvidenceDirectory $localEvidence `
            -Mode $Mode `
            -ExpectedHashes $expectedHashes `
            -ExpectedRunId $runId `
            -MinimumColdSamples $MinColdSamples `
            -MinimumHotSamplesPerMode $MinHotSamplesPerMode `
            -MinimumImageSamples $MinImageSamples `
            -MinimumReplacementSamples $MinReplacementSamples `
            -MinimumPhotoSamples $MinPhotoSamples
        return [pscustomobject]@{
            mode = $Mode
            testClass = $TestClass
            testMethods = $parsed.testMethods
            evidenceDirectory = $localEvidence
            sampleCount = $stats.total
            samples = $stats
        }
    }

    $runs = @()
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.ColdQueryTest" -Mode "coldRun"
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.HotQueryBenchmarkTest" -Mode "hotRun"
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.ImageEncodingBenchmarkTest" -Mode "imageRun"
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.PhotoRenderTest" -Mode "photoRun"
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.MixedRenderTest" -Mode "mixedRun"
    $runs += Invoke-Benchmark -TestClass "com.xianying.g0.ReplacementBenchmarkTest" -Mode "replacementRun"

    $report = [pscustomobject]@{
        runId = $runId
        deviceSlot = $DeviceSlot
        buildSha = $BuildSha
        modelSha = $ModelSha
        corpusSha = $CorpusSha
        configSha = $ConfigSha
        fixtureSha = $FixtureSha
        runs = @($runs)
    }
    $reportPath = Join-Path $runDir "run-report.json"
    $report | ConvertTo-Json -Depth 8 | Set-Content -Path $reportPath -Encoding UTF8
    Write-Output $reportPath
}

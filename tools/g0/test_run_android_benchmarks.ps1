$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "run_android_benchmarks.ps1")

$script:passed = 0
$script:failed = 0

function Assert-Passes {
    param([scriptblock]$Block, [string]$Name)
    try {
        & $Block | Out-Null
        $script:passed++
        Write-Output "PASS: $Name"
    } catch {
        $script:failed++
        Write-Output "FAIL: $Name -> $($_.Exception.Message)"
    }
}

function Assert-Fails {
    param([scriptblock]$Block, [string]$Name)
    try {
        & $Block | Out-Null
        $script:failed++
        Write-Output "FAIL (expected rejection): $Name"
    } catch {
        $script:passed++
        Write-Output "PASS (rejected): $Name"
    }
}

$valid64 = "a" * 64
$other64 = "b" * 64
$hashes = @{
    buildSha = $valid64
    modelSha = $other64
    corpusSha = $other64
    configSha = $other64
    fixtureSha = $other64
}

function New-Record {
    param(
        [string]$RunId,
        [string]$CaseId,
        [bool]$Success = $true,
        [string]$BuildSha,
        [string]$ModelSha = $other64,
        [string]$CorpusSha = $other64,
        [string]$ConfigSha = $other64
    )
    $record = [ordered]@{
        schemaVersion = "1.0.0"
        runId = $RunId
        sampleIndex = 0
        gate = "G0-03"
        deviceSlot = "D1"
        buildSha = $BuildSha
        appVersion = "0.1.0-g0"
        cacheState = "WARM"
        thermalState = "NORMAL"
        caseId = $CaseId
        metric = "query.service.latency"
        metricType = "latency"
        unit = "ms"
        value = 1.0
        success = $Success
        errorCode = $(if ($Success) { $null } else { "QUERY_FAILED" })
        clockSource = "ANDROID_ELAPSED_REALTIME"
        startedAtUtc = "2026-12-26T00:00:00.000Z"
        finishedAtUtc = "2026-12-26T00:00:01.000Z"
        modelSha = $ModelSha
        corpusSha = $CorpusSha
        configSha = $ConfigSha
    }
    return ($record | ConvertTo-Json -Compress)
}

function New-RunDir {
    param([string]$Name)
    $path = Join-Path $script:tempRoot $Name
    New-Item -ItemType Directory -Force -Path $path | Out-Null
    return $path
}

function Write-Jsonl {
    param([string]$Directory, [string]$FileName, [string[]]$Lines)
    $target = Join-Path $Directory $FileName
    [System.IO.File]::WriteAllLines($target, $Lines, (New-Object System.Text.UTF8Encoding($false)))
}

$script:tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("g0-ps-test-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $script:tempRoot | Out-Null

try {
    # 1. Hash argument validation
    Assert-Passes { Test-HashArgument -Value $valid64 -Name "BuildSha" } "64 lowercase hex accepted"
    Assert-Fails { Test-HashArgument -Value "abcdef" -Name "BuildSha" } "6 hex chars rejected"
    Assert-Fails { Test-HashArgument -Value ("A" * 64) -Name "BuildSha" } "uppercase hex rejected"
    Assert-Fails { Test-HashArgument -Value "" -Name "BuildSha" } "empty hash rejected"
    Assert-Fails { Test-HashArgument -Value ("a" * 63) -Name "BuildSha" } "63 hex chars rejected"

    # 2. Instrumentation output parsing (JUnit method count, not sample count)
    Assert-Passes {
        $r = Parse-InstrumentOutput -Output "OK (1 test)" -MinimumTestMethods 1 -TestClass "HotQueryBenchmarkTest"
        if ($r.testMethods -ne 1) { throw "unexpected test method count" }
    } "OK (1 test) accepted"
    Assert-Passes {
        $r = Parse-InstrumentOutput -Output "INSTRUMENTATION_RESULT: x`nOK (2 tests)`n" -MinimumTestMethods 2 -TestClass "X"
        if ($r.testMethods -ne 2) { throw "unexpected test method count" }
    } "OK (2 tests) accepted"
    Assert-Fails { Parse-InstrumentOutput -Output "OK (0 tests)" -MinimumTestMethods 1 -TestClass "X" } "OK (0 tests) rejected"
    Assert-Fails { Parse-InstrumentOutput -Output "FAILURES!!!`nTests run: 1, Failures: 1" -MinimumTestMethods 1 -TestClass "X" } "FAILURES rejected"
    Assert-Fails { Parse-InstrumentOutput -Output "OK (1 test)`nSkipped: 1" -MinimumTestMethods 1 -TestClass "X" } "Skipped rejected"
    Assert-Fails { Parse-InstrumentOutput -Output "no result here" -MinimumTestMethods 1 -TestClass "X" } "missing OK rejected"

    # 3. Sample count validation: coldRun
    $coldDir = New-RunDir "cold"
    Write-Jsonl -Directory $coldDir -FileName "cold.jsonl" -Lines @(
        (New-Record -RunId "run-1" -CaseId "cold-cached-query" -BuildSha $valid64)
    )
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $coldDir -Mode "coldRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "coldRun with 1 sample accepted"
    $coldEmpty = New-RunDir "cold-empty"
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $coldEmpty -Mode "coldRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "coldRun without samples rejected"

    # 4. hotRun: 200 dynamic + 200 cached = pass; 199 dynamic = fail
    $hotDir = New-RunDir "hot"
    $hotLines = @()
    for ($i = 0; $i -lt 200; $i++) { $hotLines += (New-Record -RunId "run-1" -CaseId "dynamic-$i" -BuildSha $valid64) }
    for ($i = 0; $i -lt 200; $i++) { $hotLines += (New-Record -RunId "run-1" -CaseId "cached-$i" -BuildSha $valid64) }
    Write-Jsonl -Directory $hotDir -FileName "hot.jsonl" -Lines $hotLines
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $hotDir -Mode "hotRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "hotRun with 200 dynamic + 200 cached accepted"
    $hotShort = New-RunDir "hot-short"
    Write-Jsonl -Directory $hotShort -FileName "hot.jsonl" -Lines ($hotLines[0..398])
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $hotShort -Mode "hotRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "hotRun with 199 dynamic + 200 cached rejected"

    # 5. imageRun: 100 samples pass; 99 fail; failed sample rejected
    $imageDir = New-RunDir "image"
    $imageLines = @()
    for ($i = 0; $i -lt 100; $i++) { $imageLines += (New-Record -RunId "run-1" -CaseId "image-$i" -BuildSha $valid64) }
    Write-Jsonl -Directory $imageDir -FileName "image.jsonl" -Lines $imageLines
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $imageDir -Mode "imageRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "imageRun with 100 samples accepted"
    $imageShort = New-RunDir "image-short"
    Write-Jsonl -Directory $imageShort -FileName "image.jsonl" -Lines ($imageLines[0..98])
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $imageShort -Mode "imageRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "imageRun with 99 samples rejected"
    $imageFailed = New-RunDir "image-failed"
    $imageFailedLines = @($imageLines[0..98]) + @(New-Record -RunId "run-1" -CaseId "image-99" -Success $false -BuildSha $valid64)
    Write-Jsonl -Directory $imageFailed -FileName "image.jsonl" -Lines $imageFailedLines
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $imageFailed -Mode "imageRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "imageRun containing a failed sample rejected"

    # 6. replacementRun: 10 samples pass; 9 fail
    $replacementDir = New-RunDir "replacement"
    $replacementLines = @()
    for ($i = 0; $i -lt 10; $i++) { $replacementLines += (New-Record -RunId "run-1" -CaseId "replacement-$i" -BuildSha $valid64) }
    Write-Jsonl -Directory $replacementDir -FileName "replacement.jsonl" -Lines $replacementLines
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $replacementDir -Mode "replacementRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "replacementRun with 10 samples accepted"
    $replacementShort = New-RunDir "replacement-short"
    Write-Jsonl -Directory $replacementShort -FileName "replacement.jsonl" -Lines ($replacementLines[0..8])
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $replacementShort -Mode "replacementRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "replacementRun with 9 samples rejected"
    $replacementCold = New-RunDir "replacement-cold"
    $replacementColdLines = @($replacementLines) + @(
        (New-Record -RunId "run-1-cold" -CaseId "cold-replacement" -BuildSha $valid64)
    )
    Write-Jsonl -Directory $replacementCold -FileName "replacement.jsonl" -Lines $replacementColdLines
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $replacementCold -Mode "replacementRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "replacementRun accepts separate cold runId suffix"

    # 7. runId mismatch and hash mismatch rejected
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $coldDir -Mode "coldRun" -ExpectedHashes $hashes -ExpectedRunId "other-run"
    } "runId mismatch rejected"
    $badHash = @{ buildSha = $other64; modelSha = $other64; corpusSha = $other64; configSha = $other64; fixtureSha = $other64 }
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $coldDir -Mode "coldRun" -ExpectedHashes $badHash -ExpectedRunId "run-1"
    } "buildSha mismatch rejected"

    # 8. invalid JSON rejected
    $badJsonDir = New-RunDir "bad-json"
    Write-Jsonl -Directory $badJsonDir -FileName "bad.jsonl" -Lines @("{not-json")
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $badJsonDir -Mode "coldRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "invalid JSON evidence rejected"

    # 9. mixedRun requires g0-06/mixed-output.mp4
    $mixedOk = New-RunDir "mixed-ok"
    $g06Dir = Join-Path $mixedOk "g0-06"
    New-Item -ItemType Directory -Force -Path $g06Dir | Out-Null
    [System.IO.File]::WriteAllBytes((Join-Path $g06Dir "mixed-output.mp4"), [byte[]](1, 2, 3, 4))
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $mixedOk -Mode "mixedRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "mixedRun with mixed-output.mp4 accepted"
    $mixedMissing = New-RunDir "mixed-missing"
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $mixedMissing -Mode "mixedRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "mixedRun without mixed-output.mp4 rejected"

    # 10. photoRun requires 10 render samples and 10 film files
    $photoDir = New-RunDir "photo"
    $photoLines = @()
    for ($i = 0; $i -lt 10; $i++) { $photoLines += (New-Record -RunId "run-1" -CaseId "render-photo-$i" -BuildSha $valid64) }
    Write-Jsonl -Directory $photoDir -FileName "photo.jsonl" -Lines $photoLines
    for ($i = 0; $i -lt 10; $i++) {
        [System.IO.File]::WriteAllBytes((Join-Path $photoDir "film-$i.mp4"), [byte[]](1, 2, 3, 4))
    }
    Assert-Passes {
        Measure-EvidenceSamples -EvidenceDirectory $photoDir -Mode "photoRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "photoRun with 10 samples and films accepted"
    $photoMissingFilms = New-RunDir "photo-missing-films"
    Write-Jsonl -Directory $photoMissingFilms -FileName "photo.jsonl" -Lines $photoLines
    [System.IO.File]::WriteAllBytes((Join-Path $photoMissingFilms "film-0.mp4"), [byte[]](1, 2, 3, 4))
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $photoMissingFilms -Mode "photoRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "photoRun with missing films rejected"
    $photoShort = New-RunDir "photo-short"
    Write-Jsonl -Directory $photoShort -FileName "photo.jsonl" -Lines @($photoLines[0..8])
    for ($i = 0; $i -lt 9; $i++) {
        [System.IO.File]::WriteAllBytes((Join-Path $photoShort "film-$i.mp4"), [byte[]](1, 2, 3, 4))
    }
    Assert-Fails {
        Measure-EvidenceSamples -EvidenceDirectory $photoShort -Mode "photoRun" -ExpectedHashes $hashes -ExpectedRunId "run-1"
    } "photoRun with 9 samples rejected"
} finally {
    if (Test-Path -LiteralPath $script:tempRoot) {
        Remove-Item -LiteralPath $script:tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

Write-Output ("TOTAL passed=$script:passed failed=$script:failed")
if ($script:failed -gt 0) { exit 1 }
exit 0

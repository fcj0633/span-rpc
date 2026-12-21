param([switch]$Benchmark,[switch]$Threshold)
$ErrorActionPreference = 'Stop'
$dir = $PSScriptRoot
$out = "$dir/target/classes"
$cpFile = "$dir/target/classpath.txt"
New-Item -ItemType Directory -Force -Path $out | Out-Null
mvn -B -ntp -f "$dir/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
if ($LASTEXITCODE -ne 0) { throw 'dependency resolution failed' }
$cp = (Get-Content -Raw $cpFile).Trim()
$pkg = 'edu.swu.fcj.spanrpc.experiment.representation'
javac --release 21 -encoding UTF-8 -proc:none -cp $cp -d $out "$dir/Utf8Paths.java" "$dir/ByteArrayPaths.java"
if ($LASTEXITCODE -ne 0) { throw 'fixture compile failed' }
$lines = foreach ($name in 'Utf8Paths','ByteArrayPaths') {
    java -Xmx64m -cp "$out;$cp" "$pkg.$name"
    if ($LASTEXITCODE -ne 0) { throw "$name failed" }
}
$lines | Set-Content -Encoding utf8 "$dir/target/observations.txt"
$lines
javac --release 21 -encoding UTF-8 -cp "$out;$cp" -processor org.openjdk.jmh.generators.BenchmarkProcessor -d $out "$dir/Utf8Bench.java" "$dir/ByteArrayBench.java"
if ($LASTEXITCODE -ne 0) { throw 'benchmark compile failed' }
$suites = @()
if ($Benchmark) { $suites += 'full' }
if ($Threshold) { $suites += 'threshold' }
foreach ($suite in $suites) {
    if ($suite -eq 'threshold') {
        $resultName = 'threshold-results'
        $csvName = 'threshold-measurements'
        $logName = 'threshold-jmh'
        $selector = 'Utf8Bench\.read$'
        $params = @('-p','route=READER,CHARS','-p','data=SMALL_BATCH,MEDIUM_ASCII,MEDIUM_MIXED')
        $expected = 6
    } else {
        $resultName = 'results'
        $csvName = 'measurements'
        $logName = 'jmh'
        $selector = '(Utf8Bench\.read|ByteArrayBench\.(encode|decode))$'
        $params = @()
        $expected = 24
    }
    java -cp "$out;$cp" org.openjdk.jmh.Main $selector @params -f 2 -wi 4 -w 300ms -i 5 -r 300ms -t 1 -prof gc -jvmArgs "-Xms256m -Xmx256m" -foe true -rf json -rff "$dir/target/$resultName.json" -o "$dir/target/$logName.txt"
    if ($LASTEXITCODE -ne 0) { throw 'JMH failed' }
    $summary = foreach ($b in (Get-Content -Raw "$dir/target/$resultName.json" | ConvertFrom-Json)) {
        $cpu = $b.primaryMetric
        $alloc = $b.secondaryMetrics.'gc.alloc.rate.norm'
        if ($cpu.scoreUnit -ne 'us/op' -or $alloc.scoreUnit -ne 'B/op' -or $cpu.rawData.Count -ne 2) {
            throw 'Unexpected JMH output'
        }
        $row = [ordered]@{
            benchmark = ($b.benchmark -split '\.')[-2]
            operation = $b.benchmark.Split('.')[-1]
            route = $b.params.route
            workload = if ($b.params.data) { $b.params.data } else { $b.params.count }
            us_op = [math]::Round($cpu.score, 5)
            error_us = [math]::Round($cpu.scoreError, 5)
            alloc_B_op = [math]::Round($alloc.score, 2)
            alloc_error_B = [math]::Round($alloc.scoreError, 2)
        }
        foreach ($fork in 0..1) {
            if ($cpu.rawData[$fork].Count -ne 5 -or $alloc.rawData[$fork].Count -ne 5) { throw 'Missing iterations' }
            $row["mean_us_f$fork"] = [math]::Round(($cpu.rawData[$fork] | Measure-Object -Average).Average, 5)
            foreach ($i in 0..4) {
                $row[("us_f{0}_{1}" -f $fork,$i)] = [math]::Round($cpu.rawData[$fork][$i], 5)
                $row[("bytes_f{0}_{1}" -f $fork,$i)] = [math]::Round($alloc.rawData[$fork][$i], 2)
            }
        }
        [pscustomobject]$row
    }
    if ($summary.Count -ne $expected) { throw 'Incomplete results' }
    $summary | Export-Csv -Path "$dir/target/$csvName.csv" -NoTypeInformation -Encoding utf8
    $summary | Select-Object benchmark,operation,route,workload,us_op,error_us,alloc_B_op,mean_us_f0,mean_us_f1 | Format-Table
}

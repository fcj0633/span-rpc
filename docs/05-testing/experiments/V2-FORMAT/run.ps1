param([switch]$Benchmark)
$ErrorActionPreference = 'Stop'
Push-Location (Resolve-Path "$PSScriptRoot/../../../..")
try {
    $dir = 'docs/05-testing/experiments/V2-FORMAT'
    $out = "$dir/target/classes"
    $cpFile = "$PWD/$dir/target/classpath.txt"
    New-Item -ItemType Directory -Force $out | Out-Null
    mvn -B -ntp -f "$dir/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
    if ($LASTEXITCODE -ne 0) { throw 'dependency resolution failed' }
    $cp = (Get-Content -Raw $cpFile).Trim()
    $pkg = 'edu.swu.fcj.spanrpc.experiment.format'
    javac --release 21 -encoding UTF-8 -cp $cp -processor org.openjdk.jmh.generators.BenchmarkProcessor -d $out "$dir/FormatBench.java"
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    java -cp "$out;$cp" "$pkg.FormatBench"
    if ($LASTEXITCODE -ne 0) { throw 'basic fixtures failed' }
    javac --release 21 -encoding UTF-8 -cp "$out;$cp" -processor org.openjdk.jmh.generators.BenchmarkProcessor -d $out "$dir/ReadControl.java"
    if ($LASTEXITCODE -ne 0) { throw 'controls failed' }
    javac "-J-Duser.language=en" --release 21 -encoding UTF-8 -proc:none -cp "$out;$cp" -d $out "$dir/Comparisons.java"
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    java -Xmx128m -cp "$out;$cp" "$pkg.Comparisons"
    if ($LASTEXITCODE -ne 0) { throw 'checks failed' }
    if ($Benchmark) {
        java -cp "$out;$cp" org.openjdk.jmh.Main 'FormatBench\.(encode|decode)$' -f 2 -wi 4 -w 300ms -i 5 -r 300ms -t 1 -prof gc -jvmArgs "-Xms256m -Xmx256m" -foe true -rf json -rff "$dir/target/results.json" -o "$dir/target/jmh.txt"
        if ($LASTEXITCODE -ne 0) { throw 'JMH failed' }
        java -cp "$out;$cp" org.openjdk.jmh.Main 'ReadControl\.read$' -f 2 -wi 4 -w 300ms -i 5 -r 300ms -t 1 -prof gc -jvmArgs "-Xms256m -Xmx256m" -foe true -rf json -rff "$dir/target/controls.json" -o "$dir/target/read-control.txt"
        if ($LASTEXITCODE -ne 0) { throw 'JMH failed' }
        $summary = foreach ($file in 'results','controls') {
            $benchmarks = Get-Content -Raw "$dir/target/$file.json" | ConvertFrom-Json
            foreach ($b in $benchmarks) {
                $cpu = $b.primaryMetric
                $alloc = $b.secondaryMetrics.'gc.alloc.rate.norm'
                if ($cpu.scoreUnit -ne 'us/op' -or $alloc.scoreUnit -ne 'B/op' -or $cpu.rawData.Count -ne 2) {
                    throw 'Unexpected JMH output'
                }
                $row = [ordered]@{
                    operation = $b.benchmark.Split('.')[-1]
                    route = $b.params.route
                    count = $b.params.count
                    us_op = [math]::Round($cpu.score, 5)
                    error_us = [math]::Round($cpu.scoreError, 5)
                    alloc_B_op = [math]::Round($alloc.score, 2)
                    alloc_error_B = [math]::Round($alloc.scoreError, 2)
                }
                foreach ($fork in 0..1) {
                    if ($cpu.rawData[$fork].Count -ne 5) { throw 'Missing iterations' }
                    $row["mean_us_f$fork"] = [math]::Round(($cpu.rawData[$fork] | Measure-Object -Average).Average, 5)
                    foreach ($i in 0..4) {
                        $row["us_f${fork}_$i"] = [math]::Round($cpu.rawData[$fork][$i], 5)
                        $row["bytes_f${fork}_$i"] = [math]::Round($alloc.rawData[$fork][$i], 2)
                    }
                }
                [pscustomobject]$row
            }
        }
        if ($summary.Count -ne 26) { throw 'Incomplete results' }
        $summary | Export-Csv -Path "$dir/target/measurements.csv" -NoTypeInformation -Encoding utf8
        $summary | Select-Object operation,route,count,us_op,error_us,alloc_B_op,mean_us_f0,mean_us_f1 | Format-Table
    }
} finally {
    Pop-Location
}

# Run from any working directory. Use the existing isolated Maven project only.
$ErrorActionPreference = 'Stop'
Push-Location (Resolve-Path "$PSScriptRoot/../../../..")
try {
    mvn -B -ntp -f docs/05-testing/experiments/V2-01/pom.xml clean test org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree
    if ($LASTEXITCODE -ne 0) { throw 'V2-01 failed' }
    $exp = 'docs/05-testing/experiments'
    $dir = "$exp/D1-V2"
    $out = "$dir/target/classes"
    $cpFile = "$PWD/$dir/target/classpath.txt"
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    mvn -B -ntp -f "$exp/V2-01/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
    if ($LASTEXITCODE -ne 0) { throw 'classpath failed' }
    $cp = (Get-Content -Raw $cpFile).Trim()
    $sources = (Get-ChildItem span-rpc-core/src/main/java -Recurse -Filter *.java).FullName
    javac --release 21 -encoding UTF-8 -classpath $cp -d $out $sources "$dir/Probe.java" "$dir/BindingProbe.java" "$dir/BoundaryProbe.java"
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    foreach ($name in 'Probe','BindingProbe','BoundaryProbe') {
        java -Xmx64m -classpath "$out;$cp" "edu.swu.fcj.spanrpc.experiment.$name"
        if ($LASTEXITCODE -ne 0) { throw "$name failed" }
    }
} finally {
    Pop-Location
}

$ErrorActionPreference = 'Stop'
Push-Location (Resolve-Path "$PSScriptRoot/../../../../..")
try {
    $out = "$PSScriptRoot/target/classes"
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    $cpFile = "$PSScriptRoot/target/classpath.txt"
    $typePom = (Resolve-Path "$PSScriptRoot/../jackson-type-adaptation/pom.xml").Path
    mvn -B -ntp -f $typePom org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
    if ($LASTEXITCODE -ne 0) { throw 'classpath failed' }
    $cp = (Get-Content -Raw $cpFile).Trim()
    $src = (Get-ChildItem span-rpc-core/src/main/java -Filter *.java -Recurse).FullName
    javac --release 21 -encoding UTF-8 -proc:none -classpath $cp -d $out $src "$PSScriptRoot/ReviewFixture.java" "$PSScriptRoot/ReviewProbe.java"
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    java -Xmx64m -cp "$out;$cp" edu.swu.fcj.spanrpc.experiment.review.ReviewProbe
    if ($LASTEXITCODE -ne 0) { throw 'probe failed' }
} finally { Pop-Location }

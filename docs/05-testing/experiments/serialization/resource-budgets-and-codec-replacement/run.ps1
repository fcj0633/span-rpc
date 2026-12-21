$ErrorActionPreference = 'Stop'
Push-Location (Resolve-Path "$PSScriptRoot/../../../../..")
try {
    $out = "$PSScriptRoot/target/classes"
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    $cpFile = "$PSScriptRoot/target/classpath.txt"
    $formatPom = (Resolve-Path "$PSScriptRoot/../format-and-mapping-comparison/pom.xml").Path
    mvn -B -ntp -f $formatPom org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
    if ($LASTEXITCODE -ne 0) { throw 'classpath failed' }
    $cp = (Get-Content -Raw $cpFile).Trim()
    $src = (Get-ChildItem span-rpc-core/src/main/java -Filter *.java -Recurse).FullName
    $fixtures = @('PropertyProbe','BindingProbe','CatalogProbe','InheritanceProbe') | ForEach-Object {
        "$PSScriptRoot/../dto-property-binding/$_.java"
    }
    $probes = (Get-ChildItem $PSScriptRoot -Filter *.java).FullName
    javac --release 21 -encoding UTF-8 -proc:none -classpath $cp -d $out $src $fixtures "$PSScriptRoot/../method-plan-resolution/MethodPlanProbe.java" $probes
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    foreach ($name in 'dto.PrepareBudgetProbe','resources.OwnershipProbe','resources.CodecProtectionProbe','resources.BufferSizingProbe','resources.InputWorkspaceProbe') {
        java -Xmx64m -cp "$out;$cp" "edu.swu.fcj.spanrpc.experiment.$name"
        if ($LASTEXITCODE -ne 0) { throw "$name failed" }
    }
} finally { Pop-Location }

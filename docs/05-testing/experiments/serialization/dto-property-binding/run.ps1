# Isolated fixtures only. Use V2-01's test dependencies and the actual local model.
$ErrorActionPreference = 'Stop'
Push-Location (Resolve-Path "$PSScriptRoot/../../../../..")
try {
    $dir = $PSScriptRoot
    $out = "$dir/target/classes"
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    $cpFile = "$dir/target/classpath.txt"
    $typePom = (Resolve-Path "$PSScriptRoot/../jackson-type-adaptation/pom.xml").Path
    mvn -B -ntp -f $typePom org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath "-Dmdep.outputFile=$cpFile"
    if ($LASTEXITCODE -ne 0) { throw 'classpath failed' }
    $cp = (Get-Content -Raw $cpFile).Trim()
    $src = (Get-ChildItem span-rpc-core/src/main/java -Filter *.java -Recurse).FullName
    javac --release 21 -encoding UTF-8 -classpath $cp -d $out $src "$dir/PropertyProbe.java" "$dir/BindingProbe.java" "$dir/CatalogProbe.java" "$dir/InheritanceProbe.java" "$dir/RecursiveTypeProbe.java"
    if ($LASTEXITCODE -ne 0) { throw 'compile failed' }
    foreach ($name in 'PropertyProbe','BindingProbe','CatalogProbe','InheritanceProbe','RecursiveTypeProbe') {
        java -Xmx64m -cp "$out;$cp" "edu.swu.fcj.spanrpc.experiment.dto.$name"
        if ($LASTEXITCODE -ne 0) { throw "$name failed" }
    }
    java -Xmx64m -cp "$out;$cp" edu.swu.fcj.spanrpc.experiment.dto.CatalogProbe inheritance
    if ($LASTEXITCODE -ne 0) { throw 'T with H metadata failed' }
    foreach ($name in 'Visible','Derived') {
        $type = 'edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe$' + $name
        javap -p -c -v -classpath $out $type | Select-String 'public .*\(|ACC_BRIDGE|invoke(special|virtual).*Parent'
        if ($LASTEXITCODE -ne 0) { throw "javap $type failed" }
    }
    foreach ($name in 'Strings','InheritedTarget','Covariant','ListCovariant','ArrayCovariant','VisibilityOverload','LateVisibility') {
        $type = 'edu.swu.fcj.spanrpc.experiment.dto.InheritanceProbe$' + $name
        Write-Output "Bridge bytecode: $name"
        javap -p -c -v -classpath $out $type | Select-String 'public .*\(|ACC_BRIDGE|invoke(special|virtual).*Method'
        if ($LASTEXITCODE -ne 0) { throw "javap $type failed" }
    }
} finally {
    Pop-Location
}

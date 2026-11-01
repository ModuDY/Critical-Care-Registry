Set-Location d:/work/ResearchDataBase/tools/dm-probe
$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
# 统一用 Maven 本地仓库路径分隔符（build-classpath 用反斜杠，直接可用）
$cp = "out;d:/work/ResearchDataBase/target/classes;$depCp"
Write-Host "编译探针"
javac -encoding UTF-8 -cp $cp -d out DimIoItemLoadE2E.java
Write-Host "运行 E2E"
java -cp $cp DimIoItemLoadE2E

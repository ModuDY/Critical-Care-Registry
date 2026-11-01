Set-Location d:/work/ResearchDataBase/tools/dm-probe
$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
$cp = "out;d:/work/ResearchDataBase/target/classes;$depCp"
javac -encoding UTF-8 -cp $cp -d out CheckBidxProbe.java
java -cp $cp CheckBidxProbe

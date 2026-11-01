Set-Location d:/work/ResearchDataBase/tools/dm-probe
$dm = (Get-ChildItem C:/Users/11515/.m2 -Recurse -Filter 'DmJdbcDriver*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
Write-Host "DM jar: $dm"
javac -encoding UTF-8 -cp "out;$dm" -d out DmProbeOne.java
java -cp "out;$dm" DmProbeOne dm-io-schema.txt dm_io "SELECT OWNER, COUNT(*) AS n FROM ALL_TABLES WHERE TABLE_NAME='CONFIG_IO_ITEM' GROUP BY OWNER"

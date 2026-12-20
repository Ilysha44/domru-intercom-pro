$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }

$bt = Join-Path $sdk "build-tools\35.0.0"
if (-not (Test-Path $bt)) { $bt = Join-Path $sdk "build-tools\34.0.0" }
if (-not (Test-Path $bt)) { throw "Android build-tools (35.0.0 or 34.0.0) not found in $sdk" }

$androidJar = Join-Path $sdk "platforms\android-35\android.jar"
if (-not (Test-Path $androidJar)) { $androidJar = Join-Path $sdk "platforms\android-34\android.jar" }
if (-not (Test-Path $androidJar)) { throw "android.jar (API 35 or 34) not found in $sdk\platforms" }

$buildDir = Join-Path $root "build"
if (Test-Path $buildDir) { Remove-Item $buildDir -Recurse -Force }
New-Item -ItemType Directory -Path "$buildDir\res_flat","$buildDir\gen","$buildDir\classes","$buildDir\dex" | Out-Null

Write-Host "[1/5] Compiling resources (aapt2)..."
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$buildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$buildDir\unsigned.apk" -I "$androidJar" --manifest "$root\AndroidManifest.xml" --java "$buildDir\gen" "$buildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[2/5] Compiling Java sources (javac --release 11)..."
$javaFiles = @(Get-ChildItem "$root\src","$buildDir\gen" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
& javac --release 11 -encoding UTF-8 -classpath "$androidJar" -d "$buildDir\classes" @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/5] Converting bytecode to DEX (d8)..."
python -c "import os, sys, zipfile; base, out = sys.argv[1], sys.argv[2]; z = zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED); [z.write(os.path.join(r, f), os.path.relpath(os.path.join(r, f), base).replace('\\', '/')) for r, _, fs in os.walk(base) for f in fs if f.endswith('.class')]; z.close()" "$buildDir\classes" "$buildDir\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "classes.jar packing failed" }
& "$bt\d8.bat" --min-api 26 --lib "$androidJar" --output "$buildDir\dex" "$buildDir\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/5] Packing classes*.dex and aligning APK..."
$zipApk = "$buildDir\unsigned.apk"
python -c "import glob, os, sys, zipfile; apk, dex_dir = sys.argv[1], sys.argv[2]; z = zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED); [z.write(p, os.path.basename(p)) for p in sorted(glob.glob(os.path.join(dex_dir, 'classes*.dex')))]; z.close()" "$zipApk" "$buildDir\dex"
if ($LASTEXITCODE -ne 0) { throw "packing classes.dex failed" }

& "$bt\zipalign.exe" -f -p 4 "$zipApk" "$buildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[5/5] Signing APK..."
$ksDir = Join-Path $env:USERPROFILE ".domru_keystore"
$ks = if ($env:DOMRU_KEYSTORE_PATH) { $env:DOMRU_KEYSTORE_PATH } else { Join-Path $ksDir "domru_intercom_release.jks" }
$legacyKs = Join-Path $env:TEMP "domru_intercom_release.jks"
if (-not (Test-Path $ks) -and (Test-Path $legacyKs)) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $ks) | Out-Null
    Copy-Item $legacyKs $ks -Force
    Write-Host "Migrated release keystore from TEMP to persistent path: $ks"
}
$ksPass = if ($env:DOMRU_KS_PASS) { $env:DOMRU_KS_PASS } else { "domru1234" }
$outApk = Join-Path $root "DomruIntercomPro.apk"
if (-not (Test-Path $ks)) {
    if (Test-Path $outApk) {
        throw "Release keystore missing at $ks! Refusing to auto-generate a new key that would break in-app APK upgrades. Set DOMRU_KEYSTORE_PATH or remove $outApk for a fresh key."
    }
    New-Item -ItemType Directory -Force (Split-Path -Parent $ks) | Out-Null
    $keytool = (Get-ChildItem 'C:\Program Files\Java' -Recurse -Filter 'keytool.exe' -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName)
    if (-not $keytool) { $keytool = "keytool" }
    $ErrorActionPreference = "Continue"
    & "$keytool" -genkeypair -keystore "$ks" -storepass "$ksPass" -keypass "$ksPass" -alias "domru" -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DomruIntercomPro, OU=Dev, O=Ilysha44, L=SPb, C=RU"
    $ErrorActionPreference = "Stop"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}
& "$bt\apksigner.bat" sign --ks "$ks" --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" --ks-key-alias "domru" --out "$outApk" "$buildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& "$bt\apksigner.bat" verify --verbose "$outApk"
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Remove-Item $buildDir -Recurse -Force -ErrorAction SilentlyContinue
Write-Host "BUILD_SUCCESS: $outApk ($((Get-Item $outApk).Length) bytes)"

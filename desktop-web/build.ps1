# Builds TubeHaus for Windows with what Windows has: pwsh desktop-web/build.ps1 [-Out folder]
# Python and WebView2's two files come from python.org and nuget.org, checked against the hashes below.
param([string]$Out = "D:\deskbuild\TubeHaus", [string]$Cache = "D:\deskbuild\cache")
$ErrorActionPreference = "Stop"; $ProgressPreference = "SilentlyContinue"
$here = $PSScriptRoot; $root = Split-Path $here
$parts = @(
  @{ name = "python.zip";   url = "https://www.python.org/ftp/python/3.14.7/python-3.14.7-embed-amd64.zip"; sha = "D297E5FF019966817AD8502465176139F2D3D840FA4ED84B13BED399A6AB1F15" },
  @{ name = "webview2.zip"; url = "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/1.0.4443.33/microsoft.web.webview2.1.0.4443.33.nupkg"; sha = "A570CB0767DB31C525040C4F889AA32CEDBD71FF92D5FC2E0E98B85F9530D44B" })
New-Item -ItemType Directory -Force $Cache | Out-Null
foreach ($p in $parts) {
  $f = Join-Path $Cache $p.name
  if (-not (Test-Path $f)) { Invoke-WebRequest $p.url -OutFile $f }
  $h = (Get-FileHash $f -Algorithm SHA256).Hash
  if ($p.sha -ne $h) { Remove-Item $f; throw "$($p.name) isn't the file this was made with ($h)" }
}
if (Test-Path $Out) { Get-ChildItem $Out | Remove-Item -Recurse -Force }
New-Item -ItemType Directory -Force "$Out\py" | Out-Null
Expand-Archive "$Cache\python.zip" "$Out\py"
# not used by the server
"winsound.pyd", "_msi.pyd", "_sqlite3.pyd", "sqlite3.dll", "pythonw.exe", "python.cat", "_zoneinfo.pyd", "_remote_debugging.pyd" | ForEach-Object { Remove-Item "$Out\py\$_" -ErrorAction SilentlyContinue }
if (-not (Test-Path "$Cache\wv")) { Expand-Archive "$Cache\webview2.zip" "$Cache\wv" }
Copy-Item "$Cache\wv\lib\net462\Microsoft.Web.WebView2.Core.dll", "$Cache\wv\lib\net462\Microsoft.Web.WebView2.WinForms.dll", "$Cache\wv\runtimes\win-x64\native\WebView2Loader.dll" $Out
Copy-Item "$here\app.py", "$here\desk.js", "$here\desk.css" $Out
Copy-Item "$root\web" $Out -Recurse; Remove-Item "$Out\web\old" -Recurse -Force        # written for TV browsers from 2019
Copy-Item "$root\server" $Out -Recurse
Get-ChildItem $Out -Recurse -Directory -Filter __pycache__ | Remove-Item -Recurse -Force
Remove-Item "$Out\server\sabr\build" -Recurse -Force -ErrorAction SilentlyContinue
# translated now, not at the first start (it took 10 s): the .pyc files are used as they are, whatever the files' dates
& "$Out\py\python.exe" -c "import compileall,sys; sys.exit(not compileall.compile_dir(r'$Out\server\tubehaus', quiet=1, invalidation_mode=__import__('py_compile').PycInvalidationMode.UNCHECKED_HASH))"
if ($LASTEXITCODE) { throw "the server didn't compile" }
$csc = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
& $csc /nologo /target:winexe /optimize+ /platform:x64 "/out:$Out\TubeHaus.exe" "/win32icon:$here\icon.ico" "/win32manifest:$here\window.manifest" `
  /r:System.Windows.Forms.dll /r:System.Drawing.dll "/r:$Out\Microsoft.Web.WebView2.Core.dll" "/r:$Out\Microsoft.Web.WebView2.WinForms.dll" "$here\window.cs"
if ($LASTEXITCODE) { throw "the window didn't compile" }
"unpacked {0:N1} MB" -f ((Get-ChildItem $Out -Recurse -File | Measure-Object Length -Sum).Sum / 1MB)

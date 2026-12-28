$ErrorActionPreference = 'Stop'
$workspace = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$env:PYTHONPATH = Join-Path $workspace '.build-tools'
$env:Path = (Join-Path $workspace '.build-tools\bin') + ';' + $env:Path

$subproject = Join-Path $workspace 'third_party\libdvdnav\subprojects\libdvdread'
$dvdreadSource = Join-Path $workspace 'third_party\libdvdread'
if (-not (Test-Path (Join-Path $subproject 'meson.build'))) {
    New-Item -ItemType Directory -Force (Split-Path $subproject) | Out-Null
    Copy-Item -LiteralPath $dvdreadSource -Destination $subproject -Recurse
    $gitMetadata = Join-Path $subproject '.git'
    if (Test-Path $gitMetadata) { Remove-Item -LiteralPath $gitMetadata -Recurse -Force }
}

# Meson uses libdvdread as a subproject copy. Keep it in sync when the
# canonical third_party checkout changes; Meson does not rebuild the source
# tree directly when this copied subproject is stale.
foreach ($sourceItem in Get-ChildItem -LiteralPath $dvdreadSource -Force | Where-Object Name -ne '.git') {
    Copy-Item -LiteralPath $sourceItem.FullName -Destination $subproject -Recurse -Force
}

# Keep libdvdread pinned upstream and apply the small project-specific API and
# diagnostics patch to the build copy only.
$dvdreadPatch = Join-Path $workspace 'third_party\patches\libdvdread-project.patch'
if (Test-Path -LiteralPath $dvdreadPatch) {
    & git -C $subproject apply --check $dvdreadPatch
    if ($LASTEXITCODE -ne 0) { throw 'The project libdvdread patch does not apply to the pinned upstream source.' }
    & git -C $subproject apply $dvdreadPatch
    if ($LASTEXITCODE -ne 0) { throw 'Could not apply the project libdvdread patch.' }
}

$source = Join-Path $workspace 'third_party\libdvdnav'
$abis = @(
    @{ Name = 'arm64-v8a'; CrossFile = 'android-arm64.ini' },
    @{ Name = 'x86_64'; CrossFile = 'android-x86_64.ini' }
)
foreach ($abi in $abis) {
    $build = Join-Path $workspace "build\libdvdnav-$($abi.Name)"
    $crossFile = Join-Path $workspace "native\$($abi.CrossFile)"
    $setupArgs = @('-m', 'mesonbuild.mesonmain', 'setup', $build, $source,
        '--cross-file', $crossFile, '-Ddefault_library=static', '-Db_staticpic=true',
        '-Denable_docs=false', '-Denable_examples=false', '-Dlibdvdread:libdvdcss=disabled')
    if (Test-Path (Join-Path $build 'build.ninja')) {
        $setupArgs = @('-m', 'mesonbuild.mesonmain', 'setup', '--reconfigure', $build, $source,
            '--cross-file', $crossFile, '-Ddefault_library=static', '-Db_staticpic=true',
            '-Denable_docs=false', '-Denable_examples=false', '-Dlibdvdread:libdvdcss=disabled')
    }
    & python @setupArgs
    if ($LASTEXITCODE -ne 0) { throw "Meson configuration failed for $($abi.Name)." }
    & python -m mesonbuild.mesonmain compile -C $build
    if ($LASTEXITCODE -ne 0) { throw "libdvdnav compilation failed for $($abi.Name)." }
}

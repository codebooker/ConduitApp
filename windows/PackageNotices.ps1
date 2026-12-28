# Exact bytes from codebooker/ConduitApp at 573761b0e96d4617124a3e8811e92d9962567d2b.
# The private repository root has a different dependency inventory.
$noticeHashes=@{
    'DEPENDENCIES.md'='A2BE80C1AC3D12862C0BD9AC426736C9EECE40C29F02B2C6845FEF0D9B538146'
    'LICENSE-SCOPE.md'='217BBE14D3C17918849841C1CF60EF172AEFE499DD1BB9DA3A8745C4E3290119'
    'PolyForm-Noncommercial-1.0.0.txt'='FFCCA38841ADB694B6F380647E15F17C446A4D1656FED51A1E2041D064C94CC8'
}
function Test-ConduitNotices([string]$Root){
    foreach($name in $noticeHashes.Keys){
        if((Get-FileHash -LiteralPath "$Root/licenses/$name" -ErrorAction Stop).Hash -ne $noticeHashes[$name]){
            throw "Unexpected Conduit license document: $name"
        }
    }
    if(Select-String -LiteralPath "$Root/README.md" -Quiet -Pattern 'private development|development build|for local evaluation|no project license'){
        throw 'Stale development language in packaged README'
    }
}

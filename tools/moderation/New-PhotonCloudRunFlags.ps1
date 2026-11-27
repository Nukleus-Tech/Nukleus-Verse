# Generate a local flags file for an operator-reviewed Cloud Run revision.
# Inputs must come from the same build, AppIds and ticket AppVersion.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9-]+$')][string]$FusionCloudId,
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$FusionWireVersion,
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$VoiceWireVersion,
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._-]+$')][string]$TicketAppVersion,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Region = 'asia'
)

$ErrorActionPreference = 'Stop'
foreach ($wire in @($FusionWireVersion, $VoiceWireVersion)) {
    if ([string]::IsNullOrWhiteSpace($wire) -or $wire -ne $wire.Trim()) {
        throw 'Pass the exact nonblank AppVersion reported on each connection.'
    }
}
$fusionApp = '9c9c2ac7-bf26-4414-bfce-44a80c5ac6af'
$voiceApp = 'fd53a52e-e228-43bd-9c04-d40567a4b3fe'
if ($FusionCloudId -in @($fusionApp, $voiceApp)) {
    throw 'Fusion Cloud ID must come from Photon cloud metadata.'
}

$flags = [ordered]@{
    '--update-env-vars' = [ordered]@{
        NUKLEUS_PHOTON_ENABLED = 'true'
        NUKLEUS_PHOTON_FUSION_APP = $fusionApp
        NUKLEUS_PHOTON_VOICE_APP = $voiceApp
        NUKLEUS_PHOTON_REGION = $Region
        NUKLEUS_PHOTON_VERSION = $TicketAppVersion
        NUKLEUS_PHOTON_CLOUD = $FusionCloudId
        NUKLEUS_PHOTON_FUSION_WIRE_VERSION = $FusionWireVersion
        NUKLEUS_PHOTON_VOICE_WIRE_VERSION = $VoiceWireVersion
    }
    '--update-secrets' = [ordered]@{
        NUKLEUS_PHOTON_FUSION_SECRET = 'nukleus-photon-fusion-webhook:1'
        NUKLEUS_PHOTON_VOICE_SECRET = 'nukleus-photon-voice-webhook:1'
    }
}

$folder = Join-Path $PSScriptRoot '../../target'
$null = New-Item -ItemType Directory -Force -Path $folder
$output = Join-Path (Resolve-Path $folder) 'photon-cloud-run-flags.yaml'
# JSON mappings are valid YAML. Preserve literal version strings and omit a UTF-8 BOM.
[System.IO.File]::WriteAllText($output, ($flags | ConvertTo-Json -Depth 3), [System.Text.UTF8Encoding]::new($false))
Write-Output $output

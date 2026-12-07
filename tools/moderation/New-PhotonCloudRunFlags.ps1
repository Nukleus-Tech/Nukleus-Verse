# Generate a local flags file for an operator-reviewed Cloud Run revision.
# Inputs must come from the same build, AppIds and ticket AppVersion.
[CmdletBinding()]
param(
    [string]$FusionCloudId = '',
    [string]$FusionWireVersion = '',
    [string]$VoiceWireVersion = '',
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._-]+$')][string]$TicketAppVersion,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Region = 'asia',
    [ValidateRange(0,[long]::MaxValue)][long]$ProbeUser = 0,
    [ValidateRange(0,[long]::MaxValue)][long]$VoicePeerUser = 0,
    [switch]$FusionAllMembers
)

$ErrorActionPreference = 'Stop'
if ($FusionCloudId -and $FusionCloudId -notmatch '^[A-Za-z0-9-]+$') {
    throw 'Invalid Fusion Cloud identifier.'
}
if ([bool]$FusionCloudId -ne [bool]$FusionWireVersion) {
    throw 'Provide the observed Fusion Cloud ID and wire version together.'
}
if ($FusionAllMembers -and (-not $FusionCloudId -or -not $FusionWireVersion)) {
    throw 'General Fusion access requires verified Fusion cloud and wire version.'
}
if ($VoicePeerUser -gt 0 -and ($ProbeUser -le 0 -or $VoicePeerUser -eq $ProbeUser -or -not $VoiceWireVersion)) {
    throw 'Provide two distinct positive test IDs and the observed Voice wire version.'
}
if ($ProbeUser -eq 0 -and (-not $FusionCloudId -or -not $VoiceWireVersion)) {
    throw 'Normal release requires verified Fusion and Voice settings.'
}
foreach ($wire in @($FusionWireVersion, $VoiceWireVersion)) {
    if ($ProbeUser -gt 0 -and $wire.Length -eq 0) { continue }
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
        NUKLEUS_PHOTON_PROBE_USER = [string]$ProbeUser
        NUKLEUS_PHOTON_VOICE_PEER_USER = [string]$VoicePeerUser
        NUKLEUS_PHOTON_FUSION_ALL_MEMBERS = $FusionAllMembers.IsPresent.ToString().ToLowerInvariant()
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
$name = if ($ProbeUser -gt 0) { 'photon-probe-flags.yaml' } else { 'photon-cloud-run-flags.yaml' }
$output = Join-Path (Resolve-Path $folder) $name
# JSON mappings are valid YAML. Preserve literal version strings and omit a UTF-8 BOM.
[System.IO.File]::WriteAllText($output, ($flags | ConvertTo-Json -Depth 3), [System.Text.UTF8Encoding]::new($false))
Write-Output $output

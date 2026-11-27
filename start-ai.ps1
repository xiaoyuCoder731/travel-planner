$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$secureKey = Read-Host 'SiliconFlow API Key (input is hidden)' -AsSecureString
$keyPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureKey)
$secureAmapKey = Read-Host 'Amap Web Service Key (input is hidden)' -AsSecureString
$amapKeyPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureAmapKey)
$qweatherHost = Read-Host 'QWeather API Host (press Enter for devapi.qweather.com)'
$secureQWeatherKey = Read-Host 'QWeather API Key (input is hidden)' -AsSecureString
$qweatherKeyPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureQWeatherKey)
try {
    $env:AI_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($keyPointer)
    $env:AMAP_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($amapKeyPointer)
    $env:QWEATHER_API_HOST = if ([string]::IsNullOrWhiteSpace($qweatherHost)) { 'https://devapi.qweather.com' } else { $qweatherHost }
    $env:QWEATHER_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($qweatherKeyPointer)
    $env:AI_ENABLED = 'true'
    $env:AI_BASE_URL = 'https://api.siliconflow.cn/v1'
    $env:AI_MODEL = 'deepseek-ai/DeepSeek-V3.2'
    Write-Host 'Starting AI mode. Keep this window open...' -ForegroundColor Cyan
    & .\mvnw.cmd spring-boot:run
} finally {
    $env:AI_API_KEY = $null
    $env:AMAP_API_KEY = $null
    $env:QWEATHER_API_HOST = $null
    $env:QWEATHER_API_KEY = $null
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($keyPointer)
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($amapKeyPointer)
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($qweatherKeyPointer)
}

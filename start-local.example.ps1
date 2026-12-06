$ErrorActionPreference = 'Stop'

$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$appExitCode = 0
Push-Location $projectRoot

try {
    $env:MYSQL_PORT = '3307'
    $env:REDIS_PORT = '6379'

    $env:DB_URL = "jdbc:mysql://127.0.0.1:${env:MYSQL_PORT}/takeout?serverTimezone=Asia%2FShanghai&useSSL=false&allowPublicKeyRetrieval=true"
    $env:DB_USERNAME = 'root'
    $env:DB_PASSWORD = ''
    $env:JWT_SECRET = ''

    $env:RABBITMQ_HOST = '127.0.0.1'
    $env:RABBITMQ_PORT = '5672'
    $env:RABBITMQ_USERNAME = 'learner'
    $env:RABBITMQ_PASSWORD = ''
    $env:SPRING_DATA_REDIS_HOST = '127.0.0.1'
    $env:SPRING_DATA_REDIS_PORT = $env:REDIS_PORT

    if ([string]::IsNullOrWhiteSpace($env:DB_PASSWORD) -or
        [string]::IsNullOrWhiteSpace($env:RABBITMQ_PASSWORD)) {
        throw 'Fill in DB_PASSWORD and RABBITMQ_PASSWORD in start-local.ps1.'
    }
    if ([string]::IsNullOrWhiteSpace($env:JWT_SECRET) -or
        [System.Text.Encoding]::UTF8.GetByteCount($env:JWT_SECRET) -lt 32) {
        throw 'Set JWT_SECRET to at least 32 UTF-8 bytes in start-local.ps1.'
    }

    Write-Host "Using existing RabbitMQ at ${env:RABBITMQ_HOST}:${env:RABBITMQ_PORT}."
    Write-Host 'Starting MySQL and Redis with Docker Compose...'
    & docker compose up -d --wait --wait-timeout 120 mysql redis
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose failed with exit code $LASTEXITCODE."
    }

    Write-Host 'Starting the Spring Boot application...'
    & .\mvnw.cmd spring-boot:run
    $appExitCode = $LASTEXITCODE
}
catch {
    Write-Host "`nStartup failed:" -ForegroundColor Red
    Write-Host $_ -ForegroundColor Red
    $appExitCode = 1
}
finally {
    Pop-Location
}

Write-Host ""
Write-Host "Application stopped with exit code: $appExitCode" -ForegroundColor Yellow
Read-Host "Press Enter to close"

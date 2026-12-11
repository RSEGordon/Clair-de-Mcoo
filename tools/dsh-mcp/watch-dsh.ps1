# DSH Live Supervisor (PowerShell wrapper)
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
& node "$scriptDir\watch-dsh.mjs" @args

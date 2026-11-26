# Reads the kit's serial port for a while, optionally resetting it first and sending commands.
#   -Steps "5", "status", "3", "play /test.wav", "10"   numbers = seconds to listen, anything else = a line to send
param([string[]]$Steps = @("8"), [switch]$Reset, [string]$Port = "COM5", [string]$StepsFile = "")
if ($StepsFile) { $Steps = @(Get-Content -LiteralPath $StepsFile | Where-Object { $_.Trim() }) }
$sp = New-Object System.IO.Ports.SerialPort $Port, 115200
$sp.DtrEnable = $false
$sp.RtsEnable = $false
$sp.ReadTimeout = 200
$sp.NewLine = "`n"
$sp.Open()
try {
    if ($Reset) {
        $sp.RtsEnable = $true
        Start-Sleep -Milliseconds 150
        $sp.RtsEnable = $false
    }
    foreach ($step in $Steps) {
        $seconds = 0.0
        if ([double]::TryParse($step, [ref]$seconds)) {
            $until = (Get-Date).AddSeconds($seconds)
            while ((Get-Date) -lt $until) {
                $text = $sp.ReadExisting()
                if ($text) { [Console]::Out.Write($text) }
                Start-Sleep -Milliseconds 50
            }
        } else {
            [Console]::Out.WriteLine(">>> $step")
            $sp.WriteLine($step)
        }
    }
} finally {
    $sp.Close()
}
